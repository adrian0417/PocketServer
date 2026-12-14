from __future__ import annotations

from .base import BaseRepository

# Retención razonable de la actividad de usuario (1.14.0): 180 días y
# como mucho 5000 eventos; la poda corre al insertar, en la misma
# transacción, sin trabajo en segundo plano.
ACTIVITY_RETENTION_SECONDS = 180 * 24 * 3600
ACTIVITY_MAX_ROWS = 5000

ACTIVITY_EVENTS = (
    "upload", "trash", "restore", "purge", "favorite", "unfavorite",
    "rename", "move", "album_create", "album_update", "album_delete",
    "album_add", "album_remove", "share_create", "share_revoke",
    "share_download", "folder_create", "folder_rename", "folder_delete",
    "bulk_trash", "bulk_restore", "bulk_purge",
    "version_create", "version_restore", "tag_add", "tag_remove",
    "comment_add", "comment_update", "comment_delete",
    "cleanup_trash", "cleanup_restore",
)


class ActivityRepository(BaseRepository):
    """Actividad visible para el usuario, separada de audit_log.

    Nunca guarda secretos: solo evento, objetivo (tipo/id/nombre
    visible), conteo y dispositivo. La IP no se expone aquí (queda en
    la auditoría de seguridad). No viaja en backups.
    """

    table = "activity_log"

    def record(self, conn, *, event: str, target_type=None, target_id=None,
               target_name=None, item_count=None, device_id=None,
               created_at: int) -> None:
        if not self.table_exists(conn, "activity_log"):
            return
        conn.execute(
            """INSERT INTO activity_log(event,target_type,target_id,
                   target_name,item_count,device_id,created_at)
               VALUES(?,?,?,?,?,?,?)""",
            (event, target_type,
             str(target_id)[:128] if target_id else None,
             str(target_name)[:255] if target_name else None,
             item_count, device_id, created_at),
        )
        conn.execute(
            "DELETE FROM activity_log WHERE created_at < ?",
            (created_at - ACTIVITY_RETENTION_SECONDS,),
        )
        conn.execute(
            """DELETE FROM activity_log WHERE id IN (
                   SELECT id FROM activity_log
                   ORDER BY id DESC LIMIT -1 OFFSET ?)""",
            (ACTIVITY_MAX_ROWS,),
        )

    def list_page(self, conn, *, before_id, limit: int, events=None):
        where, params = [], []
        if before_id is not None:
            where.append("id < ?")
            params.append(before_id)
        if events:
            where.append(
                f"event IN ({self.placeholders(events)})")
            params.extend(events)
        sql = f"""SELECT * FROM activity_log
                  WHERE {' AND '.join(where) if where else '1=1'}
                  ORDER BY id DESC LIMIT ?"""
        return conn.execute(sql, [*params, limit]).fetchall()
