from __future__ import annotations

import uuid

from .base import BaseRepository


class VersionRepository(BaseRepository):
    """Historial append-only; files.* es siempre la versión actual."""

    table = "file_versions"

    def ensure_initial(self, conn, file_row, *, ts: int):
        """Crea la v1 desde la fila actual si un catálogo restaurado
        antiguo aún no la tiene (la migración normal ya la crea)."""
        existing = conn.execute(
            "SELECT * FROM file_versions WHERE file_id=? "
            "ORDER BY version_no DESC LIMIT 1", (file_row["id"],)).fetchone()
        if existing:
            return existing
        version_id = f"initial-{file_row['id']}"
        conn.execute(
            """INSERT OR IGNORE INTO file_versions(
                   id,file_id,version_no,name,mime,size,sha256,object_path,
                   thumb_path,preview_path,device_id,source,created_at)
               VALUES(?,?,1,?,?,?,?,?,?,?,NULL,'initial',?)""",
            (version_id, file_row["id"], file_row["name"], file_row["mime"],
             file_row["size"], file_row["sha256"], file_row["object_path"],
             file_row["thumb_path"], file_row["preview_path"],
             file_row["created_at"]))
        return conn.execute(
            "SELECT * FROM file_versions WHERE file_id=? "
            "ORDER BY version_no DESC LIMIT 1", (file_row["id"],)).fetchone()

    def list_for_file(self, conn, file_id: str):
        return conn.execute(
            "SELECT * FROM file_versions WHERE file_id=? "
            "ORDER BY version_no DESC", (file_id,)).fetchall()

    def get_for_file(self, conn, file_id: str, version_id: str):
        return conn.execute(
            "SELECT * FROM file_versions WHERE file_id=? AND id=?",
            (file_id, version_id)).fetchone()

    def append(self, conn, *, file_id, name, mime, size, sha256,
               object_path, thumb_path, preview_path, device_id,
               source, ts):
        row = conn.execute(
            "SELECT COALESCE(MAX(version_no),0)+1 AS n "
            "FROM file_versions WHERE file_id=?", (file_id,)).fetchone()
        version_no = int(row["n"])
        version_id = str(uuid.uuid4())
        conn.execute(
            """INSERT INTO file_versions(
                   id,file_id,version_no,name,mime,size,sha256,object_path,
                   thumb_path,preview_path,device_id,source,created_at)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            (version_id, file_id, version_no, name, mime, size, sha256,
             str(object_path),
             str(thumb_path) if thumb_path else None,
             str(preview_path) if preview_path else None,
             device_id, source, ts))
        return self.get(conn, version_id)

    def count_for_file(self, conn, file_id: str) -> int:
        if not self.table_exists(conn, "file_versions"):
            return 1
        return conn.execute(
            "SELECT COUNT(*) c FROM file_versions WHERE file_id=?",
            (file_id,)).fetchone()["c"]

    def delete_for_files(self, conn, file_ids) -> int:
        if not file_ids or not self.table_exists(conn, "file_versions"):
            return 0
        return conn.execute(
            f"DELETE FROM file_versions WHERE file_id IN "
            f"({self.placeholders(file_ids)})", list(file_ids)).rowcount

    def references_excluding(self, conn, *, sha256, object_path,
                             exclude_file_id) -> int:
        """Versiones de OTROS archivos que usan este contenido/ruta."""
        if not self.table_exists(conn, "file_versions"):
            return 0
        return conn.execute(
            """SELECT COUNT(*) c FROM file_versions
                WHERE file_id<>? AND (sha256=? OR object_path=?
                      OR thumb_path=? OR preview_path=?)""",
            (exclude_file_id, sha256, object_path, object_path,
             object_path)).fetchone()["c"]

    def path_references_excluding(self, conn, path, exclude_file_id) -> int:
        if not path or not self.table_exists(conn, "file_versions"):
            return 0
        return conn.execute(
            """SELECT COUNT(*) c FROM file_versions
                WHERE file_id<>? AND (object_path=? OR thumb_path=?
                      OR preview_path=?)""",
            (exclude_file_id, path, path, path)).fetchone()["c"]

    def live_references(self, conn):
        """Objetos/derivados de versiones de archivos vivos."""
        if not self.table_exists(conn, "file_versions"):
            return []
        return conn.execute(
            """SELECT v.sha256, v.object_path, v.thumb_path, v.preview_path
                 FROM file_versions v JOIN files f ON f.id=v.file_id
                WHERE f.deleted_at IS NULL""").fetchall()

    def trashed_references(self, conn):
        if not self.table_exists(conn, "file_versions"):
            return []
        return conn.execute(
            """SELECT v.sha256, v.object_path, v.thumb_path, v.preview_path
                 FROM file_versions v JOIN files f ON f.id=v.file_id
                WHERE f.deleted_at IS NOT NULL""").fetchall()
