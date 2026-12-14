from __future__ import annotations

from ..db import Database


class BaseRepository:
    table = ""

    def __init__(self, db: Database):
        self.db = db

    def get(self, conn, item_id: str):
        return conn.execute(f"SELECT * FROM {self.table} WHERE id=?", (item_id,)).fetchone()

    @staticmethod
    def table_exists(conn, table: str) -> bool:
        """Para limpiezas defensivas sobre catálogos restaurados que
        pueden no traer tablas nuevas (p. ej. album_files en v3)."""
        return conn.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
            (table,),
        ).fetchone() is not None

    @staticmethod
    def placeholders(values) -> str:
        return ",".join("?" for _ in values)
