from __future__ import annotations

from ..db import Database
from ..http.serializers import album_to_dict, file_to_dict, share_to_dict
from ..repositories import AlbumRepository
from ..validation import now_ts
from .folders import FolderService


class HomeService:
    """GET /api/home (1.14.0): resumen de Inicio en una respuesta.

    Recientes por subida, destacados, álbumes/carpetas recientes,
    enlaces activos y estado de subida. Consultas agregadas acotadas
    (sin N+1): carpetas reutiliza el enriquecido de FolderService y
    se ordena en memoria por último archivo.
    """

    def __init__(self, db: Database, folders: FolderService,
                 albums: AlbumRepository | None = None):
        self.db = db
        self.folders = folders
        self.albums = albums or AlbumRepository(db)

    def home(self) -> dict:
        now = now_ts()
        with self.db.connect() as conn:
            recent = conn.execute(
                """SELECT * FROM files WHERE deleted_at IS NULL
                   ORDER BY created_at DESC, id DESC LIMIT 12"""
            ).fetchall()
            starred = conn.execute(
                """SELECT * FROM files
                   WHERE deleted_at IS NULL AND favorite=1
                   ORDER BY updated_at DESC, created_at DESC, id DESC
                   LIMIT 12"""
            ).fetchall()
            album_rows = self.albums.list_with_aggregates(conn)[:6]
            folders = self.folders._enriched(conn)
            # COUNT(*) OVER() trae el total activo en la misma
            # consulta de la página (1.16.0: una consulta menos).
            share_rows = conn.execute(
                """SELECT *, COUNT(*) OVER() AS _active_total FROM shares
                   WHERE revoked_at IS NULL AND expires_at > ?
                     AND (max_downloads IS NULL
                          OR download_count < max_downloads)
                   ORDER BY created_at DESC LIMIT 6""",
                (now,),
            ).fetchall()
            active_shares = (share_rows[0]["_active_total"]
                             if share_rows else 0)
            uploads = conn.execute(
                """SELECT COUNT(*) AS active,
                          COALESCE(SUM(offset),0) AS uploaded_bytes,
                          COALESCE(SUM(expected_size),0) AS expected_bytes,
                          MAX(updated_at) AS last_activity_at
                   FROM uploads WHERE status='uploading'"""
            ).fetchone()
            counts = conn.execute(
                """SELECT
                     SUM(CASE WHEN deleted_at IS NULL THEN 1 ELSE 0 END)
                       AS live_files,
                     SUM(CASE WHEN deleted_at IS NULL AND favorite=1
                              THEN 1 ELSE 0 END) AS favorite_files,
                     SUM(CASE WHEN deleted_at IS NOT NULL THEN 1 ELSE 0 END)
                       AS trashed_files,
                     MAX(CASE WHEN deleted_at IS NULL
                              THEN created_at END) AS last_upload_at
                   FROM files"""
            ).fetchone()
            last_upload = counts["last_upload_at"]
        recent_folders = sorted(
            (f for f in folders if (f.get("recursive_file_count") or 0) > 0),
            key=lambda f: (f.get("latest_file_at") or 0,
                           f.get("updated_at") or 0),
            reverse=True,
        )[:6]
        return {
            "recent_files": [file_to_dict(r) for r in recent],
            "starred_files": [file_to_dict(r) for r in starred],
            "recent_albums": [album_to_dict(r) for r in album_rows],
            "recent_folders": recent_folders,
            "active_shares": [
                share_to_dict(r, now=now) for r in share_rows],
            "active_share_count": active_shares,
            "upload_status": {
                "active_uploads": uploads["active"] or 0,
                "uploaded_bytes": uploads["uploaded_bytes"] or 0,
                "expected_bytes": uploads["expected_bytes"] or 0,
                "last_activity_at": uploads["last_activity_at"],
                "last_upload_at": last_upload,
            },
            "counts": {
                "live_files": counts["live_files"] or 0,
                "favorite_files": counts["favorite_files"] or 0,
                "trashed_files": counts["trashed_files"] or 0,
            },
        }
