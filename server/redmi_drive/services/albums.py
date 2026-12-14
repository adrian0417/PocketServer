from __future__ import annotations

import sqlite3

from ..db import Database
from ..errors import ConflictError, NotFoundError, ValidationError
from ..http.serializers import album_to_dict, file_to_dict, tag_to_dict
from ..repositories import (ActivityRepository, AlbumRepository,
                            AnnotationRepository, FileRepository,
                            ShareRepository)
from ..validation import (ALBUM_TEMPLATE_DEFAULTS,
                          MAX_ALBUM_MANUAL_ORDER, decode_album_cursor,
                          encode_album_cursor, now_ts,
                          sanitize_album_theme, timeline_query_filters,
                          validate_album_accent,
                          validate_album_chosen_cover,
                          validate_album_cover_mode,
                          validate_album_description,
                          validate_album_name, validate_album_sort_order,
                          validate_album_template, validate_file_ids)


class AlbumService:
    """Álbumes: colecciones lógicas de archivos vivos.

    Scope ``drive`` (token de dispositivo o frase maestra), igual que
    el resto de la API de archivos. Borrar un álbum borra solo el
    álbum y sus relaciones, nunca archivos. Las mutaciones se
    auditan (evento/dispositivo/IP/conteos, sin secretos) en la misma
    transacción. ``total`` en añadir/quitar es el nº de ids únicos
    tras deduplicar la entrada, para que los conteos sumen total.
    """

    def __init__(self, db: Database, albums: AlbumRepository,
                 files: FileRepository, audit=None,
                 shares: ShareRepository | None = None, activity=None):
        self.db = db
        self.albums = albums
        self.files = files
        self.audit = audit
        self.shares = shares or ShareRepository(db)
        self.activity = activity or ActivityRepository(db)
        self.annotations = AnnotationRepository(db)

    def _audit(self, conn, event: str, detail: str, *, auth, ip: str,
               ts: int) -> None:
        # Actividad visible (1.14.0) derivada del mismo punto auditado.
        activity_event = {
            "album_create": "album_create",
            "album_update": "album_update",
            "album_rename": "album_update",
            "album_delete": "album_delete",
            "album_files_add": "album_add",
            "album_files_remove": "album_remove",
            "share_revoke": "share_revoke",
        }.get(event)
        if activity_event:
            album_id = None
            count = None
            name = None
            for part in detail.split():
                if part.startswith("album_id="):
                    album_id = part.split("=", 1)[1]
                elif part.startswith(("added=", "removed=", "affected=")):
                    try:
                        count = int(part.split("=", 1)[1])
                    except ValueError:
                        pass
            if album_id:
                row = conn.execute(
                    "SELECT name FROM albums WHERE id=?",
                    (album_id,)).fetchone()
                name = row["name"] if row else None
            self.activity.record(
                conn, event=activity_event, target_type="album",
                target_id=album_id, target_name=name, item_count=count,
                device_id=getattr(auth, "device_id", None),
                created_at=ts)
        if self.audit is None:
            return
        self.audit.record(
            conn, event=event,
            device_id=getattr(auth, "device_id", None), ip=ip or None,
            detail=detail, created_at=ts,
        )

    def _require(self, conn, album_id: str):
        row = self.albums.get_with_aggregates(conn, album_id)
        if not row:
            raise NotFoundError("Álbum no encontrado", code="album_not_found")
        return row

    def list_albums(self) -> dict:
        with self.db.connect() as conn:
            rows = self.albums.list_with_aggregates(conn)
        return {"albums": [album_to_dict(r) for r in rows]}

    @staticmethod
    def _theme_from_payload(payload: dict, *, base: dict | None,
                            creating: bool) -> dict:
        """Tema validado desde el payload (parcial si ``base``).

        Al crear, la plantilla sugiere acento/orden si no vienen
        explícitos; al editar, cambiar solo la plantilla no reescribe
        acento ni orden ya elegidos. Portada: ``chosen_cover_file_id``
        no nulo implica ``chosen`` si no viene ``cover_mode``; null
        explícito vuelve a automática y olvida la elección;
        ``cover_mode=auto`` conserva la elección guardada."""
        if not isinstance(payload, dict):
            raise ValidationError("El cuerpo debe ser un objeto JSON")
        theme = dict(base) if base else {
            "template": "minimal", "description": "",
            "accent": None, "cover_mode": "auto",
            "chosen_cover_file_id": None, "sort_order": None,
        }
        if "template" in payload:
            theme["template"] = validate_album_template(payload["template"])
        if "description" in payload:
            theme["description"] = validate_album_description(
                payload["description"])
        if "accent" in payload:
            theme["accent"] = validate_album_accent(payload["accent"])
        if "sort_order" in payload:
            theme["sort_order"] = validate_album_sort_order(
                payload["sort_order"])
        if "chosen_cover_file_id" in payload:
            theme["chosen_cover_file_id"] = validate_album_chosen_cover(
                payload["chosen_cover_file_id"])
            if theme["chosen_cover_file_id"] is None:
                theme["cover_mode"] = "auto"
            elif "cover_mode" not in payload:
                theme["cover_mode"] = "chosen"
        if "cover_mode" in payload:
            theme["cover_mode"] = validate_album_cover_mode(
                payload["cover_mode"])
        if creating:
            defaults = ALBUM_TEMPLATE_DEFAULTS[theme["template"]]
            if theme["accent"] is None:
                theme["accent"] = defaults["accent"]
            if theme["sort_order"] is None:
                theme["sort_order"] = defaults["sort_order"]
        if theme["cover_mode"] == "chosen" \
                and not theme["chosen_cover_file_id"]:
            raise ValidationError(
                "cover_mode=chosen exige chosen_cover_file_id de un "
                "archivo del álbum", code="invalid_cover")
        return theme

    def create_album(self, payload: dict, *, auth=None, ip: str = "") -> dict:
        if not isinstance(payload, dict):
            raise ValidationError("El cuerpo debe ser un objeto JSON")
        name = validate_album_name(payload.get("name"))
        theme = self._theme_from_payload(payload, base=None, creating=True)
        if "manual_order" in payload:
            raise ValidationError(
                "manual_order solo se puede fijar editando un álbum "
                "con archivos", code="invalid_manual_order")
        ts = now_ts()
        with self.db.connect() as conn:
            # BEGIN IMMEDIATE serializa el check de duplicado con
            # creaciones/renombrados concurrentes (el índice único
            # lower(name) es la red de seguridad).
            conn.execute("BEGIN IMMEDIATE")
            if self.albums.get_by_name_ci(conn, name):
                raise ConflictError(
                    "Ya existe un álbum con ese nombre", code="album_exists")
            # Un álbum recién creado no tiene miembros: una portada
            # elegida nunca puede pertenecerle todavía.
            if theme["cover_mode"] == "chosen":
                raise ValidationError(
                    "La portada elegida debe ser un archivo vivo del "
                    "álbum; añade archivos y elígela al editar",
                    code="invalid_cover")
            try:
                row = self.albums.create(conn, name, theme)
            except sqlite3.IntegrityError:
                raise ConflictError(
                    "Ya existe un álbum con ese nombre", code="album_exists")
            self._audit(
                conn, "album_create",
                f"album_id={row['id']} template={theme['template']} "
                f"accent={theme['accent']} sort={theme['sort_order']}",
                auth=auth, ip=ip, ts=ts)
        return {"album": album_to_dict(row)}

    def get_album(self, album_id: str) -> dict:
        with self.db.connect() as conn:
            row = self._require(conn, album_id)
            payload = album_to_dict(row)
            payload["tags"] = [tag_to_dict(t) for t in
                               self.annotations.tags_for(
                                   conn, "album", album_id)]
            payload["comment_count"] = self.annotations.comment_count(
                conn, "album", album_id)
        return {"album": payload}

    def update_album(self, album_id: str, payload: dict, *,
                     auth=None, ip: str = "") -> dict:
        """PATCH parcial: nombre y/o tema y/o orden manual.

        Compatible con clientes viejos (``{name}`` renombra igual).
        Sin ningún campo conocido -> 400. La portada elegida debe
        ser miembro vivo en el momento de fijarla; después, si sale
        del álbum o va a papelera, la lectura cae a la automática
        sin perder la elección. ``manual_order`` lista ids del álbum
        (los no listados conservan su orden tras ellos) e implica
        ``sort_order=manual`` si no viene explícito."""
        if not isinstance(payload, dict):
            raise ValidationError("El cuerpo debe ser un objeto JSON")
        known = {"name", "template", "description", "accent",
                 "cover_mode", "chosen_cover_file_id", "sort_order",
                 "manual_order"}
        if not known.intersection(payload):
            raise ValidationError(
                "Nada que actualizar: falta name o un campo de tema")
        manual_order = None
        if "manual_order" in payload:
            manual_order = validate_file_ids(
                payload["manual_order"], maximum=MAX_ALBUM_MANUAL_ORDER)
            if "sort_order" not in payload:
                payload = {**payload, "sort_order": "manual"}
        ts = now_ts()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            current = self._require(conn, album_id)
            base = sanitize_album_theme(current)
            theme = self._theme_from_payload(
                payload, base=base, creating=False)
            fields = {key: theme[key] for key in (
                "template", "description", "accent", "cover_mode",
                "chosen_cover_file_id", "sort_order")
                if key in payload or (
                    key == "cover_mode"
                    and "chosen_cover_file_id" in payload) or (
                    key == "sort_order" and manual_order is not None)}
            if "name" in payload:
                name = validate_album_name(payload.get("name"))
                if self.albums.get_by_name_ci(
                        conn, name, exclude_id=album_id):
                    raise ConflictError(
                        "Ya existe un álbum con ese nombre",
                        code="album_exists")
                fields["name"] = name
            if theme["cover_mode"] == "chosen" and (
                    "chosen_cover_file_id" in payload
                    or payload.get("cover_mode") == "chosen"):
                # Solo se exige al fijar/reactivar la elección: un
                # PATCH de descripción no debe fallar porque la
                # portada elegida esté temporalmente en papelera.
                if not self.albums.is_live_member(
                        conn, album_id, theme["chosen_cover_file_id"]):
                    raise ValidationError(
                        "La portada elegida debe ser un archivo vivo "
                        "de este álbum", code="invalid_cover")
            if manual_order is not None:
                relations = set(self.albums.relation_ids(conn, album_id))
                foreign = [fid for fid in manual_order
                           if fid not in relations]
                if foreign:
                    raise ValidationError(
                        "manual_order contiene archivos que no están "
                        "en el álbum", code="invalid_manual_order")
            try:
                if fields:
                    self.albums.update(conn, album_id, fields, ts)
            except sqlite3.IntegrityError:
                raise ConflictError(
                    "Ya existe un álbum con ese nombre",
                    code="album_exists")
            if manual_order is not None:
                self.albums.set_manual_order(conn, album_id, manual_order)
                if not fields:
                    self.albums.touch(conn, album_id, ts)
            row = self.albums.get_with_aggregates(conn, album_id)
            changed = ",".join(sorted(
                set(fields) | ({"manual_order"}
                               if manual_order is not None else set())))
            # Auditoría sin contenido: ni nombre ni descripción.
            # Renombrar solo conserva su evento histórico.
            event = "album_rename" if set(fields) == {"name"} \
                and manual_order is None else "album_update"
            self._audit(conn, event,
                        f"album_id={album_id} fields={changed}",
                        auth=auth, ip=ip, ts=ts)
        return {"album": album_to_dict(row)}

    def rename_album(self, album_id: str, payload: dict, *,
                     auth=None, ip: str = "") -> dict:
        """Alias histórico del PATCH (solo renombrar)."""
        return self.update_album(album_id, payload, auth=auth, ip=ip)

    def delete_album(self, album_id: str, *, auth=None, ip: str = "") -> dict:
        ts = now_ts()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            self._require(conn, album_id)
            self.annotations.delete_for_targets(conn, "album", [album_id])
            files_kept = self.albums.delete(conn, album_id)
            # Borrar el álbum invalida sus enlaces temporales.
            revoked = self.shares.revoke_for_targets(
                conn, "album", [album_id], ts)
            if revoked:
                self._audit(conn, "share_revoke",
                            f"target_type=album shares={revoked} "
                            "reason=target_deleted",
                            auth=auth, ip=ip, ts=ts)
            self._audit(conn, "album_delete",
                        f"album_id={album_id} files_kept={files_kept}",
                        auth=auth, ip=ip, ts=ts)
        return {"deleted": True, "id": album_id, "files_kept": files_kept}

    def list_album_files(self, album_id: str, query: dict) -> dict:
        """Archivos vivos en el orden del álbum (o ``?sort=``).

        El cursor es propio de cada orden; cambiar de orden con un
        cursor viejo es 400 en vez de paginar mal en silencio. Sin
        ``sort`` manda el guardado (legacy: fecha descendente, como
        siempre)."""
        limit, where, params = timeline_query_filters(
            query, include_cursor=False)
        sort_values = query.get("sort") or []
        requested_sort = sort_values[0].strip().lower() \
            if sort_values and sort_values[0] else None
        cursor_values = query.get("cursor") or []
        cursor = cursor_values[0] if cursor_values else None
        with self.db.connect() as conn:
            album = self._require(conn, album_id)
            sort_order = validate_album_sort_order(requested_sort) \
                if requested_sort else \
                sanitize_album_theme(album)["sort_order"]
            cursor_key = decode_album_cursor(cursor, sort_order) \
                if cursor else None
            rows = self.files.list_album_files(
                conn, album_id=album_id, sort_order=sort_order,
                where=where, params=params, limit=limit + 1,
                cursor_key=cursor_key)
        page = rows[:limit]
        return {
            "files": [file_to_dict(r) for r in page],
            "next_cursor": encode_album_cursor(sort_order, page[-1])
            if len(rows) > limit and page else None,
            "album": album_to_dict(album),
            "sort_order": sort_order,
        }

    def add_files(self, album_id: str, payload: dict, *,
                  auth=None, ip: str = "") -> dict:
        """Añade archivos vivos; idempotente y transaccional.

        Inexistentes o en papelera cuentan como ``skipped`` (no se
        crea relación para ellos); ya presentes, ``already_present``.
        """
        file_ids = validate_file_ids(payload.get("file_ids"))
        ts = now_ts()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            self._require(conn, album_id)
            live = self.files.live_ids(conn, file_ids)
            present = self.albums.relation_file_ids(conn, album_id, file_ids)
            to_add = [fid for fid in file_ids
                      if fid in live and fid not in present]
            if to_add:
                self.albums.add_relations(conn, album_id, to_add, ts)
                self.albums.touch(conn, album_id, ts)
                self._audit(
                    conn, "album_files_add",
                    f"album_id={album_id} added={len(to_add)} "
                    f"already_present={len(live & present)} "
                    f"skipped={len(file_ids) - len(live)}",
                    auth=auth, ip=ip, ts=ts)
        return {
            "album_id": album_id,
            "added": len(to_add),
            "already_present": len(live & present),
            "skipped": len(file_ids) - len(live),
            "total": len(file_ids),
        }

    def remove_files(self, album_id: str, payload: dict, *,
                     auth=None, ip: str = "") -> dict:
        """Quita relaciones (también de archivos en papelera: la
        relación existe y se puede retirar); nunca borra archivos."""
        file_ids = validate_file_ids(payload.get("file_ids"))
        ts = now_ts()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            self._require(conn, album_id)
            present = self.albums.relation_file_ids(conn, album_id, file_ids)
            removed = self.albums.remove_relations(
                conn, album_id, [fid for fid in file_ids if fid in present])
            if removed:
                self.albums.touch(conn, album_id, ts)
                self._audit(
                    conn, "album_files_remove",
                    f"album_id={album_id} removed={removed} "
                    f"not_present={len(file_ids) - removed}",
                    auth=auth, ip=ip, ts=ts)
        return {
            "album_id": album_id,
            "removed": removed,
            "not_present": len(file_ids) - removed,
            "total": len(file_ids),
        }

