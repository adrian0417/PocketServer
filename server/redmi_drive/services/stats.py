from __future__ import annotations

from .. import (ACCEPTED_SERVICE_NAMES, BRAND_NAME,
                LEGACY_MDNS_SERVICE_TYPE, LEGACY_SERVICE_NAME,
                MDNS_SERVICE_TYPE, SERVICE_NAME, WIRE_SERVICE_NAME,
                __version__)
from ..config import Config
from ..db import Database
from ..storage import Storage


class StatsService:
    # 1.16.0: INDEXED BY fuerza el covering parcial v10 en los
    # GROUP BY sha256; sin él el planificador elegía el índice de
    # deleted_at y materializaba un temp B-tree (medido: unbacked
    # 6,0 -> 2,4 ms con 5.000 archivos sintéticos). La migración
    # crea los índices antes de servir, así que siempre existen.

    def __init__(self, config: Config, db: Database, storage: Storage):
        self.config = config
        self.db = db
        self.storage = storage
        self.cluster = None  # inyectado al componer (1.29.0)

    def health(self) -> dict:
        return {
            "ok": True,
            # Wire legacy permanente (ver WIRE_SERVICE_NAME): las APK
            # pre-rebrand solo aceptan service="redmi-drive"; sin esto
            # no descubren el servidor ni pueden autoactualizarse.
            "service": WIRE_SERVICE_NAME,
            "service_name": SERVICE_NAME,
            "accepted_services": list(ACCEPTED_SERVICE_NAMES),
            "brand": BRAND_NAME,
            "legacy_service": LEGACY_SERVICE_NAME,
            "server_id": self.config.server_id,
            "version": __version__,
            "discovery": "mdns",
            "service_type": MDNS_SERVICE_TYPE,
            "legacy_service_type": LEGACY_MDNS_SERVICE_TYPE,
            "api_version": "v1",
            "profile": getattr(self.config, "effective_profile", "")
                       or getattr(self.config, "profile", "auto"),
            **self._cluster_health(),
        }

    def _cluster_health(self) -> dict:
        # Identidad de clúster/nodo no secreta para descubrimiento
        # LAN (1.29.0): permite reconocer pares sin credenciales.
        if self.cluster is None:
            return {}
        try:
            state = self.cluster.state()
            return {
                "cluster_id": state["cluster_id"],
                "cluster_name": state["cluster_name"],
                "node_id": state["node_id"],
                "node_name": state["node_name"],
                "node_role": state["role"],
                "replica_factor": int(state["replica_factor"]),
            }
        except Exception:
            return {}

    def stats(self) -> dict:
        with self.db.connect() as conn:
            # Un solo escaneo con CASE (1.16.0) en vez de dos.
            totals = conn.execute(
                """SELECT
                     SUM(CASE WHEN deleted_at IS NULL THEN 1 ELSE 0 END)
                       AS files,
                     COALESCE(SUM(CASE WHEN deleted_at IS NULL
                                       THEN size END),0) AS logical_bytes,
                     COALESCE(SUM(CASE WHEN deleted_at IS NULL
                                       THEN favorite END),0)
                       AS favorite_files,
                     SUM(CASE WHEN deleted_at IS NOT NULL THEN 1 ELSE 0 END)
                       AS trashed_c,
                     COALESCE(SUM(CASE WHEN deleted_at IS NOT NULL
                                       THEN size END),0)
                       AS trashed_logical_bytes,
                     MIN(deleted_at) AS oldest_deleted_at,
                     MAX(deleted_at) AS newest_deleted_at
                   FROM files"""
            ).fetchone()
            trashed = {
                "c": totals["trashed_c"] or 0,
                "logical_bytes": totals["trashed_logical_bytes"],
                "oldest_deleted_at": totals["oldest_deleted_at"],
                "newest_deleted_at": totals["newest_deleted_at"],
            }
            trashed_physical = conn.execute(
                """SELECT COALESCE(SUM(size),0) AS bytes FROM (
                       SELECT sha256, MAX(size) AS size FROM files
                         INDEXED BY idx_files_trash_cover
                       WHERE deleted_at IS NOT NULL
                         AND sha256 NOT IN (
                             SELECT sha256 FROM files
                               INDEXED BY idx_files_live_sha_cover
                             WHERE deleted_at IS NULL)
                       GROUP BY sha256)"""
            ).fetchone()["bytes"]
            folders = conn.execute(
                "SELECT COUNT(*) c FROM folders WHERE deleted_at IS NULL"
            ).fetchone()["c"]
            physical = conn.execute(
                """SELECT COALESCE(SUM(size),0) AS bytes FROM (
                       SELECT sha256, MAX(size) AS size FROM (
                           SELECT sha256, size FROM files
                            WHERE deleted_at IS NULL
                           UNION ALL
                           SELECT v.sha256, v.size FROM file_versions v
                             JOIN files f ON f.id=v.file_id
                            WHERE f.deleted_at IS NULL
                       ) GROUP BY sha256)"""
            ).fetchone()["bytes"]
            unbacked = conn.execute(
                """SELECT COALESCE(SUM(size),0) AS bytes FROM (
                       SELECT sha256, MAX(size) AS size FROM files
                         INDEXED BY idx_files_live_sha_cover
                       WHERE deleted_at IS NULL AND backed_up_at IS NULL GROUP BY sha256)"""
            ).fetchone()["bytes"]
            last_backup = conn.execute(
                "SELECT MAX(confirmed_at) AS ts FROM backups WHERE confirmed_at IS NOT NULL"
            ).fetchone()["ts"]
        disk = self.storage.disk_usage()
        quota_ratio = physical / self.config.quota_bytes if self.config.quota_bytes else 0
        return {
            "files": totals["files"] or 0,
            "favorite_files": totals["favorite_files"],
            "trashed_files": trashed["c"],
            "trashed_logical_bytes": trashed["logical_bytes"],
            # Object bytes present only in the trash (distinct SHA):
            # what emptying the trash would free, derivatives aside.
            "trashed_only_physical_bytes": trashed_physical,
            "trashed_oldest_deleted_at": trashed["oldest_deleted_at"],
            "trashed_newest_deleted_at": trashed["newest_deleted_at"],
            # Retention is manual-only: no automatic purge, ever.
            "trash_auto_purge": False,
            "folders": folders,
            "logical_bytes": totals["logical_bytes"],
            "physical_bytes": physical,
            "unbacked_bytes": unbacked,
            "quota_bytes": self.config.quota_bytes,
            "quota_used_ratio": round(quota_ratio, 4),
            "backup_threshold_bytes": self.config.backup_threshold_bytes,
            "backup_recommended": unbacked >= self.config.backup_threshold_bytes or quota_ratio >= 0.80,
            "disk_total_bytes": disk.total,
            "disk_free_bytes": disk.free,
            "last_confirmed_backup_at": last_backup,
            "pillow_available": self.storage.pillow_available,
            "server_version": __version__,
        }
