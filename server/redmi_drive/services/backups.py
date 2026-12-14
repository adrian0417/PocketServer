from __future__ import annotations

import hashlib
import io
import json
import sqlite3
import tarfile
import time
import uuid
from pathlib import Path

from ..config import Config
from ..db import Database
from ..errors import (ConflictError, NotFoundError,
                      UnprocessableError, ValidationError)
from ..http.serializers import backup_to_dict
from ..repositories import AlbumRepository, BackupRepository
from ..storage import Storage
from ..validation import now_ts, parse_int


class BackupService:
    """Incremental backup packages.

    Lifecycle: create -> ``ready`` (package on disk, files only marked
    ``backup_ready_at``) -> download -> confirm (package integrity is
    re-validated, then files are marked ``backed_up_at``). Confirming is
    idempotent. A confirmed package may be deleted locally afterwards;
    that is reported as ``status="confirmed"`` with
    ``package_available=False``, not as an error state.

    Packages also carry referenced derivatives: every thumb/preview of the
    files in the package, plus every client-supplied derivative
    (``derivatives/client/...``) referenced by a live row, so a derivative
    added after its original was confirmed is caught up by the next
    package. Client derivatives are not regenerable server-side (no
    ffmpeg/PDF renderer); server WebP derivatives of already-backed-up
    images are not repeated, restore nulls them and the API falls back to
    the original. The manifest lists them under ``derivatives`` with
    SHA-256/size; old packages without that key restore as before.
    """

    def __init__(self, config: Config, db: Database, backups: BackupRepository, storage: Storage, albums: AlbumRepository | None = None):
        self.config = config
        self.db = db
        self.backups = backups
        self.storage = storage
        self.albums = albums or AlbumRepository(db)

    # -- queries ---------------------------------------------------------
    def list_backups(self, query: dict) -> dict:
        limit = parse_int(_first(query, "limit"), 100, minimum=1, maximum=1000, field="limit")
        offset = parse_int(_first(query, "offset"), 0, minimum=0, field="offset")
        with self.db.connect() as conn:
            rows = self.backups.list_all(conn, limit, offset)
        return {"backups": [backup_to_dict(r) for r in rows]}

    def get_backup(self, backup_id: str):
        with self.db.connect() as conn:
            row = self.backups.get(conn, backup_id)
        if not row:
            raise NotFoundError("Backup no encontrado", code="backup_not_found")
        return row

    def get_backup_dict(self, backup_id: str) -> dict:
        return {"backup": backup_to_dict(self.get_backup(backup_id))}

    def download_backup(self, backup_id: str) -> tuple[Path, dict]:
        """Return (package_path, backup_dict) or raise a clear 409."""
        row = self.get_backup(backup_id)
        path = Path(row["package_path"])
        if not path.is_file():
            raise ConflictError(
                "El paquete de backup ya no está en el servidor",
                code="backup_package_missing",
                backup=backup_to_dict(row),
            )
        return path, backup_to_dict(row)

    # -- integrity -------------------------------------------------------
    def _verify_package(self, row) -> None:
        """Raise 409/422 if the package is missing or corrupt."""
        path = Path(row["package_path"])
        if not path.is_file():
            raise ConflictError(
                "El paquete de backup ya no está en el servidor; no se confirma nada",
                code="backup_package_missing",
                backup=backup_to_dict(row),
            )
        actual_size = path.stat().st_size
        if actual_size != row["size"]:
            raise UnprocessableError(
                "El tamaño del paquete no coincide con el registrado; no se confirma nada",
                code="backup_package_corrupt",
                expected_size=row["size"], actual_size=actual_size,
                backup=backup_to_dict(row),
            )
        actual_sha = self.storage.sha256_file(path)
        if actual_sha != row["package_sha256"]:
            raise UnprocessableError(
                "El SHA-256 del paquete no coincide con el registrado; no se confirma nada",
                code="backup_package_corrupt",
                expected_sha256=row["package_sha256"], actual_sha256=actual_sha,
                backup=backup_to_dict(row),
            )

    def _package_intact(self, row) -> bool:
        try:
            self._verify_package(row)
            return True
        except (ConflictError, UnprocessableError):
            return False

    def _metadata_fingerprint(self, conn) -> str:
        """Huella de metadatos que solo viajan en el snapshot
        (etiquetas/comentarios/álbumes/versiones). Si cambia tras el
        último confirmado, se puede crear paquete solo-metadatos."""
        parts = []
        for table, sql in (
            ("tags", "SELECT id,name FROM tags ORDER BY id"),
            ("taggings", "SELECT tag_id,target_type,target_id "
                         "FROM taggings ORDER BY 1,2,3"),
            ("comments", "SELECT id,target_type,target_id,body,updated_at "
                         "FROM comments ORDER BY id"),
            ("albums", "SELECT id,name,updated_at FROM albums ORDER BY id"),
            ("album_files", "SELECT album_id,file_id,position "
                            "FROM album_files ORDER BY 1,2"),
            ("file_versions", "SELECT id,file_id,version_no,sha256 "
                              "FROM file_versions ORDER BY id"),
            # Motion (1.27.0): si el backfill marca fotos tras el
            # último confirmado, toca paquete solo-metadatos para
            # que el snapshot externo lleve las columnas al día.
            ("files_motion",
             "SELECT id,is_motion,motion_offset,motion_length,"
             "motion_duration_ms FROM files ORDER BY id"),
        ):
            exists = conn.execute(
                "SELECT 1 FROM sqlite_master WHERE type='table' "
                "AND name=?",
                ("files" if table == "files_motion" else table,),
            ).fetchone()
            if exists and table == "files_motion" and "is_motion" not in {
                    r[1] for r in conn.execute(
                        "PRAGMA table_info(files)")}:
                exists = None
            if exists:
                parts.append(table)
                parts.extend(repr(tuple(r)) for r in conn.execute(sql))
        return hashlib.sha256("\n".join(parts).encode()).hexdigest()

    # -- create ----------------------------------------------------------
    def create_backup(self) -> dict:
        with self.db.connect() as conn:
            rows = conn.execute(
                """SELECT * FROM files
                   WHERE deleted_at IS NULL AND backed_up_at IS NULL
                   ORDER BY created_at, name"""
            ).fetchall()
            ready = conn.execute(
                """SELECT * FROM backups WHERE confirmed_at IS NULL
                   ORDER BY created_at DESC, id DESC"""
            ).fetchall()
            ready_items = {
                r["id"]: {i["file_id"] for i in conn.execute(
                    "SELECT file_id FROM backup_items WHERE backup_id=?", (r["id"],))}
                for r in ready
            }
            live_derivative_rows = conn.execute(
                """SELECT thumb_path, preview_path FROM files
                   WHERE deleted_at IS NULL
                     AND (thumb_path IS NOT NULL OR preview_path IS NOT NULL)"""
            ).fetchall()
            # Álbumes (1.10.0): viajan en el snapshot del catálogo
            # (scrub solo elimina devices/audit) y además listados en
            # el manifest con sus archivos vivos.
            manifest_albums = self.albums.manifest_albums(conn)
            metadata_fingerprint = self._metadata_fingerprint(conn)
            last_confirmed_fingerprint = None
            if "metadata_fingerprint" in {
                    r[1] for r in conn.execute(
                        "PRAGMA table_info(backups)")}:
                row = conn.execute(
                    """SELECT metadata_fingerprint FROM backups
                        WHERE confirmed_at IS NOT NULL
                        ORDER BY confirmed_at DESC, created_at DESC
                        LIMIT 1""").fetchone()
                last_confirmed_fingerprint = (row[0] or "legacy") if row else None
            version_rows = []
            if rows and conn.execute(
                    "SELECT 1 FROM sqlite_master WHERE type='table' "
                    "AND name='file_versions'").fetchone():
                ids = [r["id"] for r in rows]
                version_rows = conn.execute(
                    f"""SELECT * FROM file_versions
                         WHERE file_id IN ({','.join('?' for _ in ids)})
                         ORDER BY file_id, version_no""", ids).fetchall()
            manifest_tags = []
            comments_count = 0
            if conn.execute(
                    "SELECT 1 FROM sqlite_master WHERE type='table' "
                    "AND name='tags'").fetchone():
                manifest_tags = [
                    {"id": r["id"], "name": r["name"]}
                    for r in conn.execute(
                        "SELECT id,name FROM tags ORDER BY lower(name)")]
                comments_count = conn.execute(
                    "SELECT COUNT(*) c FROM comments").fetchone()["c"]

        unbacked_ids = {r["id"] for r in rows}
        # Avoid accidental duplicates: an intact ready package that already
        # covers exactly the pending files (or any intact ready package
        # when nothing is pending) should be downloaded/confirmed instead
        # of creating an identical new one. A missing/corrupt ready
        # package does not block creation, so it can be regenerated.
        # If new files arrived since the ready package, a new package is
        # created containing all still-unconfirmed files (superset), so
        # the newest package never silently depends on an unconfirmed one.
        metadata_only = not rows and \
            metadata_fingerprint != last_confirmed_fingerprint and \
            last_confirmed_fingerprint is not None
        for candidate in ready:
            candidate_fp = candidate["metadata_fingerprint"] if \
                "metadata_fingerprint" in candidate.keys() else None
            covers = ready_items[candidate["id"]] == unbacked_ids \
                if unbacked_ids else candidate_fp == metadata_fingerprint
            if covers and self._package_intact(candidate):
                raise ConflictError(
                    "Ya hay un paquete de backup listo sin confirmar",
                    code="backup_already_ready",
                    backup=backup_to_dict(candidate),
                )
        if not rows and not metadata_only:
            raise ConflictError(
                "No hay archivos sin backup externo; no se crea un paquete vacío",
                code="no_unbacked_files",
            )

        backup_id = str(uuid.uuid4())
        timestamp = time.strftime("%Y%m%d-%H%M%S", time.gmtime())
        filename = f"neststore-backup-{timestamp}-{backup_id[:8]}.tar.gz"
        package_path = self.config.backups_dir / filename
        manifest_files = []
        unique_objects: dict[str, Path] = {}
        derivatives = self._collect_derivatives(list(rows) + list(version_rows), live_derivative_rows)
        for row in rows:
            obj = Path(row["object_path"])
            if not obj.is_file():
                raise ConflictError(
                    f"Falta el objeto de {row['name']}; no se crea el paquete",
                    code="object_missing", file_id=row["id"],
                )
            if self.storage.sha256_file(obj) != row["sha256"]:
                raise UnprocessableError(
                    f"Hash no válido para {row['name']}; no se crea el paquete",
                    code="object_corrupt", file_id=row["id"],
                )
            unique_objects[row["sha256"]] = obj
            manifest_files.append({
                "id": row["id"], "name": row["name"], "folder": row["folder"],
                "folder_id": row["folder_id"], "favorite": bool(row["favorite"]),
                "mime": row["mime"], "size": row["size"], "sha256": row["sha256"],
                "object": f"objects/{row['sha256'][:2]}/{row['sha256'][2:4]}/{row['sha256']}",
                "thumbnail": self._included_derivative_arcname(row["thumb_path"], derivatives),
                "preview": self._included_derivative_arcname(row["preview_path"], derivatives),
                "created_at": row["created_at"],
                "taken_at": row["taken_at"] if "taken_at" in row.keys() else None,
                "taken_source": row["taken_source"]
                if "taken_source" in row.keys() else None,
                # Motion (1.27.0): el original viaja entero como
                # objeto y las columnas en el snapshot; el manifest
                # las declara para verificar sin abrir el catálogo.
                "is_motion": bool(row["is_motion"])
                if "is_motion" in row.keys() else False,
                "motion_offset": row["motion_offset"]
                if "is_motion" in row.keys() and row["is_motion"]
                else None,
                "motion_length": row["motion_length"]
                if "is_motion" in row.keys() and row["is_motion"]
                else None,
                "motion_duration_ms": row["motion_duration_ms"]
                if "is_motion" in row.keys() and row["is_motion"]
                else None,
            })
        manifest_versions = []
        for version in version_rows:
            obj = Path(version["object_path"])
            if not obj.is_file():
                raise ConflictError(
                    f"Falta el objeto de una versión de {version['name']}; "
                    "no se crea el paquete",
                    code="object_missing", file_id=version["file_id"])
            if self.storage.sha256_file(obj) != version["sha256"]:
                raise UnprocessableError(
                    f"Hash no válido en una versión de {version['name']}",
                    code="object_corrupt", file_id=version["file_id"])
            unique_objects[version["sha256"]] = obj
            manifest_versions.append({
                "id": version["id"], "file_id": version["file_id"],
                "version_no": version["version_no"],
                "name": version["name"], "mime": version["mime"],
                "size": version["size"], "sha256": version["sha256"],
                "object": f"objects/{version['sha256'][:2]}/"
                          f"{version['sha256'][2:4]}/{version['sha256']}",
                "thumbnail": self._included_derivative_arcname(
                    version["thumb_path"], derivatives),
                "preview": self._included_derivative_arcname(
                    version["preview_path"], derivatives),
                "source": version["source"],
                "created_at": version["created_at"],
            })
        manifest = {
            "format": "redmi-drive-backup-v1",
            "backup_id": backup_id,
            "created_at": now_ts(),
            "files": manifest_files,
            "albums": manifest_albums,
            "versions": manifest_versions,
            "tags": manifest_tags,
            "comments_count": comments_count,
            "metadata_fingerprint": metadata_fingerprint,
            "metadata_only": metadata_only,
            "derivatives": [
                {"path": arcname, "sha256": self.storage.sha256_file(path),
                 "size": path.stat().st_size}
                for arcname, path in sorted(derivatives.items())
            ],
        }
        readme = (
            "Paquete incremental de NestStore Drive.\n"
            "Contiene objetos direccionados por SHA-256, derivados referenciados\n"
            "(derivatives/, incluidos los del cliente en derivatives/client/),\n"
            "manifest.json y catalog.sqlite3.\n"
            "NO contiene la frase maestra, tokens/hash de dispositivos, la\n"
            "auditoría, actividad ni enlaces temporales: tras restaurar hay\n"
            "que\n"
            "reemparejar cada dispositivo y crear enlaces nuevos.\n"
            "Conserva TODOS los paquetes confirmados en orden: cada uno solo\n"
            "contiene los objetos nuevos desde el anterior confirmado.\n"
            "Restauración: python3 tools/restore_backup.py paquete1.tar.gz "
            "[paquete2.tar.gz ...] --dest DIRECTORIO_DATOS\n"
            "Verifica los hashes del manifiesto antes de considerar el backup válido.\n"
        ).encode()
        snapshot_path = self.config.backups_dir / f".catalog-{backup_id}.sqlite3"
        source = self.db.raw_connect()
        try:
            destination = sqlite3.connect(snapshot_path)
            try:
                source.backup(destination)
            finally:
                destination.close()
        finally:
            source.close()
        self._scrub_snapshot(snapshot_path)
        try:
            with tarfile.open(package_path, "w:gz", compresslevel=6) as tar:
                for sha256, obj in sorted(unique_objects.items()):
                    tar.add(obj, arcname=f"objects/{sha256[:2]}/{sha256[2:4]}/{sha256}")
                for arcname, path in sorted(derivatives.items()):
                    tar.add(path, arcname=arcname)
                for arcname, payload in (
                    ("manifest.json", json.dumps(manifest, ensure_ascii=False, indent=2).encode()),
                    ("README.txt", readme),
                ):
                    info = tarfile.TarInfo(arcname)
                    info.size = len(payload)
                    info.mtime = now_ts()
                    tar.addfile(info, io.BytesIO(payload))
                tar.add(snapshot_path, arcname="catalog.sqlite3")
        except Exception:
            package_path.unlink(missing_ok=True)
            raise
        finally:
            snapshot_path.unlink(missing_ok=True)
        package_sha = self.storage.sha256_file(package_path)
        sidecar = self.config.backups_dir / f"{filename}.sha256"
        sidecar.write_text(f"{package_sha}  {filename}\n", encoding="utf-8")
        ts = now_ts()
        try:
            with self.db.connect() as conn:
                if "metadata_fingerprint" in {
                        r[1] for r in conn.execute(
                            "PRAGMA table_info(backups)")}:
                    conn.execute(
                        """INSERT INTO backups(id,filename,package_path,package_sha256,size,file_count,created_at,metadata_fingerprint)
                           VALUES(?,?,?,?,?,?,?,?)""",
                        (backup_id, filename, str(package_path), package_sha,
                         package_path.stat().st_size, len(rows), ts,
                         metadata_fingerprint),
                    )
                else:
                    conn.execute(
                        """INSERT INTO backups(id,filename,package_path,package_sha256,size,file_count,created_at)
                           VALUES(?,?,?,?,?,?,?)""",
                        (backup_id, filename, str(package_path), package_sha,
                         package_path.stat().st_size, len(rows), ts),
                    )
                conn.executemany(
                    "INSERT INTO backup_items(backup_id,file_id) VALUES(?,?)",
                    [(backup_id, row["id"]) for row in rows],
                )
                # Only "ready", never backed_up_at: that happens on confirm,
                # after the package has actually been copied outside.
                conn.executemany(
                    "UPDATE files SET backup_ready_at=?, updated_at=? WHERE id=?",
                    [(ts, ts, row["id"]) for row in rows],
                )
                row = self.backups.get(conn, backup_id)
        except Exception:
            package_path.unlink(missing_ok=True)
            sidecar.unlink(missing_ok=True)
            raise
        return backup_to_dict(row)

    @staticmethod
    def _scrub_snapshot(snapshot_path: Path) -> None:
        """Remove devices/audit from the exported catalog snapshot.

        Device token hashes must never leave the server in a backup
        (a leaked package would otherwise hand out credential material
        and restoring could resurrect revoked devices). VACUUM rebuilds
        the file so dropped pages cannot retain hashes either.
        """
        conn = sqlite3.connect(snapshot_path)
        try:
            conn.execute("DROP TABLE IF EXISTS devices")
            conn.execute("DROP TABLE IF EXISTS audit_log")
            conn.execute("DROP TABLE IF EXISTS shares")
            conn.execute("DROP TABLE IF EXISTS activity_log")
            # C2: ubicación e invitados nunca viajan en backups.
            conn.execute("DROP TABLE IF EXISTS file_locations")
            conn.execute("DROP TABLE IF EXISTS location_settings")
            conn.execute("DROP TABLE IF EXISTS guests")
            conn.execute("DROP TABLE IF EXISTS sync_pins")
            # C3: programación, perfiles de dispositivo y ajustes de
            # personas tampoco viajan; y la referencia al .rdbk se
            # limpia (el paquete cifrado no va dentro del .tar.gz).
            conn.execute("DROP TABLE IF EXISTS backup_schedule")
            conn.execute("DROP TABLE IF EXISTS device_profiles")
            conn.execute("DROP TABLE IF EXISTS people_settings")
            # Fiabilidad: ajustes/historial locales no viajan; la
            # evidencia de confirmación sí es metadato del paquete
            # (tipo/SHA/tamaño/etiqueta, sin secretos) y se conserva.
            conn.execute("DROP TABLE IF EXISTS reliability_settings")
            conn.execute("DROP TABLE IF EXISTS integrity_runs")
            # Clúster (1.29.0): identidad/pares/catálogo CRDT/réplicas
            # no viajan; restaurar no resucita nodos ni códigos QR.
            for _table in ("cluster_state", "cluster_nodes",
                           "cluster_catalog", "cluster_conflicts",
                           "cluster_replicas", "cluster_join_codes",
                           "cluster_jobs", "cluster_compute_settings",
                           "cluster_service_placements",
                           "cluster_artifacts"):
                conn.execute(f"DROP TABLE IF EXISTS {_table}")
            # Familia (1.31.0): usuarios/espacios/permisos viajan
            # (propiedad sin secretos); invitaciones y acceso remoto
            # NO (código hasheado/endpoint no resucitan al restaurar).
            # Bloque D (1.32.0): personas solo locales y estado
            # personal (cola/historial/marcadores/tags derivados)
            # NO viajan; álbumes inteligentes/playlists/preferencias
            # de recuerdos sí (metadatos sin secretos).
            for _table in ("people", "person_files", "music_plays",
                           "music_queue_state", "media_metadata",
                           "document_bookmarks"):
                conn.execute(f"DROP TABLE IF EXISTS {_table}")
            conn.execute("DROP TABLE IF EXISTS invitations")
            conn.execute("DROP TABLE IF EXISTS remote_access_settings")
            cols = {r[1] for r in conn.execute("PRAGMA table_info(backups)")}
            if "encrypted_filename" in cols:
                conn.execute(
                    "UPDATE backups SET encrypted_filename=NULL, "
                    "encrypted_sha256=NULL, encrypted_size=NULL, "
                    "encrypted_at=NULL")
            fcols = {r[1] for r in conn.execute("PRAGMA table_info(files)")}
            if "device_id" in fcols:
                conn.execute("UPDATE files SET device_id=NULL")
            conn.commit()
            conn.execute("PRAGMA journal_mode=DELETE")
            conn.execute("VACUUM")
            conn.commit()
        finally:
            conn.close()
        for suffix in ("-wal", "-shm", "-journal"):
            Path(str(snapshot_path) + suffix).unlink(missing_ok=True)

    # -- derivatives -----------------------------------------------------
    def _derivative_arcname(self, stored_path: str | None) -> str | None:
        """Tar arcname for a catalog derivative path, or None if the path
        is not under derivatives/ (legacy/foreign paths are not packaged;
        restore nulls them) or the file is gone (a missing derivative must
        not block backing up the originals)."""
        if not stored_path:
            return None
        path = Path(stored_path)
        for candidate in (path, path.resolve()):
            try:
                relative = candidate.relative_to(self.config.derivatives_dir)
                break
            except ValueError:
                continue
        else:
            return None
        if not path.is_file():
            return None
        return f"derivatives/{relative.as_posix()}"

    def _included_derivative_arcname(self, stored_path, derivatives) -> str | None:
        arcname = self._derivative_arcname(stored_path)
        return arcname if arcname in derivatives else None

    def _collect_derivatives(self, package_rows, live_rows) -> dict[str, Path]:
        """arcname -> path for every derivative this package carries:
        all referenced derivatives of the packaged files, plus every
        client derivative referenced by any live row (catch-up for
        derivatives added after their original was confirmed)."""
        collected: dict[str, Path] = {}

        def add(stored_path, *, client_only: bool) -> None:
            arcname = self._derivative_arcname(stored_path)
            if arcname is None:
                return
            if client_only and not arcname.startswith("derivatives/client/"):
                return
            collected[arcname] = Path(stored_path)

        for row in package_rows:
            add(row["thumb_path"], client_only=False)
            add(row["preview_path"], client_only=False)
        for row in live_rows:
            add(row["thumb_path"], client_only=True)
            add(row["preview_path"], client_only=True)
        return collected

    # -- confirm ---------------------------------------------------------
    # Evidencia exigida para confirmar (1.25.0): sin ella no se
    # confirma nada, aunque el paquete del servidor esté íntegro.
    # La evidencia prueba qué copia externa dice tener el dueño
    # (tipo + SHA-256 + tamaño exactos + reconocimiento explícito);
    # no puede probar que el disco externo exista, y no se finge.
    EVIDENCE_TYPES = ("verified_download", "manual_external",
                      "encrypted_download")

    def _validate_evidence(self, row, evidence) -> dict:
        if not isinstance(evidence, dict) or not evidence:
            raise UnprocessableError(
                "Falta la evidencia de la copia externa: confirma "
                "solo tras descargar el paquete, copiarlo fuera de "
                "NestStore y verificar su SHA-256/tamaño. Sin "
                "evidencia no se confirma nada.",
                code="backup_evidence_required",
                backup=backup_to_dict(row))
        kind = evidence.get("type")
        if kind not in self.EVIDENCE_TYPES:
            raise ValidationError(
                "evidence.type debe ser verified_download, "
                "manual_external o encrypted_download",
                code="backup_evidence_invalid")
        if evidence.get("external_copy_ack") is not True:
            raise UnprocessableError(
                "Falta el reconocimiento explícito de que la copia "
                "está fuera de NestStore y es legible allí.",
                code="backup_evidence_required",
                backup=backup_to_dict(row))
        if kind == "encrypted_download":
            want_sha = row["encrypted_sha256"] \
                if "encrypted_sha256" in row.keys() else None
            want_size = row["encrypted_size"] \
                if "encrypted_size" in row.keys() else None
            if not want_sha:
                raise UnprocessableError(
                    "Este paquete no tiene versión cifrada que "
                    "evidenciar", code="backup_not_encrypted",
                    backup=backup_to_dict(row))
        else:
            want_sha, want_size = row["package_sha256"], row["size"]
        sha = str(evidence.get("sha256") or "").lower()
        size = evidence.get("size")
        if sha != want_sha or isinstance(size, bool) \
                or size != want_size:
            raise UnprocessableError(
                "La evidencia no coincide con el paquete "
                "(SHA-256/tamaño): no se confirma nada. Vuelve a "
                "descargar y verificar la copia externa.",
                code="backup_evidence_mismatch",
                expected_sha256=want_sha, expected_size=want_size,
                backup=backup_to_dict(row))
        label = str(evidence.get("destination_label") or "").strip()
        # Etiqueta libre del dueño, nunca una ruta: se acota y se
        # quitan separadores para no filtrar estructura de disco.
        label = label.replace("/", " ").replace("\\", " ")[:80]
        return {"type": kind, "sha256": sha, "size": int(size),
                "destination_label": label or None}

    def confirm_backup(self, backup_id: str, evidence: dict | None = None,
                       *, auth=None) -> dict:
        row = self.get_backup(backup_id)
        if row["confirmed_at"] is not None:
            return self._confirm_payload(row, already_confirmed=True)
        # Validate integrity BEFORE marking anything: a missing/corrupt
        # package must never mark files as backed up.
        self._verify_package(row)
        checked = self._validate_evidence(row, evidence)
        ts = now_ts()
        device_id = getattr(auth, "device_id", None)
        with self.db.connect() as conn:
            cols = {r[1] for r in conn.execute(
                "PRAGMA table_info(backups)")}
            if "confirm_evidence_type" in cols:
                cursor = conn.execute(
                    """UPDATE backups SET confirmed_at=?,
                         confirm_evidence_type=?,
                         confirm_evidence_sha256=?,
                         confirm_evidence_size=?,
                         confirm_destination_label=?,
                         confirmed_by_device_id=?
                       WHERE id=? AND confirmed_at IS NULL""",
                    (ts, checked["type"], checked["sha256"],
                     checked["size"], checked["destination_label"],
                     device_id, backup_id),
                )
            else:
                cursor = conn.execute(
                    "UPDATE backups SET confirmed_at=? WHERE id=? AND confirmed_at IS NULL",
                    (ts, backup_id),
                )
            if cursor.rowcount == 0:
                # Confirmed concurrently; keep the original timestamp.
                return self._confirm_payload(self.backups.get(conn, backup_id),
                                             already_confirmed=True)
            conn.execute(
                """UPDATE files SET backed_up_at=COALESCE(backed_up_at, ?), updated_at=?
                   WHERE id IN (SELECT file_id FROM backup_items WHERE backup_id=?)""",
                (ts, ts, backup_id),
            )
            row = self.backups.get(conn, backup_id)
        return self._confirm_payload(row, already_confirmed=False)

    @staticmethod
    def _confirm_payload(row, *, already_confirmed: bool) -> dict:
        payload = backup_to_dict(row)
        return {
            "id": row["id"],
            "confirmed": True,
            "confirmed_at": row["confirmed_at"],
            "already_confirmed": already_confirmed,
            "status": payload["status"],
            "package_available": payload["package_available"],
            "backup": payload,
        }


def _first(query: dict, key: str):
    values = query.get(key)
    return values[0] if values else None
