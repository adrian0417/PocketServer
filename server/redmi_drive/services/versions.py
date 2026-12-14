from __future__ import annotations

from pathlib import Path

from ..db import Database
from ..errors import ConflictError, NotFoundError
from ..http.serializers import file_to_dict, version_to_dict
from ..motion import detect_motion, motion_values
from ..repositories import (ActivityRepository, FileRepository,
                            VersionRepository)
from ..storage import Storage
from ..validation import now_ts


class VersionService:
    """Versiones de documentos/archivos (1.15.0).

    Regla clara: solo crea versión (a) la acción explícita «nueva
    versión» sobre un archivo, o (b) una subida MANUAL con el mismo
    nombre en la misma carpeta y contenido distinto. La subida
    automática (source=auto) y los clientes viejos (sin source) nunca
    crean versiones: siguen creando archivos/deduplicando como antes,
    así el carrete no genera ruido. Mismo SHA = sin versión nueva.

    La fila ``files`` es siempre el contenido actual (compatibilidad);
    ``file_versions`` es historial append-only. Restaurar una versión
    antigua añade una versión nueva con ese contenido: la posterior
    nunca se pierde.
    """

    def __init__(self, db: Database, files: FileRepository,
                 versions: VersionRepository, storage: Storage,
                 activity=None):
        self.db = db
        self.files = files
        self.versions = versions
        self.storage = storage
        self.activity = activity or ActivityRepository(db)

    # -- núcleo reutilizable por subidas --------------------------------
    def apply_new_content(self, conn, *, target, name, mime, size,
                          sha256, object_path, thumb_path, preview_path,
                          device_id, source, ts=None, taken_at=None,
                          taken_source=None, motion="auto"):
        """Sustituye el contenido actual conservando el anterior.

        Devuelve (fila_actualizada, versión_creada|None). Si el SHA es
        el actual no se crea ruido. Favorito/carpeta/álbumes/etiquetas/
        comentarios se conservan; el backup externo vuelve a pendiente
        porque hay contenido/historial nuevo que copiar fuera.
        """
        ts = now_ts() if ts is None else ts
        self.versions.ensure_initial(conn, target, ts=ts)
        if target["sha256"] == sha256:
            return target, None
        version = self.versions.append(
            conn, file_id=target["id"], name=name, mime=mime, size=size,
            sha256=sha256, object_path=object_path,
            thumb_path=thumb_path, preview_path=preview_path,
            device_id=device_id, source=source, ts=ts)
        status = "processed" if thumb_path and preview_path else "stored"
        # Motion del contenido nuevo (1.27.0): nunca heredar el del
        # contenido anterior; "auto" detecta sobre el objeto.
        if motion == "auto":
            motion = detect_motion(object_path, mime=mime)
        conn.execute(
            """UPDATE files SET mime=?, size=?, sha256=?, object_path=?,
                   thumb_path=?, preview_path=?, status=?,
                   derivative_error=NULL, width=NULL, height=NULL,
                   duration_ms=NULL, codec=NULL, version_no=?,
                   is_motion=?, motion_offset=?, motion_length=?,
                   motion_duration_ms=?,
                   backup_ready_at=NULL, backed_up_at=NULL,
                   updated_at=?,
                   taken_at=COALESCE(?, taken_at),
                   taken_source=CASE WHEN ? IS NOT NULL
                                     THEN ? ELSE taken_source END
                WHERE id=?""",
            (mime, size, sha256, str(object_path),
             str(thumb_path) if thumb_path else None,
             str(preview_path) if preview_path else None, status,
             version["version_no"], *motion_values(motion),
             ts, taken_at, taken_at,
             taken_source, target["id"]))
        updated = self.files.get(conn, target["id"])
        self.activity.record(
            conn, event="version_create", target_type="file",
            target_id=target["id"], target_name=updated["name"],
            item_count=version["version_no"], device_id=device_id,
            created_at=ts)
        return updated, version

    def find_manual_target(self, conn, *, name, folder_id, folder):
        """Archivo vivo con mismo nombre/carpeta (el más reciente si
        hay duplicados legacy con ese nombre)."""
        if folder_id is not None:
            row = conn.execute(
                """SELECT * FROM files
                    WHERE deleted_at IS NULL AND folder_id=?
                      AND lower(name)=lower(?)
                    ORDER BY updated_at DESC, created_at DESC, id DESC
                    LIMIT 1""", (folder_id, name)).fetchone()
        else:
            row = conn.execute(
                """SELECT * FROM files
                    WHERE deleted_at IS NULL AND folder_id IS NULL
                      AND folder=? AND lower(name)=lower(?)
                    ORDER BY updated_at DESC, created_at DESC, id DESC
                    LIMIT 1""", (folder or "", name)).fetchone()
        return row

    # -- API -------------------------------------------------------------
    def _file_or_404(self, conn, file_id):
        row = self.files.get(conn, file_id)
        if not row:
            raise NotFoundError("Archivo no encontrado")
        return row

    def list_versions(self, file_id: str) -> dict:
        with self.db.connect() as conn:
            file_row = self._file_or_404(conn, file_id)
            self.versions.ensure_initial(conn, file_row, ts=now_ts())
            rows = self.versions.list_for_file(conn, file_id)
            current = file_row["version_no"] if "version_no" in \
                file_row.keys() else rows[0]["version_no"] if rows else 1
        return {
            "file": file_to_dict(file_row),
            "versions": [version_to_dict(r, current_version_no=current)
                         for r in rows],
            "current_version_no": current,
        }

    def version_binary(self, file_id: str, version_id: str):
        with self.db.connect() as conn:
            file_row = self._file_or_404(conn, file_id)
            if file_row["deleted_at"] is not None:
                raise NotFoundError("Archivo no encontrado")
            version = self.versions.get_for_file(conn, file_id, version_id)
        if not version:
            raise NotFoundError("Versión no encontrada",
                                code="version_not_found")
        path = Path(version["object_path"])
        if not path.is_file():
            raise NotFoundError("Objeto de la versión no encontrado",
                                code="version_object_missing")
        return path, version["mime"], version["name"]

    def restore_version(self, file_id: str, version_id: str, *,
                        auth=None, ip: str = "") -> dict:
        ts = now_ts()
        with self.storage.mutation_lock, self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            file_row = self._file_or_404(conn, file_id)
            if file_row["deleted_at"] is not None:
                raise ConflictError(
                    "Restaura primero el archivo de la papelera",
                    code="file_trashed")
            version = self.versions.get_for_file(conn, file_id, version_id)
            if not version:
                raise NotFoundError("Versión no encontrada",
                                    code="version_not_found")
            if version["sha256"] == file_row["sha256"]:
                return {"restored": False, "already_current": True,
                        "file": file_to_dict(file_row),
                        "version": version_to_dict(
                            version,
                            current_version_no=file_row["version_no"])}
            updated, created = self.apply_new_content(
                conn, target=file_row, name=file_row["name"],
                mime=version["mime"], size=version["size"],
                sha256=version["sha256"],
                object_path=version["object_path"],
                thumb_path=version["thumb_path"],
                preview_path=version["preview_path"],
                device_id=getattr(auth, "device_id", None),
                source="restore", ts=ts)
            # apply_new_content registra version_create; el evento
            # específico de restauración sustituye en actividad a
            # efectos de lectura (ambos sin contenido sensible).
            self.activity.record(
                conn, event="version_restore", target_type="file",
                target_id=file_id, target_name=updated["name"],
                item_count=version["version_no"],
                device_id=getattr(auth, "device_id", None), created_at=ts)
        self.storage.process_derivatives_async(file_id)
        return {"restored": True, "already_current": False,
                "file": file_to_dict(updated),
                "version": version_to_dict(
                    created, current_version_no=created["version_no"]),
                "restored_from_version_no": version["version_no"]}
