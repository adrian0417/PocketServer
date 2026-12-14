from __future__ import annotations

import uuid

from .base import BaseRepository


class AnnotationRepository(BaseRepository):
    """Etiquetas y comentarios para archivos y álbumes (target_type)."""

    table = "tags"

    # -- etiquetas ------------------------------------------------------
    def tags_for(self, conn, target_type: str, target_id: str):
        if not self.table_exists(conn, "taggings"):
            return []
        return conn.execute(
            """SELECT t.* FROM tags t
                 JOIN taggings g ON g.tag_id=t.id
                WHERE g.target_type=? AND g.target_id=?
                ORDER BY lower(t.name)""",
            (target_type, target_id)).fetchall()

    def list_tags(self, conn):
        if not self.table_exists(conn, "tags"):
            return []
        return conn.execute(
            """SELECT t.*,
                      SUM(CASE WHEN g.target_type='file' THEN 1 ELSE 0 END)
                          AS file_count,
                      SUM(CASE WHEN g.target_type='album' THEN 1 ELSE 0 END)
                          AS album_count
                 FROM tags t LEFT JOIN taggings g ON g.tag_id=t.id
                GROUP BY t.id ORDER BY lower(t.name)""").fetchall()

    def ensure_tag(self, conn, name: str, ts: int):
        row = conn.execute(
            "SELECT * FROM tags WHERE lower(name)=lower(?)",
            (name,)).fetchone()
        if row:
            return row
        tag_id = str(uuid.uuid4())
        conn.execute(
            "INSERT INTO tags(id,name,created_at) VALUES(?,?,?)",
            (tag_id, name, ts))
        return self.get(conn, tag_id)

    def add_tags(self, conn, target_type, target_id, names, ts) -> int:
        added = 0
        for name in names:
            tag = self.ensure_tag(conn, name, ts)
            cursor = conn.execute(
                """INSERT OR IGNORE INTO taggings(
                       tag_id,target_type,target_id,created_at)
                   VALUES(?,?,?,?)""",
                (tag["id"], target_type, target_id, ts))
            added += cursor.rowcount
        return added

    def remove_tags(self, conn, target_type, target_id, names) -> int:
        removed = 0
        for name in names:
            cursor = conn.execute(
                """DELETE FROM taggings
                    WHERE target_type=? AND target_id=?
                      AND tag_id IN (SELECT id FROM tags
                                      WHERE lower(name)=lower(?))""",
                (target_type, target_id, name))
            removed += cursor.rowcount
        self.prune_orphan_tags(conn)
        return removed

    def set_tags(self, conn, target_type, target_id, names, ts) -> None:
        conn.execute(
            "DELETE FROM taggings WHERE target_type=? AND target_id=?",
            (target_type, target_id))
        self.add_tags(conn, target_type, target_id, names, ts)
        self.prune_orphan_tags(conn)

    @staticmethod
    def prune_orphan_tags(conn) -> None:
        conn.execute(
            "DELETE FROM tags WHERE id NOT IN (SELECT tag_id FROM taggings)")

    # -- comentarios ----------------------------------------------------
    def comments_for(self, conn, target_type, target_id, *, limit=100):
        if not self.table_exists(conn, "comments"):
            return []
        return conn.execute(
            """SELECT * FROM comments
                WHERE target_type=? AND target_id=?
                ORDER BY created_at DESC, id DESC LIMIT ?""",
            (target_type, target_id, limit)).fetchall()

    def comment_count(self, conn, target_type, target_id) -> int:
        if not self.table_exists(conn, "comments"):
            return 0
        return conn.execute(
            """SELECT COUNT(*) c FROM comments
                WHERE target_type=? AND target_id=?""",
            (target_type, target_id)).fetchone()["c"]

    def get_comment(self, conn, comment_id: str):
        if not self.table_exists(conn, "comments"):
            return None
        return conn.execute(
            "SELECT * FROM comments WHERE id=?", (comment_id,)).fetchone()

    def add_comment(self, conn, target_type, target_id, body,
                    device_id, ts):
        comment_id = str(uuid.uuid4())
        conn.execute(
            """INSERT INTO comments(
                   id,target_type,target_id,body,device_id,
                   created_at,updated_at)
               VALUES(?,?,?,?,?,?,?)""",
            (comment_id, target_type, target_id, body, device_id, ts, ts))
        return self.get_comment(conn, comment_id)

    def delete_for_targets(self, conn, target_type, target_ids) -> None:
        """Limpieza al purgar archivo / borrar álbum (explícita: un
        snapshot restaurado puede no traer FKs/CASCADE)."""
        if not target_ids:
            return
        placeholders = self.placeholders(target_ids)
        if self.table_exists(conn, "taggings"):
            conn.execute(
                f"DELETE FROM taggings WHERE target_type=? "
                f"AND target_id IN ({placeholders})",
                [target_type, *target_ids])
            self.prune_orphan_tags(conn)
        if self.table_exists(conn, "comments"):
            conn.execute(
                f"DELETE FROM comments WHERE target_type=? "
                f"AND target_id IN ({placeholders})",
                [target_type, *target_ids])
