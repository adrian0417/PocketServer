from __future__ import annotations

from ..db import Database
from ..errors import ConflictError, ValidationError
from ..http.serializers import file_to_dict
from ..repositories import ActivityRepository, ShareRepository
from ..validation import now_ts, parse_int, validate_file_ids


def _first(query, key):
    values = query.get(key)
    return values[0] if values else None


class CleanupService:
    """Duplicados/limpieza y manifiesto offline (1.15.0).

    Solo acciones seguras: papelera lógica (conservando al menos una
    copia viva por SHA) y restaurar. Nunca purga, ni automática ni
    desde aquí. Agregados en pocas consultas (sin N+1): resumen,
    página de grupos, archivos de esos grupos, grandes y papelera
    antigua.
    """

    def __init__(self, db: Database, activity=None, shares=None):
        self.db = db
        self.activity = activity or ActivityRepository(db)
        self.shares = shares or ShareRepository(db)

    def cleanup(self, query: dict) -> dict:
        limit = parse_int(_first(query, "limit"), 20, minimum=1,
                          maximum=100, field="limit")
        offset = parse_int(_first(query, "offset"), 0, minimum=0,
                           field="offset")
        trash_days = parse_int(_first(query, "trash_older_than_days"), 30,
                               minimum=0, maximum=3650,
                               field="trash_older_than_days")
        large_limit = parse_int(_first(query, "large_limit"), 20,
                                minimum=1, maximum=100, field="large_limit")
        ts = now_ts()
        cutoff = ts - trash_days * 86400
        with self.db.connect() as conn:
            summary = conn.execute(
                """SELECT COUNT(*) AS groups_count,
                          COALESCE(SUM(copies),0) AS copies,
                          COALESCE(SUM(copies-1),0) AS redundant_copies,
                          COALESCE(SUM(size*(copies-1)),0)
                              AS redundant_logical_bytes
                     FROM (SELECT sha256, COUNT(*) AS copies,
                                  MAX(size) AS size
                             FROM files INDEXED BY idx_files_live_sha_cover
                            WHERE deleted_at IS NULL
                            GROUP BY sha256 HAVING COUNT(*)>1)""").fetchone()
            groups = conn.execute(
                """SELECT sha256, COUNT(*) AS copies, MAX(size) AS size,
                          MAX(favorite) AS any_favorite,
                          MIN(created_at) AS oldest_at
                     FROM files INDEXED BY idx_files_live_sha_cover
                    WHERE deleted_at IS NULL
                    GROUP BY sha256 HAVING COUNT(*)>1
                    ORDER BY size*(copies-1) DESC, sha256
                    LIMIT ? OFFSET ?""", (limit, offset)).fetchall()
            files_by_sha: dict[str, list] = {}
            if groups:
                shas = [g["sha256"] for g in groups]
                placeholders = ",".join("?" for _ in shas)
                for row in conn.execute(
                        f"""SELECT * FROM files
                             WHERE deleted_at IS NULL
                               AND sha256 IN ({placeholders})
                             ORDER BY sha256, favorite DESC,
                                      created_at ASC, id ASC""",
                        shas):
                    files_by_sha.setdefault(row["sha256"], []).append(row)
            large = conn.execute(
                """SELECT * FROM files WHERE deleted_at IS NULL
                    ORDER BY size DESC, id LIMIT ?""",
                (large_limit,)).fetchall()
            old_trash = conn.execute(
                """SELECT * FROM files
                    WHERE deleted_at IS NOT NULL AND deleted_at<=?
                    ORDER BY deleted_at ASC, id LIMIT ?""",
                (cutoff, large_limit)).fetchall()
            trash_agg = conn.execute(
                """SELECT COUNT(*) c, COALESCE(SUM(size),0) bytes
                     FROM files
                    WHERE deleted_at IS NOT NULL AND deleted_at<=?""",
                (cutoff,)).fetchone()
        duplicate_groups = []
        for group in groups:
            copies = files_by_sha.get(group["sha256"], [])
            keeper = copies[0] if copies else None
            duplicate_groups.append({
                "sha256": group["sha256"], "size": group["size"],
                "copies": group["copies"],
                "redundant_logical_bytes":
                    group["size"] * (group["copies"] - 1),
                "keeper_file_id": keeper["id"] if keeper else None,
                "suggested_trash_ids":
                    [r["id"] for r in copies[1:]],
                "files": [file_to_dict(r) for r in copies],
            })
        return {
            "generated_at": ts,
            "summary": {
                "duplicate_groups": summary["groups_count"],
                "duplicate_copies": summary["copies"],
                "redundant_copies": summary["redundant_copies"],
                "redundant_logical_bytes":
                    summary["redundant_logical_bytes"],
                "old_trash_files": trash_agg["c"],
                "old_trash_bytes": trash_agg["bytes"],
                "trash_older_than_days": trash_days,
                "auto_purge": False,
            },
            "duplicate_groups": duplicate_groups,
            "large_files": [file_to_dict(r) for r in large],
            "old_trash": [file_to_dict(r) for r in old_trash],
            "next_offset": (offset + limit
                            if offset + limit < summary["groups_count"]
                            else None),
        }

    def cleanup_action(self, payload: dict, *, auth=None, ip="") -> dict:
        action = payload.get("action")
        if action not in ("trash_duplicates", "trash_files",
                          "restore_files", "trash_similar"):
            raise ValidationError(
                "action no válida (trash_duplicates|trash_files|"
                "restore_files|trash_similar); la limpieza nunca purga",
                code="invalid_action")
        if payload.get("confirm") is not True:
            raise ValidationError(
                "La limpieza exige confirm=true tras previsualizar",
                code="confirm_required")
        file_ids = validate_file_ids(payload.get("file_ids"))
        ts = now_ts()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            placeholders = ",".join("?" for _ in file_ids) or "NULL"
            rows = conn.execute(
                f"SELECT * FROM files WHERE id IN ({placeholders})",
                file_ids).fetchall() if file_ids else []
            by_id = {r["id"]: r for r in rows}
            if action == "restore_files":
                targets = [by_id[i] for i in file_ids
                           if i in by_id
                           and by_id[i]["deleted_at"] is not None]
                if targets:
                    ids = [r["id"] for r in targets]
                    conn.execute(
                        f"""UPDATE files SET deleted_at=NULL, updated_at=?
                             WHERE id IN ({','.join('?' for _ in ids)})""",
                        [ts, *ids])
                affected = len(targets)
                event = "cleanup_restore"
            else:
                targets = [by_id[i] for i in file_ids
                           if i in by_id and by_id[i]["deleted_at"] is None]
                if action == "trash_similar":
                    # Similares (1.19.0): contenidos DISTINTOS, así que
                    # la guarda es conservar al menos el keeper vivo y
                    # fuera de la selección; papelera lógica siempre.
                    keep_id = payload.get("keep_file_id")
                    if not keep_id or keep_id in file_ids:
                        raise ValidationError(
                            "trash_similar exige keep_file_id vivo "
                            "fuera de la selección",
                            code="keep_one_required")
                    keeper = conn.execute(
                        "SELECT deleted_at FROM files WHERE id=?",
                        (keep_id,)).fetchone()
                    if keeper is None or keeper["deleted_at"] is not None:
                        raise ConflictError(
                            "El archivo a conservar no está vivo",
                            code="keep_one_required")
                if action == "trash_duplicates" and targets:
                    # Guarda exacta: por cada SHA afectado debe quedar
                    # al menos una copia viva fuera de la selección.
                    selected_by_sha: dict[str, int] = {}
                    for row in targets:
                        selected_by_sha[row["sha256"]] = \
                            selected_by_sha.get(row["sha256"], 0) + 1
                    shas = list(selected_by_sha)
                    live_counts = {
                        r["sha256"]: r["c"] for r in conn.execute(
                            f"""SELECT sha256, COUNT(*) c FROM files
                                 WHERE deleted_at IS NULL
                                   AND sha256 IN
                                       ({','.join('?' for _ in shas)})
                                 GROUP BY sha256""", shas)}
                    for sha, selected in selected_by_sha.items():
                        if selected >= live_counts.get(sha, 0):
                            raise ConflictError(
                                "Debe quedar al menos una copia viva "
                                "de cada contenido duplicado",
                                code="keep_one_copy_required",
                                sha256=sha)
                if targets:
                    ids = [r["id"] for r in targets]
                    conn.execute(
                        f"""UPDATE files SET deleted_at=?, updated_at=?
                             WHERE deleted_at IS NULL
                               AND id IN ({','.join('?' for _ in ids)})""",
                        [ts, ts, *ids])
                    self.shares.revoke_for_targets(conn, "file", ids, ts)
                affected = len(targets)
                event = "cleanup_trash"
            skipped = len(file_ids) - affected
            if affected:
                self.activity.record(
                    conn, event=event, target_type="file", target_id=None,
                    target_name=None, item_count=affected,
                    device_id=getattr(auth, "device_id", None),
                    created_at=ts)
        return {"action": action, "affected": affected,
                "skipped": skipped, "total": len(file_ids),
                "purged": 0}

    def offline_manifest(self, query: dict) -> dict:
        """Favoritos + recientes para la caché offline del teléfono.

        Dos consultas acotadas; la política de qué original cabe la
        aplica el cliente con su límite. Sin rutas físicas.
        """
        favorites_limit = parse_int(
            _first(query, "favorites_limit"), 200, minimum=1,
            maximum=500, field="favorites_limit")
        recent_limit = parse_int(
            _first(query, "recent_limit"), 100, minimum=1,
            maximum=500, field="recent_limit")
        with self.db.connect() as conn:
            favorites = conn.execute(
                """SELECT * FROM files
                    WHERE deleted_at IS NULL AND favorite=1
                    ORDER BY updated_at DESC, id DESC LIMIT ?""",
                (favorites_limit,)).fetchall()
            recent = conn.execute(
                """SELECT * FROM files WHERE deleted_at IS NULL
                    ORDER BY created_at DESC, id DESC LIMIT ?""",
                (recent_limit,)).fetchall()
        merged: dict[str, dict] = {}
        for reason, rows in (("favorite", favorites), ("recent", recent)):
            for row in rows:
                entry = merged.get(row["id"])
                if entry is None:
                    entry = file_to_dict(row)
                    entry["offline_reasons"] = []
                    merged[row["id"]] = entry
                entry["offline_reasons"].append(reason)
        files = sorted(
            merged.values(),
            key=lambda f: (0 if "favorite" in f["offline_reasons"] else 1,
                           -f["created_at"]))
        return {"generated_at": now_ts(), "files": files,
                "policy": {
                    "original_max_bytes": 25 * 1024 * 1024,
                    "wifi_only": True,
                    "note": "Caché local, no es copia de seguridad."}}
