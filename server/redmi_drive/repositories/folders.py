from __future__ import annotations

import uuid

from ..db import Database
from ..validation import now_ts
from .base import BaseRepository


class FolderRepository(BaseRepository):
    table = "folders"

    def get_live(self, conn, folder_id: str):
        return conn.execute(
            "SELECT * FROM folders WHERE id=? AND deleted_at IS NULL", (folder_id,)
        ).fetchone()

    def get_by_path(self, conn, path: str):
        return conn.execute(
            "SELECT * FROM folders WHERE lower(path)=lower(?) AND deleted_at IS NULL", (path,)
        ).fetchone()

    def ensure_path(self, conn, path: str) -> str | None:
        return Database.ensure_folder_path(conn, path)

    def create(self, conn, name: str, parent_id: str | None, path: str):
        folder_id = str(uuid.uuid4())
        ts = now_ts()
        conn.execute(
            """INSERT INTO folders(id,parent_id,name,path,created_at,updated_at)
               VALUES(?,?,?,?,?,?)""",
            (folder_id, parent_id, name, path, ts, ts),
        )
        return self.get_live(conn, folder_id)

    def list_live(self, conn, parent_id: str | None = None, *, root_only=False):
        base = """
            SELECT f.*,
              (SELECT COUNT(*) FROM folders c WHERE c.parent_id=f.id AND c.deleted_at IS NULL) AS child_folder_count,
              (SELECT COUNT(*) FROM files fi WHERE fi.folder_id=f.id AND fi.deleted_at IS NULL) AS file_count
            FROM folders f WHERE f.deleted_at IS NULL
        """
        if root_only:
            rows = conn.execute(base + " AND f.parent_id IS NULL ORDER BY lower(f.name)").fetchall()
        elif parent_id is not None:
            rows = conn.execute(base + " AND f.parent_id=? ORDER BY lower(f.name)", (parent_id,)).fetchall()
        else:
            rows = conn.execute(base + " ORDER BY lower(f.path)").fetchall()
        return rows

    def direct_aggregates(self, conn) -> dict:
        """Agregados directos por carpeta en 2 consultas (sin N+1).

        Vivos: nº, bytes y fecha más reciente; papelera: solo nº (para
        distinguir «vacía» de «solo papelera»). Portada: archivo vivo
        con miniatura más reciente de cada carpeta (window function).
        """
        aggregates = {}
        for row in conn.execute(
            """SELECT folder_id,
                 SUM(CASE WHEN deleted_at IS NULL THEN 1 ELSE 0 END) AS live_count,
                 SUM(CASE WHEN deleted_at IS NULL THEN size ELSE 0 END) AS live_size,
                 MAX(CASE WHEN deleted_at IS NULL THEN created_at END) AS latest_at,
                 SUM(CASE WHEN deleted_at IS NOT NULL THEN 1 ELSE 0 END) AS trashed_count
               FROM files WHERE folder_id IS NOT NULL GROUP BY folder_id"""
        ).fetchall():
            aggregates[row["folder_id"]] = {
                "live_count": row["live_count"] or 0,
                "live_size": row["live_size"] or 0,
                "latest_at": row["latest_at"],
                "trashed_count": row["trashed_count"] or 0,
                "cover_file_id": None,
                "cover_at": None,
            }
        for row in conn.execute(
            """SELECT folder_id, id, created_at FROM (
                 SELECT folder_id, id, created_at,
                        ROW_NUMBER() OVER (PARTITION BY folder_id
                          ORDER BY created_at DESC, id DESC) AS rn
                 FROM files
                 WHERE folder_id IS NOT NULL AND deleted_at IS NULL
                   AND thumb_path IS NOT NULL)
               WHERE rn = 1"""
        ).fetchall():
            entry = aggregates.setdefault(row["folder_id"], {
                "live_count": 0, "live_size": 0, "latest_at": None,
                "trashed_count": 0, "cover_file_id": None, "cover_at": None,
            })
            entry["cover_file_id"] = row["id"]
            entry["cover_at"] = row["created_at"]
        return aggregates

    def descendants(self, conn, folder_id: str):
        return conn.execute(
            """WITH RECURSIVE tree(id) AS (
                 SELECT id FROM folders WHERE parent_id=? AND deleted_at IS NULL
                 UNION ALL
                 SELECT f.id FROM folders f JOIN tree t ON f.parent_id=t.id
                 WHERE f.deleted_at IS NULL)
               SELECT id FROM tree""",
            (folder_id,),
        ).fetchall()

    def content_counts(self, conn, folder_id: str) -> tuple[int, int]:
        child_folders = conn.execute(
            "SELECT COUNT(*) c FROM folders WHERE parent_id=? AND deleted_at IS NULL", (folder_id,)
        ).fetchone()["c"]
        files = conn.execute(
            "SELECT COUNT(*) c FROM files WHERE folder_id=?", (folder_id,)
        ).fetchone()["c"]
        return child_folders, files
