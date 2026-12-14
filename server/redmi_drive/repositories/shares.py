from __future__ import annotations

from .base import BaseRepository


class ShareRepository(BaseRepository):
    """SQL de enlaces temporales. Solo llega el SHA-256 del token.

    La tabla ``shares`` nunca viaja en backups (scrub + restore la
    eliminan): un enlace activo no resucita tras restaurar.
    """

    table = "shares"

    def insert(self, conn, *, share_id, token_hash, target_type, target_id,
               target_name, created_by_device_id, created_at, expires_at,
               max_downloads) -> None:
        conn.execute(
            """INSERT INTO shares(id,token_hash,target_type,target_id,
                   target_name,created_by_device_id,created_at,expires_at,
                   max_downloads,download_count,revoked_at,last_download_at)
               VALUES(?,?,?,?,?,?,?,?,?,0,NULL,NULL)""",
            (share_id, token_hash, target_type, target_id, target_name,
             created_by_device_id, created_at, expires_at, max_downloads),
        )

    def get_by_token_hash(self, conn, token_hash: str):
        return conn.execute(
            "SELECT * FROM shares WHERE token_hash=?", (token_hash,)
        ).fetchone()

    def list_recent(self, conn, limit: int):
        return conn.execute(
            "SELECT * FROM shares ORDER BY created_at DESC, rowid DESC LIMIT ?",
            (limit,),
        ).fetchall()

    def revoke(self, conn, share_id: str, revoked_at: int) -> int:
        """Idempotente: solo la primera revocación sella revoked_at."""
        return conn.execute(
            "UPDATE shares SET revoked_at=? WHERE id=? AND revoked_at IS NULL",
            (revoked_at, share_id),
        ).rowcount

    def claim_download(self, conn, share_id: str, now: int) -> int:
        """Reserva una descarga atómicamente.

        Falla (0) si entre la resolución y la reserva el enlace fue
        revocado (p. ej. el archivo se envió a la papelera), caducó o
        agotó su límite con otra descarga concurrente.
        """
        return conn.execute(
            """UPDATE shares
               SET download_count=download_count+1, last_download_at=?
               WHERE id=? AND revoked_at IS NULL AND expires_at>?
                 AND (max_downloads IS NULL OR download_count<max_downloads)""",
            (now, share_id, now),
        ).rowcount

    def revoke_for_targets(self, conn, target_type: str, target_ids,
                           revoked_at: int) -> int:
        """Invalida enlaces de objetivos borrados (papelera/álbum/carpeta).

        Guardada por existencia de tabla: un catálogo restaurado
        anterior a v6 puede no traerla hasta que migrate() la cree.
        """
        ids = list(target_ids)
        if not ids or not self.table_exists(conn, "shares"):
            return 0
        total = 0
        for start in range(0, len(ids), 500):
            chunk = ids[start:start + 500]
            total += conn.execute(
                f"""UPDATE shares SET revoked_at=?
                    WHERE target_type=? AND revoked_at IS NULL
                      AND target_id IN ({self.placeholders(chunk)})""",
                [revoked_at, target_type, *chunk],
            ).rowcount
        return total

    def revoke_all_file_shares(self, conn, revoked_at: int) -> int:
        if not self.table_exists(conn, "shares"):
            return 0
        return conn.execute(
            """UPDATE shares SET revoked_at=?
               WHERE target_type='file' AND revoked_at IS NULL""",
            (revoked_at,),
        ).rowcount

    # -- Resolución de objetivos (solo vivos; nunca papelera) ----------
    def live_file(self, conn, file_id: str):
        return conn.execute(
            "SELECT * FROM files WHERE id=? AND deleted_at IS NULL",
            (file_id,),
        ).fetchone()

    def live_folder(self, conn, folder_id: str):
        return conn.execute(
            "SELECT * FROM folders WHERE id=? AND deleted_at IS NULL",
            (folder_id,),
        ).fetchone()

    def album(self, conn, album_id: str):
        if not self.table_exists(conn, "albums"):
            return None
        return conn.execute(
            "SELECT * FROM albums WHERE id=?", (album_id,)
        ).fetchone()

    def folder_files(self, conn, folder_id: str):
        """Archivos vivos de la carpeta y descendientes vivas."""
        return conn.execute(
            """WITH RECURSIVE tree(id, path) AS (
                   SELECT id, path FROM folders
                   WHERE id=? AND deleted_at IS NULL
                   UNION ALL
                   SELECT f.id, f.path FROM folders f
                   JOIN tree t ON f.parent_id=t.id
                   WHERE f.deleted_at IS NULL)
               SELECT fi.*, t.path AS folder_path
               FROM files fi JOIN tree t ON fi.folder_id=t.id
               WHERE fi.deleted_at IS NULL
               ORDER BY lower(t.path), lower(fi.name), fi.id""",
            (folder_id,),
        ).fetchall()

    def album_files(self, conn, album_id: str):
        """Vivos del álbum en su orden guardado (1.13.0).

        Un catálogo pre-v7 sin columnas de tema cae al orden por
        nombre histórico; la migración lo añade al arrancar."""
        from .albums import album_file_order
        from ..validation import sanitize_album_theme

        album = self.album(conn, album_id)
        columns = {r[1] for r in conn.execute("PRAGMA table_info(albums)")} \
            if album is not None else set()
        rel_columns = {r[1] for r in conn.execute(
            "PRAGMA table_info(album_files)")}
        if album is not None and "sort_order" in columns \
                and "position" in rel_columns:
            order = album_file_order(
                sanitize_album_theme(album)["sort_order"],
                file_alias="fi")
        else:
            order = "lower(fi.name), fi.id"
        return conn.execute(
            f"""SELECT fi.*, '' AS folder_path
               FROM album_files af JOIN files fi ON fi.id=af.file_id
               WHERE af.album_id=? AND fi.deleted_at IS NULL
               ORDER BY {order}""",
            (album_id,),
        ).fetchall()

    def folder_summary(self, conn, folder_id: str):
        return conn.execute(
            """WITH RECURSIVE tree(id) AS (
                   SELECT id FROM folders WHERE id=? AND deleted_at IS NULL
                   UNION ALL
                   SELECT f.id FROM folders f JOIN tree t ON f.parent_id=t.id
                   WHERE f.deleted_at IS NULL)
               SELECT COUNT(fi.id) AS file_count,
                      COALESCE(SUM(fi.size),0) AS total_size
               FROM tree LEFT JOIN files fi
                 ON fi.folder_id=tree.id AND fi.deleted_at IS NULL""",
            (folder_id,),
        ).fetchone()

    def album_summary(self, conn, album_id: str):
        return conn.execute(
            """SELECT COUNT(fi.id) AS file_count,
                      COALESCE(SUM(fi.size),0) AS total_size
               FROM album_files af
               LEFT JOIN files fi ON fi.id=af.file_id AND fi.deleted_at IS NULL
               WHERE af.album_id=?""",
            (album_id,),
        ).fetchone()
