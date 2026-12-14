from __future__ import annotations

from .base import BaseRepository


class BackupRepository(BaseRepository):
    table = "backups"

    def list_all(self, conn, limit: int, offset: int):
        return conn.execute(
            "SELECT * FROM backups ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?",
            (limit, offset),
        ).fetchall()
