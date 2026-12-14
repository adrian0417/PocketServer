from __future__ import annotations

from pathlib import Path

from ..db import Database
from ..errors import ConflictError, NotFoundError, ValidationError
from ..http.serializers import file_to_dict, tag_to_dict
from ..media_info import extract_exif_location, extract_media_info
from ..motion import (detect_motion, info_from_row,
                      is_motion_search_term, motion_values)
from ..repositories import (ActivityRepository, AlbumRepository,
                            AnnotationRepository, FileRepository,
                            ShareRepository, VersionRepository)
from ..storage import Storage
from ..validation import (LIVE_HASHES_DEFAULT_LIMIT, LIVE_HASHES_MAX_LIMIT,
                          decode_cursor, decode_live_hash_cursor,
                          encode_cursor, encode_live_hash_cursor, now_ts,
                          parse_bool, parse_int, safe_logical_name,
                          timeline_next_cursor, timeline_query_filters,
                          timeline_section_cursor,
                          validate_file_ids, validate_tags,
                          MAX_TAGS_PER_TARGET)
from .folders import FolderService


class FileService:
    def __init__(self, db: Database, files: FileRepository, folders: FolderService,
                 storage: Storage, audit=None, albums: AlbumRepository | None = None,
                 shares: ShareRepository | None = None, activity=None):
        self.db = db
        self.files = files
        self.folders = folders
        self.storage = storage
        # Optional AuditRepository: bulk operations are audited (event,
        # device, IP, counts; never secrets) in the same transaction.
        self.audit = audit
        # Álbumes (1.10.0): detalle con álbumes, bulk add_to_album y
        # limpieza de relaciones al purgar. Por defecto se construye
        # sobre la misma BD para no romper composiciones antiguas.
        self.albums = albums or AlbumRepository(db)
        self.shares = shares or ShareRepository(db)
        self.activity = activity or ActivityRepository(db)
        self.annotations = AnnotationRepository(db)
        self.versions = VersionRepository(db)

    def _activity(self, conn, event, *, auth=None, target_id=None,
                  target_name=None, item_count=None, ts=None):
        self.activity.record(
            conn, event=event, target_type="file", target_id=target_id,
            target_name=target_name, item_count=item_count,
            device_id=getattr(auth, "device_id", None),
            created_at=ts if ts is not None else now_ts())

    def create_record(self, conn, *, name, folder, folder_id, mime, size, sha256, object_path,
                      existing=None, taken_at=None, taken_source=None,
                      device_id=None, motion="auto"):
        # Motion (1.27.0): "auto" copia el resultado de la copia
        # deduplicada si ya está revisada o detecta sobre el objeto
        # (lectura acotada); un MotionInfo/None explícito viene de
        # la detección al completar la subida, sin reescanear.
        thumb = existing["thumb_path"] if existing else None
        preview = existing["preview_path"] if existing else None
        status = existing["status"] if existing and thumb and preview else "stored"
        if taken_at is None and existing is not None:
            # Dedup sin taken_at declarado: mismo contenido, misma
            # captura (y misma fuente) que la copia ya almacenada.
            try:
                taken_at = existing["taken_at"]
                taken_source = existing["taken_source"]
            except (KeyError, IndexError):
                taken_at = taken_source = None
        elif taken_at is not None and taken_source is None:
            # Fecha declarada por el cliente al subir (también cliente
            # viejo, que no declara fuente): viene de MediaStore.
            taken_source = "mediastore"
        if motion == "auto":
            existing_info = info_from_row(existing)
            existing_checked = existing is not None and \
                "is_motion" in existing.keys() and \
                existing["is_motion"] is not None
            motion = existing_info if existing_checked else \
                detect_motion(object_path, mime=mime)
        row = self.files.create(
            conn, name=name, folder=folder, folder_id=folder_id, mime=mime, size=size,
            sha256=sha256, object_path=object_path, thumb_path=thumb,
            preview_path=preview, status=status, taken_at=taken_at,
            taken_source=taken_source, device_id=device_id,
            motion=motion_values(motion),
        )
        # Versión inicial (1.15.0): historial desde el nacimiento.
        if self.files.table_exists(conn, "file_versions"):
            conn.execute(
                """INSERT OR IGNORE INTO file_versions(
                       id,file_id,version_no,name,mime,size,sha256,
                       object_path,thumb_path,preview_path,device_id,
                       source,created_at)
                   VALUES(?,?,1,?,?,?,?,?,?,?,NULL,'initial',?)""",
                (f"initial-{row['id']}", row["id"], row["name"],
                 row["mime"], row["size"], row["sha256"],
                 row["object_path"], row["thumb_path"],
                 row["preview_path"], row["created_at"]))
        return row

    def list_files(self, query: dict) -> dict:
        limit = parse_int(_first(query, "limit"), 100, minimum=1, maximum=1000, field="limit")
        offset = parse_int(_first(query, "offset"), 0, minimum=0, field="offset")
        cursor = _first(query, "cursor")
        trashed = parse_bool(_first(query, "trashed"), False)
        favorite = parse_bool(_first(query, "favorite"), None)
        motion = parse_bool(_first(query, "motion"), None)
        where: list[str] = []
        params: list = []
        if trashed is False:
            where.append("deleted_at IS NULL")
        elif trashed is True:
            where.append("deleted_at IS NOT NULL")
        if favorite is not None and favorite != "all":
            where.append("favorite=?")
            params.append(1 if favorite else 0)
        if motion is not None and motion != "all":
            # motion=1 solo fotos en movimiento; motion=0 el resto
            # (incluye aún sin revisar: no consta que sean motion).
            where.append("COALESCE(is_motion,0)=?")
            params.append(1 if motion else 0)
        folder_id = _first(query, "folder_id")
        folder = _first(query, "folder")
        if folder_id is not None:
            if folder_id in ("", "root"):
                where.append("folder_id IS NULL")
            else:
                where.append("folder_id=?")
                params.append(folder_id)
        elif folder is not None:
            where.append("folder=?")
            params.append(folder.strip("/"))
        q = (_first(query, "q") or "").strip()
        if q:
            clause = "(lower(name) LIKE ? OR lower(folder) LIKE ?"
            needle = f"%{q.lower()}%"
            params.extend([needle, needle])
            if is_motion_search_term(q):
                clause += " OR COALESCE(is_motion,0)=1"
            where.append(clause + ")")
        if cursor:
            created_at, item_id = decode_cursor(cursor)
            where.append("(created_at<? OR (created_at=? AND id<?))")
            params.extend([created_at, created_at, item_id])
            offset = 0
        with self.db.connect() as conn:
            rows = self.files.list_files(conn, where=where, params=params, limit=limit + 1, offset=offset)
        has_more = len(rows) > limit
        page = rows[:limit]
        result = {"files": [file_to_dict(r) for r in page]}
        if has_more and page:
            result["next_cursor"] = encode_cursor(page[-1]["created_at"], page[-1]["id"])
        else:
            result["next_cursor"] = None
        return result

    def list_timeline(self, query: dict) -> dict:
        """Timeline global (1.10.0): solo vivos, orden
        timeline_at=COALESCE(taken_at,created_at) DESC, id DESC, con
        cursor estable sobre (timeline_at,id) y filtros
        q/favorite/type compartidos con los archivos de álbum."""
        limit, where, params = timeline_query_filters(query)
        with self.db.connect() as conn:
            rows = self.files.list_timeline(
                conn, where=where, params=params, limit=limit + 1)
        page = rows[:limit]
        return {
            "files": [file_to_dict(r) for r in page],
            "next_cursor": timeline_next_cursor(rows, page, limit),
        }

    def timeline_index(self, query: dict) -> dict:
        """Índice ligero y completo de la timeline (1.28.0).

        ``GET /api/timeline/index`` (+ alias v1, scope drive) ->
        ``{ok, total, min_at, max_at, tz_offset_minutes, sections:
        [{year, month, count, min_at, max_at, offset, cursor}]}``
        con secciones mes/año en orden descendente (month 1-12),
        ``offset`` acumulado de archivos antes de la sección y
        ``cursor`` listo para ``GET /api/timeline?cursor=...``
        empezando exactamente en su primer elemento (cursor
        sintético, ver validation.timeline_section_cursor). Sin
        archivos: total=0, min_at/max_at=null, sections=[].

        Mismos filtros que list_timeline vía timeline_query_filters
        (q/search, favorite, motion, type, folder_id/folder,
        album_id/album, trashed; por defecto solo vivos).
        ``limit``/``cursor`` se ignoran: el índice es siempre el
        rango completo, también meses antiguos no cargados aún, que
        es lo que el scrubber necesita para saltar a cualquier fecha.

        Las secciones se agrupan en UTC salvo ``tz_offset_minutes``
        (offset fijo del cliente, -720..840, recortado; no entero ->
        400): sin DST histórico, así que un cliente en Europe/Madrid
        que pase su offset actual solo puede desviar la etiqueta de
        archivos a <1 h del cambio de mes en la otra estación; el
        orden, count, offset y cursor son exactos siempre."""
        # limit/cursor no aplican a un índice completo: fuera antes
        # de parsear para que ni recorten ni validen en falso.
        filters = {k: v for k, v in query.items()
                   if k not in ("limit", "cursor")}
        _limit, where, params = timeline_query_filters(
            filters, include_cursor=False)
        tz_offset_minutes = parse_int(
            _first(query, "tz_offset_minutes"), 0,
            minimum=-720, maximum=840, field="tz_offset_minutes")
        with self.db.connect() as conn:
            rows = self.files.timeline_index(
                conn, where=where, params=params,
                tz_offset_seconds=tz_offset_minutes * 60)
        sections = []
        offset = 0
        for row in rows:
            sections.append({
                "year": row["year"],
                "month": row["month"],
                "count": row["count"],
                "min_at": row["min_at"],
                "max_at": row["max_at"],
                "offset": offset,
                "cursor": timeline_section_cursor(row["max_at"]),
            })
            offset += row["count"]
        return {
            "ok": True,
            "total": offset,
            "min_at": sections[-1]["min_at"] if sections else None,
            "max_at": sections[0]["max_at"] if sections else None,
            "tz_offset_minutes": tz_offset_minutes,
            "sections": sections,
        }

    def list_live_hashes(self, query: dict) -> dict:
        """Hashes vivos verificables para liberar espacio (1.11.0).

        ``GET /api/files/live-hashes?cursor=&limit=`` (scope drive) ->
        ``{"hashes": [{sha256, size, favorite, taken_at,
        backup_confirmed, object_verified}], "next_cursor": str|null}``

        Una entrada por sha256 con al menos una fila viva
        (deleted_at IS NULL; la papelera nunca cuenta), orden sha256
        ASC, cursor opaco sobre el último sha256 de la página y
        limit por defecto 500 acotado a [1, 1000]. Sin ids, nombres,
        carpetas ni rutas. Entre copias deduplicadas vivas:
        favorite = alguna favorita, taken_at = máximo no nulo (null
        si ninguna lo conoce).

        backup_confirmed: el hash está en un backup confirmado
        (backup_items -> backups.confirmed_at, por sha256 aunque la
        fila incluida sea otra copia o esté en papelera) o alguna
        copia viva lleva backed_up_at (marca que solo pone la
        confirmación; cubre el caso en que la fila incluida se purgó
        y su enlace backup_items desapareció). Un paquete solo
        creado/descargado sin confirmar no cuenta.

        object_verified solo es true si el sha256 es canónico
        (64 hex minúsculas), todas las copias vivas coinciden en
        size >= 0 y algún object_path referenciado por una copia
        viva existe como archivo regular con exactamente ese tamaño
        en disco (un stat por ruta distinta de la página, sin leer
        contenido ni recalcular el hash). Si falta o difiere, la
        entrada se devuelve con object_verified=false para que el
        cliente la ignore: nunca debe liberar espacio local por una
        entrada no verificada. Es una foto del instante de la
        consulta; antes de borrar en local conviene revalidar."""
        limit = parse_int(_first(query, "limit"),
                          LIVE_HASHES_DEFAULT_LIMIT, minimum=1,
                          maximum=LIVE_HASHES_MAX_LIMIT, field="limit")
        cursor = _first(query, "cursor")
        after = decode_live_hash_cursor(cursor) if cursor else None
        with self.db.connect() as conn:
            rows = self.files.list_live_hashes(
                conn, after_sha256=after, limit=limit + 1)
            page = rows[:limit]
            path_rows = self.files.live_object_paths(
                conn, [r["sha256"] for r in page])
        paths_by_sha: dict[str, list[str]] = {}
        for path_row in path_rows:
            paths_by_sha.setdefault(path_row["sha256"], []).append(
                path_row["object_path"])
        # Caché por ruta: copias que comparten objeto stat-ean una vez.
        size_by_path: dict[str, int | None] = {}

        def object_verified(row) -> bool:
            sha256, size = row["sha256"], row["size"]
            if not isinstance(sha256, str) or len(sha256) != 64 or any(
                    c not in "0123456789abcdef" for c in sha256):
                return False
            if size is None or size < 0 or row["max_size"] != size:
                return False
            for path in paths_by_sha.get(sha256, []):
                if path not in size_by_path:
                    size_by_path[path] = \
                        self.storage.object_size_if_regular(path)
                if size_by_path[path] == size:
                    return True
            return False

        return {
            "hashes": [
                {
                    "sha256": row["sha256"],
                    "size": row["size"],
                    "favorite": bool(row["favorite"]),
                    "taken_at": row["taken_at"],
                    "backup_confirmed": bool(
                        row["backed_up_marked"]
                        or row["backup_item_confirmed"]),
                    "object_verified": object_verified(row),
                }
                for row in page
            ],
            "next_cursor": (
                encode_live_hash_cursor(page[-1]["sha256"])
                if len(rows) > limit and page else None
            ),
        }

    def get_file(self, file_id: str, *, include_trashed=True):
        with self.db.connect() as conn:
            row = self.files.get(conn, file_id)
        if not row or (not include_trashed and row["deleted_at"] is not None):
            raise NotFoundError("Archivo no encontrado")
        return row

    def get_file_dict(self, file_id: str, *,
                      include_location: bool = False) -> dict:
        row = self.get_file(file_id)
        # Metadatos perezosos (1.14.0): si faltan, se extraen de forma
        # acotada y se persisten; la ubicación EXIF solo si el cliente
        # la pide explícitamente y nunca se guarda.
        keys = row.keys()
        if any((row[k] if k in keys else None) is None
               for k in ("width", "duration_ms", "codec")):
            info = extract_media_info(
                row["object_path"], name=row["name"], mime=row["mime"])
            updates = {k: v for k, v in info.items() if v is not None}
            if updates:
                assignments = ", ".join(f"{k}=?" for k in updates)
                with self.db.connect() as conn:
                    if "width" in {r[1] for r in conn.execute(
                            "PRAGMA table_info(files)")}:
                        conn.execute(
                            f"UPDATE files SET {assignments} WHERE id=?",
                            [*updates.values(), file_id])
                row = self.get_file(file_id)
        if "is_motion" in keys and row["is_motion"] is None:
            # Revisión perezosa (1.27.0) si el backfill de arranque
            # aún no llegó a este objeto: detección acotada y
            # persistida para todas las copias del mismo SHA.
            info = detect_motion(row["object_path"], mime=row["mime"])
            with self.db.connect() as conn:
                conn.execute(
                    """UPDATE files SET is_motion=?, motion_offset=?,
                              motion_length=?, motion_duration_ms=?
                        WHERE sha256=? AND is_motion IS NULL""",
                    (*motion_values(info), row["sha256"]))
            row = self.get_file(file_id)
        payload = file_to_dict(row)
        with self.db.connect() as conn:
            payload["albums"] = [
                {"id": a["id"], "name": a["name"]}
                for a in self.albums.albums_for_file(conn, file_id)
            ]
            payload["tags"] = [tag_to_dict(t) for t in
                               self.annotations.tags_for(
                                   conn, "file", file_id)]
            payload["comment_count"] = self.annotations.comment_count(
                conn, "file", file_id)
            payload["version_count"] = self.versions.count_for_file(
                conn, file_id)
        if include_location:
            payload["location"] = extract_exif_location(
                row["object_path"])
        return {"file": payload}

    def update_file(self, file_id: str, payload: dict, *, auth=None,
                    ip: str = "") -> dict:
        allowed = {"name", "folder", "folder_id", "favorite"}
        unknown = set(payload) - allowed
        if unknown:
            raise ValidationError(f"Campos no editables: {', '.join(sorted(unknown))}")
        if not payload:
            raise ValidationError("Nada que actualizar")
        with self.db.connect() as conn:
            row = self.files.get(conn, file_id)
            if not row:
                raise NotFoundError("Archivo no encontrado")
            updates = {}
            if "name" in payload:
                updates["name"] = safe_logical_name(payload["name"])
            if "favorite" in payload:
                updates["favorite"] = 1 if parse_bool(payload["favorite"]) else 0
            if "folder_id" in payload:
                folder_id, folder = self.folders.resolve_id(conn, payload.get("folder_id"))
                updates["folder_id"] = folder_id
                updates["folder"] = folder
            elif "folder" in payload:
                folder_id, folder = self.folders.resolve_path(conn, str(payload.get("folder") or ""))
                updates["folder_id"] = folder_id
                updates["folder"] = folder
            updates["updated_at"] = now_ts()
            assignments = ", ".join(f"{key}=?" for key in updates)
            conn.execute(f"UPDATE files SET {assignments} WHERE id=?", [*updates.values(), file_id])
            updated = self.files.get(conn, file_id)
            if "name" in updates and updates["name"] != row["name"]:
                self._activity(conn, "rename", auth=auth,
                               target_id=file_id,
                               target_name=updates["name"],
                               ts=updates["updated_at"])
            if "favorite" in updates and bool(updates["favorite"]) != bool(row["favorite"]):
                self._activity(
                    conn,
                    "favorite" if updates["favorite"] else "unfavorite",
                    auth=auth, target_id=file_id,
                    target_name=updated["name"],
                    ts=updates["updated_at"])
            if ("folder_id" in updates
                    and updates["folder_id"] != row["folder_id"]):
                self._activity(conn, "move", auth=auth,
                               target_id=file_id,
                               target_name=updated["name"],
                               ts=updates["updated_at"])
        return {"file": file_to_dict(updated)}

    def _revoke_file_shares(self, conn, file_ids, ts: int, *,
                            auth=None, ip: str = "") -> int:
        """Enviar a la papelera invalida los enlaces del archivo en la
        misma transacción; restaurar no los resucita."""
        revoked = self.shares.revoke_for_targets(conn, "file", file_ids, ts)
        if revoked and self.audit is not None:
            self.audit.record(
                conn, event="share_revoke",
                device_id=getattr(auth, "device_id", None), ip=ip or None,
                detail=f"target_type=file shares={revoked} "
                       "reason=target_trashed",
                created_at=ts)
        return revoked

    def trash_file(self, file_id: str, *, auth=None, ip: str = "") -> dict:
        ts = now_ts()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            cursor = conn.execute(
                "UPDATE files SET deleted_at=?, updated_at=? WHERE id=? AND deleted_at IS NULL",
                (ts, ts, file_id),
            )
            if cursor.rowcount == 0:
                raise NotFoundError("Archivo no encontrado")
            row = self.files.get(conn, file_id)
            self._activity(conn, "trash", auth=auth, target_id=file_id,
                           target_name=row["name"] if row else None,
                           ts=ts)
            self._revoke_file_shares(conn, [file_id], ts, auth=auth,
                                     ip=ip)
        return {"deleted": True, "trashed": True, "id": file_id}

    def restore_file(self, file_id: str, *, auth=None,
                     ip: str = "") -> dict:
        with self.db.connect() as conn:
            row = self.files.get(conn, file_id)
            if not row:
                raise NotFoundError("Archivo no encontrado")
            if row["deleted_at"] is None:
                raise ConflictError("El archivo no está en la papelera")
            ts = now_ts()
            conn.execute(
                "UPDATE files SET deleted_at=NULL, updated_at=? WHERE id=?", (ts, file_id)
            )
            updated = self.files.get(conn, file_id)
            self._activity(conn, "restore", auth=auth,
                           target_id=file_id,
                           target_name=updated["name"], ts=ts)
        return {"restored": True, "file": file_to_dict(updated)}

    def purge_file(self, file_id: str, *, auth=None,
                   ip: str = "") -> dict:
        """Permanently delete a trashed record.

        Physical object/derivatives are removed only when no other file record
        (live or trashed) references the same SHA/object/path in ANY
        column (object/thumb/preview). Backup package files themselves
        are never touched; only backup_items links go away. Runs under
        the shared mutation lock so a concurrent dedup/complete cannot
        re-reference the object between commit and unlink.
        """
        with self.storage.mutation_lock:
            with self.db.connect() as conn:
                conn.execute("BEGIN IMMEDIATE")
                row = self.files.get(conn, file_id)
                if not row:
                    raise NotFoundError("Archivo no encontrado")
                if row["deleted_at"] is None:
                    raise ConflictError("Solo se puede purgar un archivo de la papelera")
                object_refs = self.files.count_references(
                    conn, sha256=row["sha256"], object_path=row["object_path"],
                    exclude_id=file_id,
                )
                # A path referenced as another row's derivative is in
                # use even if no row references it as object (and vice
                # versa for the derivatives below).
                object_path_refs = self.files.count_any_path_references(
                    conn, row["object_path"], exclude_id=file_id)
                thumb_refs = self.files.count_any_path_references(
                    conn, row["thumb_path"], exclude_id=file_id)
                preview_refs = self.files.count_any_path_references(
                    conn, row["preview_path"], exclude_id=file_id)
                # Versiones de otros archivos conservan su objeto.
                object_refs += self.versions.references_excluding(
                    conn, sha256=row["sha256"],
                    object_path=row["object_path"],
                    exclude_file_id=file_id)
                object_path_refs += self.versions.path_references_excluding(
                    conn, row["object_path"], file_id)
                thumb_refs += self.versions.path_references_excluding(
                    conn, row["thumb_path"], file_id)
                preview_refs += self.versions.path_references_excluding(
                    conn, row["preview_path"], file_id)
                own_versions = self.versions.list_for_file(conn, file_id) \
                    if self.versions.table_exists(conn, "file_versions") \
                    else []
                own_version_paths = []
                for version in own_versions:
                    for path in (version["object_path"],
                                 version["thumb_path"],
                                 version["preview_path"]):
                        if path and path not in own_version_paths:
                            refs = self.files.count_any_path_references(
                                conn, path, exclude_id=file_id)
                            refs += self.versions.path_references_excluding(
                                conn, path, file_id)
                            # La propia versión actual ya se trata abajo.
                            if refs == 0 and path not in (
                                    row["object_path"], row["thumb_path"],
                                    row["preview_path"]):
                                own_version_paths.append(path)
                self.shares.revoke_for_targets(conn, "file", [file_id], now_ts())
                conn.execute("DELETE FROM backup_items WHERE file_id=?", (file_id,))
                # Relaciones de álbum explícitas (snapshot restaurado
                # puede no traer FKs/CASCADE).
                self.albums.delete_relations_for_files(conn, [file_id])
                self.annotations.delete_for_targets(conn, "file", [file_id])
                self.versions.delete_for_files(conn, [file_id])
                conn.execute("UPDATE uploads SET file_id=NULL WHERE file_id=?", (file_id,))
                self._activity(conn, "purge", auth=auth,
                               target_id=file_id,
                               target_name=row["name"])
                conn.execute("DELETE FROM files WHERE id=?", (file_id,))
                conn.commit()
            object_deleted = False
            derivatives_deleted = []
            if object_refs == 0 and object_path_refs == 0:
                object_deleted = self.storage.unlink_if_exists(row["object_path"])
            if thumb_refs == 0 and row["thumb_path"] != row["object_path"] \
                    and self.storage.unlink_if_exists(row["thumb_path"]):
                derivatives_deleted.append("thumbnail")
            if preview_refs == 0 and row["preview_path"] not in (
                    row["object_path"], row["thumb_path"]) \
                    and self.storage.unlink_if_exists(row["preview_path"]):
                derivatives_deleted.append("preview")
            version_paths_deleted = 0
            for path in own_version_paths:
                if self.storage.unlink_if_exists(path):
                    version_paths_deleted += 1
        return {
            "purged": True,
            "id": file_id,
            "object_deleted": object_deleted,
            "derivatives_deleted": derivatives_deleted,
            "remaining_object_references": object_refs,
            "version_paths_deleted": version_paths_deleted,
        }

    # -- Bulk actions por ids (server 1.10.0) ---------------------------
    BULK_ACTIONS = ("favorite", "unfavorite", "move", "trash",
                    "add_to_album", "add_tags", "remove_tags")

    def bulk_actions(self, payload: dict, *, auth=None, ip: str = "") -> dict:
        """Acción en bloque sobre ids concretos, transaccional e
        idempotente. Solo archivos vivos: papelera/inexistentes cuentan
        como ``skipped`` y ``affected`` es el nº de vivos procesados
        (aunque ya estuvieran en el estado destino), así
        affected+skipped=total (ids únicos tras deduplicar). ``trash``
        exige ``confirm=true``; nunca purga. ``move`` con
        folder_id null/ausente/"" /"root" mueve a la raíz; carpeta
        inexistente 404. ``add_to_album`` con álbum inexistente 404.
        Auditoría con conteos en la misma transacción."""
        action = payload.get("action")
        if action not in self.BULK_ACTIONS:
            raise ValidationError(
                f"action no válida: {action!r} "
                f"({'|'.join(self.BULK_ACTIONS)})",
                code="invalid_action",
            )
        file_ids = validate_file_ids(payload.get("file_ids"))
        if action == "trash" and payload.get("confirm") is not True:
            raise ValidationError(
                "Mover a la papelera en bloque exige confirm=true",
                code="confirm_required",
            )
        if action == "add_to_album" and not payload.get("album_id"):
            raise ValidationError("add_to_album exige album_id")
        tag_names = []
        if action in ("add_tags", "remove_tags"):
            tag_names = validate_tags(payload.get("tags"))
            if not tag_names:
                raise ValidationError("Sin etiquetas", code="invalid_tag")
        ts = now_ts()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            # Resolver destino antes de tocar nada: un 404 no deja
            # la operación a medias.
            folder_id = folder = album_id = None
            if action == "move":
                folder_id, folder = self.folders.resolve_id(
                    conn, payload.get("folder_id"))
            elif action == "add_to_album":
                album_id = str(payload["album_id"])
                if not self.albums.get(conn, album_id):
                    raise NotFoundError(
                        "Álbum no encontrado", code="album_not_found")
            live_set = self.files.live_ids(conn, file_ids)
            live = [fid for fid in file_ids if fid in live_set]
            if action == "favorite":
                self.files.bulk_set_favorite(conn, live, True, ts)
            elif action == "unfavorite":
                self.files.bulk_set_favorite(conn, live, False, ts)
            elif action == "move":
                self.files.bulk_move(conn, live, folder_id, folder, ts)
            elif action == "trash":
                self.files.bulk_trash_ids(conn, live, ts)
                self._revoke_file_shares(conn, live, ts, auth=auth, ip=ip)
            elif action in ("add_tags", "remove_tags"):
                # Exacto y transaccional: si algún archivo superaría
                # el máximo, no se etiqueta ninguno.
                if action == "add_tags":
                    for fid in live:
                        current = {t["name"].lower() for t in
                                   self.annotations.tags_for(
                                       conn, "file", fid)}
                        if len(current | {t.lower() for t in tag_names}) \
                                > MAX_TAGS_PER_TARGET:
                            raise ValidationError(
                                "Algún archivo superaría el máximo de "
                                f"{MAX_TAGS_PER_TARGET} etiquetas",
                                code="too_many_tags")
                    for fid in live:
                        self.annotations.add_tags(
                            conn, "file", fid, tag_names, ts)
                else:
                    for fid in live:
                        self.annotations.remove_tags(
                            conn, "file", fid, tag_names)
            elif action == "add_to_album":
                present = self.albums.relation_file_ids(conn, album_id, live)
                to_add = [fid for fid in live if fid not in present]
                if to_add:
                    self.albums.add_relations(conn, album_id, to_add, ts)
                    self.albums.touch(conn, album_id, ts)
            affected = len(live)
            skipped = len(file_ids) - affected
            if self.audit is not None and affected:
                detail = (f"action={action} affected={affected} "
                          f"skipped={skipped}")
                if album_id:
                    detail += f" album_id={album_id}"
                if action == "move":
                    detail += f" folder_id={folder_id or 'root'}"
                self.audit.record(
                    conn, event="file_bulk_action",
                    device_id=getattr(auth, "device_id", None),
                    ip=ip or None, detail=detail, created_at=ts)
            if affected:
                event = {"favorite": "favorite",
                         "unfavorite": "unfavorite", "move": "move",
                         "trash": "trash",
                         "add_to_album": "album_add",
                         "add_tags": "tag_add",
                         "remove_tags": "tag_remove"}[action]
                self.activity.record(
                    conn, event=event,
                    target_type="album" if action == "add_to_album"
                    else "file",
                    target_id=album_id, item_count=affected,
                    device_id=getattr(auth, "device_id", None),
                    created_at=ts)
        return {
            "action": action,
            "affected": affected,
            "skipped": skipped,
            "total": len(file_ids),
        }

    # -- Bulk trash/restore/purge (server 1.8.0) ------------------------
    # Scope: same "drive" scope as the individual trash/restore/purge
    # (device token or master passphrase). The architecture already
    # lets a drive credential purge file by file, so requiring admin
    # only for the bulk spelling would add no real protection and
    # would break the paired-phone flow; the UI confirmation is the
    # guard against accidents, the audit log records who did it.
    # Retention: there is NO automatic purge and no setting for it;
    # the trash is emptied only by the explicit purge endpoint.
    @staticmethod
    def _validate_bulk_payload(payload) -> None:
        """Bulk endpoints take no filters: empty body or {"confirm": true}.

        Rejecting anything else prevents a client that believes it is
        scoping the operation (folder, ids, older_than...) from
        silently trashing/restoring/purging EVERYTHING."""
        if not payload:
            return
        if set(payload) == {"confirm"} and payload["confirm"] is True:
            return
        raise ValidationError(
            "La operación en bloque no acepta filtros: cuerpo vacío o "
            '{"confirm": true}',
            code="bulk_filters_not_supported",
        )

    def _audit_bulk(self, conn, event: str, *, affected: int,
                    logical_bytes: int, auth, ip: str, ts: int) -> None:
        if affected:
            self.activity.record(
                conn,
                event={"bulk_trash_all": "bulk_trash",
                       "bulk_restore_all": "bulk_restore",
                       "bulk_purge_trash": "bulk_purge"}.get(
                           event, "trash"),
                target_type="file", item_count=affected,
                device_id=getattr(auth, "device_id", None),
                created_at=ts)
        if self.audit is None or affected == 0:
            return
        self.audit.record(
            conn, event=event,
            device_id=getattr(auth, "device_id", None), ip=ip or None,
            detail=f"files={affected} logical_bytes={logical_bytes}",
            created_at=ts,
        )

    def trash_summary(self) -> dict:
        """Trash count/bytes/age for the UI. ``trash_only_physical_bytes``
        is the object space emptying would free (distinct SHA present
        only in the trash; derivatives not included)."""
        ts = now_ts()
        with self.db.connect() as conn:
            conn.execute("BEGIN")
            agg = self.files.aggregate_by_trash_state(conn, trashed=True)
            physical = self.files.trash_only_physical_bytes(conn)
        oldest = agg["oldest_deleted_at"]
        return {
            "trashed_files": agg["files"],
            "logical_bytes": agg["logical_bytes"],
            "trash_only_physical_bytes": physical,
            "oldest_deleted_at": oldest,
            "newest_deleted_at": agg["newest_deleted_at"],
            "oldest_age_seconds": max(0, ts - oldest) if oldest else None,
            "generated_at": ts,
            "retention": {"auto_purge": False, "mode": "manual"},
        }

    def trash_all(self, payload=None, *, auth=None, ip: str = "") -> dict:
        """Move EVERY live file to the trash (deleted_at=now).

        Transactional (BEGIN IMMEDIATE under the mutation lock, so no
        upload can complete mid-operation and escape the sweep) and
        idempotent: a second call affects 0 files and returns 200.
        Files already trashed keep their original deleted_at. Folders,
        backups and devices are untouched; nothing physical is deleted.
        """
        self._validate_bulk_payload(payload)
        ts = now_ts()
        with self.storage.mutation_lock, self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            live = self.files.aggregate_by_trash_state(conn, trashed=False)
            before = self.files.aggregate_by_trash_state(conn, trashed=True)
            affected = self.files.trash_all_live(conn, ts)
            if affected:
                revoked = self.shares.revoke_all_file_shares(conn, ts)
                if revoked and self.audit is not None:
                    self.audit.record(
                        conn, event="share_revoke",
                        device_id=getattr(auth, "device_id", None),
                        ip=ip or None,
                        detail=f"target_type=file shares={revoked} "
                               "reason=target_trashed",
                        created_at=ts)
            after = self.files.aggregate_by_trash_state(conn, trashed=True)
            self._audit_bulk(conn, "bulk_trash_all", affected=affected,
                             logical_bytes=live["logical_bytes"],
                             auth=auth, ip=ip, ts=ts)
        return {
            "action": "trash_all",
            "affected_files": affected,
            "logical_bytes": live["logical_bytes"],
            "trashed_at": ts,
            "live_files": 0,
            "live_logical_bytes": 0,
            "trashed_files": after["files"],
            "trashed_logical_bytes": after["logical_bytes"],
            "already_trashed_files": before["files"],
        }

    def restore_all(self, payload=None, *, auth=None, ip: str = "") -> dict:
        """Restore EVERY trashed file (deleted_at=NULL). Transactional
        and idempotent like trash_all; folders/backups/devices and
        physical objects are untouched."""
        self._validate_bulk_payload(payload)
        ts = now_ts()
        with self.storage.mutation_lock, self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            trashed = self.files.aggregate_by_trash_state(conn, trashed=True)
            before_live = self.files.aggregate_by_trash_state(conn, trashed=False)
            affected = self.files.restore_all_trashed(conn, ts)
            after_live = self.files.aggregate_by_trash_state(conn, trashed=False)
            self._audit_bulk(conn, "bulk_restore_all", affected=affected,
                             logical_bytes=trashed["logical_bytes"],
                             auth=auth, ip=ip, ts=ts)
        return {
            "action": "restore_all",
            "affected_files": affected,
            "logical_bytes": trashed["logical_bytes"],
            "restored_at": ts,
            "live_files": after_live["files"],
            "live_logical_bytes": after_live["logical_bytes"],
            "trashed_files": 0,
            "trashed_logical_bytes": 0,
            "already_live_files": before_live["files"],
        }

    def purge_trash(self, payload=None, *, auth=None, ip: str = "") -> dict:
        """Empty the trash: permanently delete every trashed record.

        Separate, explicit step from trash_all (no auto-purge ever).
        Transactional for the catalog (BEGIN IMMEDIATE + audit in the
        same transaction) and idempotent (empty trash -> 200, zeros).
        Physical objects/derivatives are unlinked only when no LIVE
        row references the same SHA or the same path in any column
        (object/thumb/preview), so dedup copies still live keep their
        object and shared derivatives survive; each distinct path is
        unlinked and counted once. Unlinking happens after the commit
        but still under the mutation lock, so no concurrent
        dedup/complete/derivative PUT can re-reference a path in
        between. A failed unlink leaves an orphan file on disk and is
        reported in physical_delete_failures (the record is already
        gone; retrying is a no-op). Backup packages, folders and
        devices are never touched.
        """
        self._validate_bulk_payload(payload)
        ts = now_ts()
        with self.storage.mutation_lock:
            with self.db.connect() as conn:
                conn.execute("BEGIN IMMEDIATE")
                trashed_rows = self.files.list_trashed(conn)
                live_refs = self.files.list_live_references(conn)
                live_version_refs = self.versions.live_references(conn)
                trashed_version_refs = self.versions.trashed_references(conn)
                live = self.files.aggregate_by_trash_state(conn, trashed=False)
                logical_bytes = sum(r["size"] for r in trashed_rows)

                live_shas = {r["sha256"] for r in live_refs}
                live_shas |= {r["sha256"] for r in live_version_refs}
                live_paths = {
                    path for r in list(live_refs) + list(live_version_refs)
                    for path in (r["object_path"], r["thumb_path"],
                                 r["preview_path"]) if path
                }
                # Object candidates: SHA not live AND path not used by
                # any live row in any column (individual-purge rule).
                object_paths = {r["object_path"] for r in trashed_rows}
                object_paths |= {r["object_path"]
                                 for r in trashed_version_refs}
                object_candidates = {
                    r["object_path"]
                    for r in list(trashed_rows) + list(trashed_version_refs)
                    if r["sha256"] not in live_shas
                    and r["object_path"] not in live_paths
                }
                retained_object_paths = object_paths - object_candidates
                derivative_paths = {
                    path for r in list(trashed_rows) +
                    list(trashed_version_refs)
                    for path in (r["thumb_path"], r["preview_path"]) if path
                }
                derivative_candidates = (
                    derivative_paths - live_paths - retained_object_paths
                    - object_candidates
                )
                retained_derivative_paths = (
                    derivative_paths - derivative_candidates
                    - object_candidates
                )
                # Deletion plan: distinct path -> kind (object wins if
                # a path is both, so bytes are never double-counted).
                plan = {path: "derivative" for path in derivative_candidates}
                plan.update({path: "object" for path in object_candidates})
                sizes = {}
                for path in plan:
                    try:
                        sizes[path] = Path(path).stat().st_size
                    except OSError:
                        sizes[path] = None
                affected = self.files.delete_all_trashed(conn)
                self._audit_bulk(conn, "bulk_purge_trash", affected=affected,
                                 logical_bytes=logical_bytes,
                                 auth=auth, ip=ip, ts=ts)
                conn.commit()
            objects_deleted = derivatives_deleted = 0
            physical_freed = derivative_freed = 0
            failures = missing = 0
            for path, kind in plan.items():
                try:
                    removed = self.storage.unlink_if_exists(path)
                except OSError:
                    failures += 1
                    continue
                if not removed:
                    missing += 1
                    continue
                if kind == "object":
                    objects_deleted += 1
                    physical_freed += sizes.get(path) or 0
                else:
                    derivatives_deleted += 1
                    derivative_freed += sizes.get(path) or 0
        return {
            "action": "purge_trash",
            "affected_files": affected,
            "logical_bytes": logical_bytes,
            "purged_at": ts,
            "live_files": live["files"],
            "live_logical_bytes": live["logical_bytes"],
            "trashed_files": 0,
            "trashed_logical_bytes": 0,
            "objects_deleted": objects_deleted,
            "derivatives_deleted": derivatives_deleted,
            "objects_retained": len(retained_object_paths),
            "derivatives_retained": len(retained_derivative_paths),
            "physical_bytes_freed": physical_freed,
            "derivative_bytes_freed": derivative_freed,
            "total_bytes_freed": physical_freed + derivative_freed,
            "physical_delete_failures": failures,
            "physical_files_missing": missing,
        }

    def file_binary(self, file_id: str, action: str) -> tuple[Path, str, str | None]:
        row = self.get_file(file_id, include_trashed=False)
        if action == "download":
            return Path(row["object_path"]), row["mime"], row["name"]
        if action in ("thumbnail", "preview"):
            derivative = row["thumb_path"] if action == "thumbnail" \
                else row["preview_path"]
            if derivative:
                # Derivado del servidor (WebP) o del cliente (JPEG/WebP/PNG,
                # también para vídeo/PDF): el Content-Type va por extensión.
                path = Path(derivative)
                return path, self.storage.derivative_content_type(path), None
            if row["mime"].startswith("image/"):
                # Sin derivado, una imagen se sirve a sí misma como hoy.
                return Path(row["object_path"]), row["mime"], None
            # Servir el original (PDF/ZIP/vídeo) como «miniatura» engañaría
            # a los clientes; sin derivado del cliente no hay miniatura.
            raise NotFoundError("Este tipo de archivo no tiene miniatura ni preview",
                                code="derivative_not_found")
        raise NotFoundError("Acción no encontrada")

    def motion_binary(self, file_id: str, *, download: bool = False):
        """Slice MP4 embebido de una foto en movimiento (1.27.0).

        Devuelve (ruta, offset, longitud, nombre, disposición). El
        handler aplica Range sobre el slice, no sobre el original.
        Papelera/no-motion/objeto incoherente -> 404 motion_not_found
        (sin filtrar rutas ni offsets de otros archivos).
        """
        row = self.get_file(file_id, include_trashed=False)
        info = info_from_row(row)
        if info is None and "is_motion" in row.keys() \
                and row["is_motion"] is None:
            # Aún sin revisar por el backfill: detectar ahora
            # (acotado) y persistir, como en el detalle.
            info = detect_motion(row["object_path"], mime=row["mime"])
            with self.db.connect() as conn:
                conn.execute(
                    """UPDATE files SET is_motion=?, motion_offset=?,
                              motion_length=?, motion_duration_ms=?
                        WHERE sha256=? AND is_motion IS NULL""",
                    (*motion_values(info), row["sha256"]))
        path = Path(row["object_path"])
        if info is None or not path.is_file() or \
                path.stat().st_size < info.offset + info.length:
            raise NotFoundError(
                "Este archivo no es una foto en movimiento",
                code="motion_not_found")
        stem = Path(row["name"]).stem or "motion"
        filename = f"{stem}-motion.mp4"
        return (path, info.offset, info.length, filename,
                "attachment" if download else "inline")


def _first(query: dict, key: str):
    values = query.get(key)
    return values[0] if values else None
