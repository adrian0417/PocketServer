from __future__ import annotations

import sqlite3
import uuid
from pathlib import Path

from ..validation import now_ts
from .base import BaseRepository


class UploadRepository(BaseRepository):
    table = "uploads"

    def create(self, conn, *, name, folder, folder_id, mime, size, sha256, temp_path: Path, upload_id: str | None = None, taken_at=None, taken_source=None, version_of_file_id=None, upload_source="legacy", created_by_device_id=None):
        upload_id = upload_id or str(uuid.uuid4())
        ts = now_ts()
        try:
            conn.execute(
                """INSERT INTO uploads(id,name,folder,folder_id,mime,expected_size,
                       expected_sha256,temp_path,created_at,updated_at,taken_at,taken_source,
                       version_of_file_id,upload_source,created_by_device_id)
                   VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                (upload_id, name, folder, folder_id, mime, size, sha256 or None,
                 str(temp_path), ts, ts, taken_at,
                 taken_source if taken_at is not None else None,
                 version_of_file_id, upload_source, created_by_device_id),
            )
        except sqlite3.OperationalError:
            # Catálogo anterior a v9 aún sin migrar (tests/compat).
            conn.execute(
                """INSERT INTO uploads(id,name,folder,folder_id,mime,expected_size,
                       expected_sha256,temp_path,created_at,updated_at,taken_at,taken_source)
                   VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""",
                (upload_id, name, folder, folder_id, mime, size, sha256 or None,
                 str(temp_path), ts, ts, taken_at,
                 taken_source if taken_at is not None else None),
            )
        return self.get(conn, upload_id)

    def stale_uploading(self, conn, cutoff: int):
        return conn.execute(
            "SELECT * FROM uploads WHERE status='uploading' AND updated_at<?", (cutoff,)
        ).fetchall()
