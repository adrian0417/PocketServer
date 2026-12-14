from __future__ import annotations

import hashlib
import mimetypes
import os
import threading
import time
import uuid
from pathlib import Path

from ..config import Config
from ..db import Database
from ..errors import ConflictError, NotFoundError, PayloadTooLargeError, UnprocessableError, ValidationError
from ..http.serializers import file_to_dict, upload_to_dict
from ..motion import detect_motion
from ..repositories import (ActivityRepository, FileRepository,
                            UploadRepository, VersionRepository)
from ..storage import Storage
from ..validation import (normalize_taken_at, now_ts, safe_logical_name,
                          validate_mime, validate_sha256)
from .files import FileService
from .folders import FolderService
from .versions import VersionService


class UploadService:
    def __init__(self, config: Config, db: Database, uploads: UploadRepository,
                 files_repo: FileRepository, file_service: FileService,
                 folders: FolderService, storage: Storage,
                 activity=None, versions=None):
        self.config = config
        self.db = db
        self.uploads = uploads
        self.files_repo = files_repo
        self.file_service = file_service
        self.folders = folders
        self.storage = storage
        self.activity = activity or ActivityRepository(db)
        self.versions = versions or VersionService(
            db, files_repo, VersionRepository(db), storage,
            activity=self.activity)
        # Hash incremental por subida (1.17.0): cada PATCH aceptado
        # alimenta el SHA-256 en memoria y complete no rehashea el
        # archivo entero. Si el servidor reinicia o el estado no
        # cuadra con el offset, complete cae al rehash de disco
        # (subidas en curso compatibles). Acotado a 128 subidas.
        self._hash_state: dict[str, list] = {}
        self._hash_lock = threading.Lock()
        # Locks por franja: dos PATCH de la misma subida se
        # serializan (offset+hash coherentes) sin bloquear archivos
        # distintos en paralelo.
        self._append_stripes = [threading.Lock() for _ in range(16)]
        # Cuota: bytes físicos cacheados TTL corto; in-flight se lee
        # siempre. Se invalida en mutaciones propias (dedup/complete).
        self._quota_cache: tuple[float, int] | None = None
        self._quota_stats = {"hits": 0, "misses": 0}

    def create_upload(self, payload: dict, *, auth=None) -> tuple[dict, int]:
        # The dedup branch creates a new reference to an existing
        # object; serialize it against purge/trash bulk mutations so
        # the object cannot be unlinked between the existence check
        # and the record insert (see Storage.mutation_lock).
        with self.storage.mutation_lock:
            return self._create_upload_locked(payload, auth=auth)

    def _create_upload_locked(self, payload: dict, *, auth=None) -> tuple[dict, int]:
        name = safe_logical_name(payload.get("name", "archivo"))
        mime = validate_mime(
            payload.get("mime"),
            fallback=mimetypes.guess_type(name)[0] or "application/octet-stream",
        )
        try:
            size = int(payload["size"])
        except (KeyError, TypeError, ValueError):
            raise ValidationError("Tamaño no válido")
        if isinstance(payload.get("size"), bool) or size < 0:
            raise ValidationError("Tamaño no válido")
        sha256 = validate_sha256(payload.get("sha256", ""))
        # taken_at opcional: cliente viejo sin el campo sigue igual;
        # numérico fuera de rango se ignora, no numérico 400. Si viene
        # fecha, su fuente es mediastore (1.10.1; el cliente viejo no
        # declara fuente y el nuevo la reconcilia aparte si hace falta).
        taken_at = normalize_taken_at(payload.get("taken_at"))
        taken_source = "mediastore" if taken_at is not None else None
        # Versiones (1.15.0): source=auto (sincronización) y legacy
        # (cliente viejo, sin source) NUNCA versionan. manual con
        # mismo nombre/carpeta y contenido distinto, o version_of
        # explícito, sí. Ver VersionService.
        upload_source = str(payload.get("source") or "legacy").lower()
        if upload_source not in ("auto", "manual", "version", "legacy"):
            raise ValidationError("source no válido (auto|manual|version)",
                                  code="invalid_source")
        version_of = payload.get("version_of_file_id") or \
            payload.get("version_of")
        if version_of:
            upload_source = "version"
            version_of = str(version_of)
        created_file_id = None
        result = None
        row = None
        with self.db.connect() as conn:
            if "folder_id" in payload:
                folder_id, folder = self.folders.resolve_id(conn, payload.get("folder_id"))
            else:
                folder_id, folder = self.folders.resolve_path(conn, str(payload.get("folder", "")))
            target = None
            if version_of:
                target = self.files_repo.get(conn, version_of)
                if not target or target["deleted_at"] is not None:
                    raise ConflictError(
                        "El archivo destino de la nueva versión no "
                        "existe o está en la papelera",
                        code="version_target_unavailable")
                # La versión conserva nombre/carpeta del destino.
                name, folder, folder_id = (target["name"],
                                           target["folder"],
                                           target["folder_id"])
            elif upload_source == "manual":
                target = self.versions.find_manual_target(
                    conn, name=name, folder_id=folder_id, folder=folder)
            existing = self.files_repo.find_live_by_sha(conn, sha256) if sha256 else None
            if existing and size != existing["size"]:
                raise ValidationError(
                    "El tamaño declarado no coincide con el contenido ya "
                    "almacenado para ese SHA-256"
                )
            if existing and Path(existing["object_path"]).exists():
                version_created = False
                if target is not None and target["sha256"] == sha256:
                    record = target  # mismo contenido: sin ruido
                elif target is not None:
                    record, created_version = \
                        self.versions.apply_new_content(
                            conn, target=target, name=name, mime=mime,
                            size=size, sha256=sha256,
                            object_path=Path(existing["object_path"]),
                            thumb_path=existing["thumb_path"],
                            preview_path=existing["preview_path"],
                            device_id=getattr(auth, "device_id", None),
                            source=upload_source,
                            taken_at=taken_at,
                            taken_source=taken_source)
                    version_created = created_version is not None
                else:
                    record = self.file_service.create_record(
                        conn, name=name, folder=folder, folder_id=folder_id, mime=mime,
                        size=size, sha256=sha256, object_path=Path(existing["object_path"]),
                        existing=existing, taken_at=taken_at,
                        taken_source=taken_source,
                        device_id=getattr(auth, "device_id", None),
                    )
                created_file_id = record["id"]
                if not version_created:
                    self.activity.record(
                        conn, event="upload", target_type="file",
                        target_id=record["id"], target_name=record["name"],
                        device_id=getattr(auth, "device_id", None),
                        created_at=now_ts())
                result = {"deduplicated": True,
                          "version_created": version_created,
                          "file": file_to_dict(record)}
            else:
                # Cuota: solo cuenta bytes físicos nuevos. Si el objeto ya
                # existe en disco (p. ej. solo queda en papelera), completar
                # deduplicará y no ocupará espacio adicional.
                object_exists = bool(
                    sha256 and self.storage.object_path_for(sha256).exists()
                )
                self._check_quota(conn, 0 if object_exists else size)
                upload_id = str(uuid.uuid4())
                temp_path = self.config.uploads_dir / f"{upload_id}.part"
                temp_path.parent.mkdir(parents=True, exist_ok=True)
                temp_path.touch()
                row = self.uploads.create(
                    conn, name=name, folder=folder, folder_id=folder_id, mime=mime,
                    size=size, sha256=sha256, temp_path=temp_path, upload_id=upload_id,
                    taken_at=taken_at, taken_source=taken_source,
                    version_of_file_id=target["id"] if target else None,
                    upload_source=upload_source,
                    created_by_device_id=getattr(auth, "device_id", None),
                )
        if result is not None:
            self._quota_cache = None
            # After commit, so the derivative worker can see the new record.
            self.storage.process_derivatives_async(created_file_id)
            return result, 201
        return {
            "upload_id": row["id"], "offset": 0, "size": size, "deduplicated": False,
            "folder_id": row["folder_id"], "folder": row["folder"],
            "taken_at": taken_at, "taken_source": taken_source or "upload",
            "source": upload_source,
            "version_of_file_id": target["id"] if target else None,
        }, 201

    def _physical_bytes_cached(self, conn) -> int:
        now = time.monotonic()
        cached = self._quota_cache
        if cached is not None and now - cached[0] < 2.0:
            self._quota_stats["hits"] += 1
            return cached[1]
        self._quota_stats["misses"] += 1
        physical = conn.execute(
            """SELECT COALESCE(SUM(size),0) AS bytes FROM (
                   SELECT sha256, MAX(size) AS size FROM (
                       SELECT sha256, size FROM files
                       UNION ALL SELECT sha256, size FROM file_versions
                   ) GROUP BY sha256)"""
        ).fetchone()["bytes"]
        self._quota_cache = (now, physical)
        return physical

    def pipeline_stats(self) -> dict:
        """Diagnóstico del pipeline de subida, sin secretos."""
        with self._hash_lock:
            incremental = len(self._hash_state)
        return {
            "incremental_hash_uploads": incremental,
            "quota_cache_hits": self._quota_stats["hits"],
            "quota_cache_misses": self._quota_stats["misses"],
            "max_chunk_bytes": self.config.max_chunk_bytes,
        }

    def _check_quota(self, conn, additional_bytes: int) -> None:
        """Rechaza (413) si los bytes físicos nuevos superan la cuota.

        Uso = objetos distintos referenciados (vivos o papelera) +
        tamaño esperado de subidas activas. Los físicos se cachean
        2 s (la cuota es protección blanda de disco; in-flight va
        siempre fresco y las mutaciones propias invalidan). Las
        subidas ya creadas no se revalidan al reanudar/completar.
        """
        if additional_bytes <= 0 or self.config.quota_bytes <= 0:
            return
        physical = self._physical_bytes_cached(conn)
        in_flight = conn.execute(
            """SELECT COALESCE(SUM(expected_size),0) AS bytes FROM uploads
               WHERE status='uploading'"""
        ).fetchone()["bytes"]
        used = physical + in_flight
        if used + additional_bytes > self.config.quota_bytes:
            raise PayloadTooLargeError(
                "Cuota del Drive superada: "
                f"{used} de {self.config.quota_bytes} bytes en uso y el "
                f"archivo necesita {additional_bytes} bytes nuevos. "
                "Borra definitivamente archivos de la papelera o haz backup "
                "y libera espacio.",
                code="quota_exceeded",
                quota_bytes=self.config.quota_bytes,
                used_bytes=used,
                required_bytes=additional_bytes,
            )

    def get_upload(self, upload_id: str) -> dict:
        with self.db.connect() as conn:
            row = self.uploads.get(conn, upload_id)
        if not row:
            raise NotFoundError("Subida no encontrada")
        return upload_to_dict(row)

    def append_chunk(self, upload_id: str, offset: int, data: bytes) -> dict:
        if len(data) > self.config.max_chunk_bytes:
            raise PayloadTooLargeError("Fragmento demasiado grande")
        stripe = self._append_stripes[hash(upload_id) % len(
            self._append_stripes)]
        with stripe:
            return self._append_chunk_locked(upload_id, offset, data)

    def _append_chunk_locked(self, upload_id, offset, data) -> dict:
        with self.db.connect() as conn:
            row = self.uploads.get(conn, upload_id)
            if not row:
                raise NotFoundError("Subida no encontrada")
            if row["status"] != "uploading":
                raise ConflictError("La subida ya no acepta fragmentos")
            if offset != row["offset"]:
                raise ConflictError("Offset incorrecto", offset=row["offset"])
            if offset + len(data) > row["expected_size"]:
                raise ValidationError("El fragmento supera el tamaño declarado")
            temp_path = Path(row["temp_path"])
            temp_path.parent.mkdir(parents=True, exist_ok=True)
            with temp_path.open("ab") as handle:
                handle.write(data)
                handle.flush()
                os.fsync(handle.fileno())
            new_offset = offset + len(data)
            conn.execute(
                "UPDATE uploads SET offset=?, updated_at=? WHERE id=?",
                (new_offset, now_ts(), upload_id),
            )
        # Hash incremental solo tras fsync+offset confirmado: si el
        # proceso muere entre medias, al reiniciar no hay estado y
        # complete rehashea de disco (nunca un hash inventado).
        with self._hash_lock:
            state = self._hash_state.get(upload_id)
            if state is not None and state[1] == offset:
                state[0].update(data)
                state[1] = new_offset
            elif offset == 0:
                if len(self._hash_state) >= 128:
                    self._hash_state.pop(
                        next(iter(self._hash_state)), None)
                digest = hashlib.sha256()
                digest.update(data)
                self._hash_state[upload_id] = [digest, new_offset]
            elif state is not None:
                # Offset no contiguo con el hash: descartar estado.
                self._hash_state.pop(upload_id, None)
        return {"upload_id": upload_id, "offset": new_offset,
                "size": row["expected_size"]}

    def _incremental_sha(self, upload_id: str,
                         expected_size: int) -> str | None:
        with self._hash_lock:
            state = self._hash_state.get(upload_id)
            if state is None or state[1] != expected_size:
                return None
            return state[0].copy().hexdigest()

    def _forget_hash(self, upload_id: str) -> None:
        with self._hash_lock:
            self._hash_state.pop(upload_id, None)

    def complete_upload(self, upload_id: str, *, auth=None) -> tuple[dict, int]:
        # Phase 1 (no lock): validate state and hash the temp file.
        # Hashing a large video must not block purge/trash mutations.
        with self.db.connect() as conn:
            row = self.uploads.get(conn, upload_id)
        if not row:
            raise NotFoundError("Subida no encontrada")
        if row["status"] == "complete" and row["file_id"]:
            with self.db.connect() as conn:
                file_row = self.files_repo.get(conn, row["file_id"])
            if not file_row:
                raise NotFoundError("Archivo no encontrado")
            return {"file": file_to_dict(file_row), "already_complete": True}, 200
        if row["status"] != "uploading":
            raise ConflictError("La subida no está activa")
        temp_path = Path(row["temp_path"])
        actual_size = temp_path.stat().st_size if temp_path.exists() else 0
        if actual_size != row["expected_size"] or row["offset"] != row["expected_size"]:
            raise ConflictError("Subida incompleta", offset=row["offset"], size=row["expected_size"])
        # Hash incremental si cubre todo el archivo; si no (reinicio
        # del servidor con subida en curso, offset no contiguo),
        # rehash completo de disco como hasta ahora.
        actual_sha = self._incremental_sha(
            upload_id, row["expected_size"]) or \
            self.storage.sha256_file(temp_path)
        if row["expected_sha256"] and actual_sha != row["expected_sha256"]:
            raise UnprocessableError("SHA-256 no coincide")
        # Motion (1.27.0): detección acotada sobre el temporal,
        # fuera del mutation_lock; el resultado viaja al registro.
        motion = detect_motion(temp_path, mime=row["mime"])
        # Phase 2 (mutation lock): re-validate the row, then move /
        # dedup the object and create the record atomically with
        # respect to purge. In particular the deduplicated branch
        # deletes the temp and relies on the existing object, so a
        # purge must not unlink that object in between. The temp
        # content cannot change while "uploading" (append is
        # offset-guarded and would break the size check; cancel /
        # orphan cleanup delete the row, caught by the re-read).
        with self.storage.mutation_lock:
            return self._complete_upload_locked(
                upload_id, temp_path, actual_size, actual_sha,
                auth=auth, motion=motion)

    def _complete_upload_locked(self, upload_id, temp_path, actual_size,
                                actual_sha, *, auth=None,
                                motion=None) -> tuple[dict, int]:
        with self.db.connect() as conn:
            row = self.uploads.get(conn, upload_id)
            if not row:
                raise NotFoundError("Subida no encontrada")
            if row["status"] == "complete" and row["file_id"]:
                file_row = self.files_repo.get(conn, row["file_id"])
                if not file_row:
                    raise NotFoundError("Archivo no encontrado")
                return {"file": file_to_dict(file_row), "already_complete": True}, 200
            if row["status"] != "uploading":
                raise ConflictError("La subida no está activa")
            current_size = temp_path.stat().st_size if temp_path.exists() else 0
            if current_size != actual_size or row["offset"] != row["expected_size"]:
                raise ConflictError("Subida incompleta", offset=row["offset"], size=row["expected_size"])
            obj = self.storage.object_path_for(actual_sha)
            obj.parent.mkdir(parents=True, exist_ok=True)
            deduplicated = obj.exists()
            if deduplicated:
                temp_path.unlink(missing_ok=True)
            else:
                temp_path.replace(obj)
            existing = self.files_repo.find_live_by_sha(conn, actual_sha)
            try:
                upload_taken_at = row["taken_at"]
                upload_taken_source = row["taken_source"]
            except (KeyError, IndexError):
                upload_taken_at = upload_taken_source = None
            if upload_taken_at is not None and not upload_taken_source:
                # Subida creada antes de schema v5: fuente mediastore.
                upload_taken_source = "mediastore"
            # Destino de versión guardado al crear la subida; si el
            # destino se borró entretanto, el contenido se conserva
            # como archivo nuevo (nunca se pierde la subida).
            target = None
            version_of = row["version_of_file_id"] if \
                "version_of_file_id" in row.keys() else None
            upload_source = row["upload_source"] if \
                "upload_source" in row.keys() else "legacy"
            if version_of:
                candidate = self.files_repo.get(conn, version_of)
                if candidate and candidate["deleted_at"] is None:
                    target = candidate
            version_created = False
            if target is not None and target["sha256"] == actual_sha:
                record = target
            elif target is not None:
                record, created_version = \
                    self.versions.apply_new_content(
                        conn, target=target, name=target["name"],
                        mime=row["mime"], size=actual_size,
                        sha256=actual_sha, object_path=obj,
                        thumb_path=existing["thumb_path"] if existing else None,
                        preview_path=existing["preview_path"] if existing else None,
                        device_id=getattr(auth, "device_id", None) or (
                            row["created_by_device_id"]
                            if "created_by_device_id" in row.keys()
                            else None),
                        source=upload_source or "version",
                        taken_at=upload_taken_at,
                        taken_source=upload_taken_source)
                version_created = created_version is not None
            else:
                record = self.file_service.create_record(
                    conn, name=row["name"], folder=row["folder"], folder_id=row["folder_id"],
                    mime=row["mime"], size=actual_size, sha256=actual_sha, object_path=obj,
                    existing=existing, taken_at=upload_taken_at,
                    taken_source=upload_taken_source,
                    device_id=getattr(auth, "device_id", None) or (
                        row["created_by_device_id"]
                        if "created_by_device_id" in row.keys() else None),
                    motion=motion,
                )
            conn.execute(
                "UPDATE uploads SET status='complete', file_id=?, updated_at=? WHERE id=?",
                (record["id"], now_ts(), upload_id),
            )
            if not version_created:
                self.activity.record(
                    conn, event="upload", target_type="file",
                    target_id=record["id"], target_name=record["name"],
                    device_id=getattr(auth, "device_id", None),
                    created_at=now_ts())
            result = {"file": file_to_dict(record),
                      "deduplicated": deduplicated,
                      "version_created": version_created}
            file_id = record["id"]
        self._forget_hash(upload_id)
        self._quota_cache = None
        self.storage.process_derivatives_async(file_id)
        return result, 201

    def cancel_upload(self, upload_id: str) -> dict:
        with self.db.connect() as conn:
            row = self.uploads.get(conn, upload_id)
            if not row:
                raise NotFoundError("Subida no encontrada")
            if row["status"] == "complete":
                raise ConflictError("No se puede cancelar una subida completada")
            temp_path = Path(row["temp_path"])
            conn.execute("DELETE FROM uploads WHERE id=?", (upload_id,))
        self._forget_hash(upload_id)
        removed = self.storage.unlink_if_exists(temp_path)
        return {"cancelled": True, "id": upload_id, "temp_removed": removed}

    def cleanup_orphans(self, max_age_seconds: int = 7 * 24 * 3600, *, now: int | None = None) -> dict:
        """Delete stale incomplete uploads only; active/recent uploads stay."""
        if max_age_seconds < 0:
            raise ValidationError("max_age_seconds no válido")
        cutoff = (now if now is not None else now_ts()) - max_age_seconds
        removed = []
        with self.db.connect() as conn:
            rows = self.uploads.stale_uploading(conn, cutoff)
            for row in rows:
                conn.execute("DELETE FROM uploads WHERE id=? AND status='uploading'", (row["id"],))
                removed.append(row)
        for row in removed:
            self._forget_hash(row["id"])
            self.storage.unlink_if_exists(row["temp_path"])
        return {"cleaned": len(removed), "upload_ids": [r["id"] for r in removed], "cutoff": cutoff}
