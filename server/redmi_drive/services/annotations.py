from __future__ import annotations

from ..db import Database
from ..errors import NotFoundError, ValidationError
from ..http.serializers import comment_to_dict, tag_to_dict
from ..repositories import (ActivityRepository, AlbumRepository,
                            AnnotationRepository, FileRepository)
from ..validation import (MAX_COMMENTS_PER_TARGET, MAX_TAGS_PER_TARGET,
                          now_ts, validate_comment, validate_tags)


class AnnotationService:
    """Etiquetas y comentarios simples de archivo/álbum (1.15.0).

    Límites: 20 etiquetas/objetivo (40 caracteres), 200 comentarios/
    objetivo (1000 caracteres). La actividad registra el hecho y el
    nombre del objetivo, nunca el texto del comentario ni las
    etiquetas. Viajan en backups (snapshot del catálogo).
    """

    def __init__(self, db: Database, annotations: AnnotationRepository,
                 files: FileRepository, albums: AlbumRepository,
                 activity=None):
        self.db = db
        self.annotations = annotations
        self.files = files
        self.albums = albums
        self.activity = activity or ActivityRepository(db)

    def _target(self, conn, target_type: str, target_id: str):
        if target_type == "file":
            row = self.files.get(conn, target_id)
            if not row:
                raise NotFoundError("Archivo no encontrado")
            return row["name"]
        if target_type == "album":
            row = self.albums.get(conn, target_id)
            if not row:
                raise NotFoundError("Álbum no encontrado",
                                    code="album_not_found")
            return row["name"]
        raise ValidationError("target_type no válido", code="invalid_target")

    def _record(self, conn, event, target_type, target_id, name,
                count, auth, ts):
        self.activity.record(
            conn, event=event, target_type=target_type,
            target_id=target_id, target_name=name, item_count=count,
            device_id=getattr(auth, "device_id", None), created_at=ts)

    # -- etiquetas -------------------------------------------------------
    def list_all_tags(self) -> dict:
        with self.db.connect() as conn:
            rows = self.annotations.list_tags(conn)
        return {"tags": [tag_to_dict(r) for r in rows]}

    def get_tags(self, target_type, target_id) -> dict:
        with self.db.connect() as conn:
            self._target(conn, target_type, target_id)
            rows = self.annotations.tags_for(conn, target_type, target_id)
        return {"tags": [tag_to_dict(r) for r in rows]}

    def add_tags(self, target_type, target_id, payload, *, auth=None):
        names = validate_tags(payload.get("tags", payload.get("tag")))
        if not names:
            raise ValidationError("Sin etiquetas que añadir",
                                  code="invalid_tag")
        ts = now_ts()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            name = self._target(conn, target_type, target_id)
            current = {r["name"].lower() for r in
                       self.annotations.tags_for(conn, target_type,
                                                 target_id)}
            if len(current | {n.lower() for n in names}) > \
                    MAX_TAGS_PER_TARGET:
                raise ValidationError(
                    f"Como máximo {MAX_TAGS_PER_TARGET} etiquetas por "
                    "elemento", code="too_many_tags")
            added = self.annotations.add_tags(
                conn, target_type, target_id, names, ts)
            if added:
                self._record(conn, "tag_add", target_type, target_id,
                             name, added, auth, ts)
            rows = self.annotations.tags_for(conn, target_type, target_id)
        return {"tags": [tag_to_dict(r) for r in rows], "added": added}

    def set_tags(self, target_type, target_id, payload, *, auth=None):
        names = validate_tags(payload.get("tags", []))
        ts = now_ts()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            name = self._target(conn, target_type, target_id)
            before = {r["name"].lower() for r in
                      self.annotations.tags_for(conn, target_type,
                                                target_id)}
            self.annotations.set_tags(conn, target_type, target_id,
                                      names, ts)
            after = {n.lower() for n in names}
            if after - before:
                self._record(conn, "tag_add", target_type, target_id,
                             name, len(after - before), auth, ts)
            if before - after:
                self._record(conn, "tag_remove", target_type, target_id,
                             name, len(before - after), auth, ts)
            rows = self.annotations.tags_for(conn, target_type, target_id)
        return {"tags": [tag_to_dict(r) for r in rows]}

    def remove_tags(self, target_type, target_id, payload, *, auth=None):
        names = validate_tags(payload.get("tags", payload.get("tag")))
        ts = now_ts()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            name = self._target(conn, target_type, target_id)
            removed = self.annotations.remove_tags(
                conn, target_type, target_id, names)
            if removed:
                self._record(conn, "tag_remove", target_type, target_id,
                             name, removed, auth, ts)
            rows = self.annotations.tags_for(conn, target_type, target_id)
        return {"tags": [tag_to_dict(r) for r in rows],
                "removed": removed}

    # -- comentarios -----------------------------------------------------
    def list_comments(self, target_type, target_id) -> dict:
        with self.db.connect() as conn:
            self._target(conn, target_type, target_id)
            rows = self.annotations.comments_for(
                conn, target_type, target_id, limit=MAX_COMMENTS_PER_TARGET)
        return {"comments": [comment_to_dict(r) for r in rows]}

    def add_comment(self, target_type, target_id, payload, *, auth=None):
        body = validate_comment(payload.get("body", payload.get("text")))
        ts = now_ts()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            name = self._target(conn, target_type, target_id)
            if self.annotations.comment_count(
                    conn, target_type, target_id) >= MAX_COMMENTS_PER_TARGET:
                raise ValidationError(
                    f"Como máximo {MAX_COMMENTS_PER_TARGET} comentarios "
                    "por elemento", code="too_many_comments")
            row = self.annotations.add_comment(
                conn, target_type, target_id, body,
                getattr(auth, "device_id", None), ts)
            self._record(conn, "comment_add", target_type, target_id,
                         name, 1, auth, ts)
        return {"comment": comment_to_dict(row)}

    def update_comment(self, comment_id, payload, *, auth=None):
        body = validate_comment(payload.get("body", payload.get("text")))
        ts = now_ts()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            row = self.annotations.get_comment(conn, comment_id)
            if not row:
                raise NotFoundError("Comentario no encontrado",
                                    code="comment_not_found")
            conn.execute(
                "UPDATE comments SET body=?, updated_at=? WHERE id=?",
                (body, ts, comment_id))
            name = self._target(conn, row["target_type"], row["target_id"])
            self._record(conn, "comment_update", row["target_type"],
                         row["target_id"], name, 1, auth, ts)
            updated = self.annotations.get_comment(conn, comment_id)
        return {"comment": comment_to_dict(updated)}

    def delete_comment(self, comment_id, *, auth=None):
        ts = now_ts()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            row = self.annotations.get_comment(conn, comment_id)
            if not row:
                raise NotFoundError("Comentario no encontrado",
                                    code="comment_not_found")
            conn.execute("DELETE FROM comments WHERE id=?", (comment_id,))
            name = self._target(conn, row["target_type"], row["target_id"])
            self._record(conn, "comment_delete", row["target_type"],
                         row["target_id"], name, 1, auth, ts)
        return {"deleted": True, "id": comment_id}
