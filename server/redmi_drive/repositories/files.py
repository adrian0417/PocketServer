from __future__ import annotations

import uuid
from pathlib import Path

from ..validation import now_ts
from .base import BaseRepository


class FileRepository(BaseRepository):
    table = "files"

    def create(self, conn, *, name, folder, folder_id, mime, size, sha256, object_path,
               thumb_path=None, preview_path=None, status="stored", taken_at=None,
               taken_source=None, device_id=None, motion=None):
        # motion: tupla (is_motion, offset, length, duration_ms) de
        # motion.motion_values; None = sin revisar (backfill).
        file_id = str(uuid.uuid4())
        ts = now_ts()
        conn.execute(
            """INSERT INTO files(id,name,folder,folder_id,mime,size,sha256,object_path,
                   thumb_path,preview_path,status,created_at,updated_at,taken_at,taken_source,device_id,
                   is_motion,motion_offset,motion_length,motion_duration_ms)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            (file_id, name, folder, folder_id, mime, size, sha256, str(object_path),
             str(thumb_path) if thumb_path else None,
             str(preview_path) if preview_path else None, status, ts, ts, taken_at,
             taken_source if taken_at is not None else None, device_id,
             *(motion if motion is not None else (None, None, None, None))),
        )
        return self.get(conn, file_id)

    def find_live_by_sha(self, conn, sha256: str):
        return conn.execute(
            "SELECT * FROM files WHERE sha256=? AND deleted_at IS NULL LIMIT 1", (sha256,)
        ).fetchone()

    def list_live_by_sha(self, conn, sha256: str):
        return conn.execute(
            "SELECT * FROM files WHERE sha256=? AND deleted_at IS NULL", (sha256,)
        ).fetchall()

    def list_by_sha(self, conn, sha256: str):
        """Todas las filas (vivas y papelera) de un contenido."""
        return conn.execute(
            "SELECT * FROM files WHERE sha256=? ORDER BY id", (sha256,)
        ).fetchall()

    def update_taken_at(self, conn, file_id: str, taken_at, taken_source,
                        ts: int) -> int:
        return conn.execute(
            "UPDATE files SET taken_at=?, taken_source=?, updated_at=? WHERE id=?",
            (taken_at, taken_source, ts, file_id),
        ).rowcount

    def list_files(self, conn, *, where: list[str], params: list, limit: int, offset: int):
        sql = f"""
            SELECT * FROM files
            WHERE {' AND '.join(where) if where else '1=1'}
            ORDER BY created_at DESC, id DESC
            LIMIT ? OFFSET ?
        """
        return conn.execute(sql, [*params, limit, offset]).fetchall()

    def list_timeline(self, conn, *, where: list[str], params: list,
                      limit: int, album_id: str | None = None):
        """Archivos vivos por timeline_at DESC, id DESC (timeline
        global o de un álbum). ``where``/``params`` vienen de
        validation.timeline_query_filters (alias ``f.``)."""
        join = ""
        join_params: list = []
        if album_id is not None:
            join = " JOIN album_files af ON af.file_id=f.id AND af.album_id=?"
            join_params = [album_id]
        sql = f"""
            SELECT f.* FROM files f{join}
            WHERE {' AND '.join(where) if where else '1=1'}
            ORDER BY COALESCE(f.taken_at, f.created_at) DESC, f.id DESC
            LIMIT ?
        """
        return conn.execute(sql, [*join_params, *params, limit]).fetchall()

    def timeline_index(self, conn, *, where: list[str], params: list,
                       tz_offset_seconds: int = 0):
        """Secciones mes/año de la timeline completa (1.28.0).

        Una sola agregación GROUP BY sobre los mismos
        ``where``/``params`` de timeline_query_filters (alias ``f.``):
        sin paginar y sin traer filas, el scrubber conoce todo el
        rango (también meses antiguos nunca cargados) con una
        respuesta de una fila por mes. ``year``/``month`` (1-12) se
        calculan en UTC desplazado ``tz_offset_seconds`` (offset fijo
        del cliente; sin DST, ver FileService.timeline_index).
        min_at/max_at son timeline_at reales (sin desplazar), en el
        mismo orden descendente que list_timeline."""
        timeline_at = "COALESCE(f.taken_at, f.created_at)"
        shifted = f"({timeline_at} + ?)"
        sql = f"""
            SELECT CAST(strftime('%Y', {shifted}, 'unixepoch')
                        AS INTEGER) AS year,
                   CAST(strftime('%m', {shifted}, 'unixepoch')
                        AS INTEGER) AS month,
                   COUNT(*) AS count,
                   MIN({timeline_at}) AS min_at,
                   MAX({timeline_at}) AS max_at
            FROM files f
            WHERE {' AND '.join(where) if where else '1=1'}
            GROUP BY year, month
            ORDER BY year DESC, month DESC
        """
        return conn.execute(
            sql, [tz_offset_seconds, tz_offset_seconds, *params]
        ).fetchall()

    def list_album_files(self, conn, *, album_id: str, sort_order: str,
                         where: list[str], params: list, limit: int,
                         cursor_key: list | None = None):
        """Archivos vivos de un álbum en su orden (1.13.0).

        ``where``/``params`` vienen de timeline_query_filters sin
        cursor (alias ``f.``); el cursor propio depende del orden y
        ya viene decodificado/validado. Devuelve también
        album_position/album_added_at para construir el siguiente
        cursor manual. Una sola consulta, sin N+1."""
        from .albums import album_file_order

        conditions = list(where)
        values = list(params)
        if cursor_key is not None:
            if sort_order == "name":
                name, file_id = cursor_key
                conditions.append(
                    "(lower(f.name) > lower(?) OR "
                    "(lower(f.name) = lower(?) AND f.id > ?))")
                values.extend([name, name, file_id])
            elif sort_order == "manual":
                position, added_at, file_id = cursor_key
                is_null = 1 if position is None else 0
                conditions.append(
                    "((af.position IS NULL) > ? OR "
                    "((af.position IS NULL) = ? AND ? = 0 AND "
                    "af.position > ?) OR "
                    "((af.position IS NULL) = ? AND "
                    "(? = 1 OR af.position = ?) AND "
                    "af.added_at > ?) OR "
                    "((af.position IS NULL) = ? AND "
                    "(? = 1 OR af.position = ?) AND "
                    "af.added_at = ? AND f.id > ?))")
                values.extend([
                    is_null, is_null, is_null, position,
                    is_null, is_null, position, added_at,
                    is_null, is_null, position, added_at, file_id,
                ])
            elif sort_order == "chronological":
                timeline_at, file_id = cursor_key
                conditions.append(
                    "(COALESCE(f.taken_at, f.created_at) > ? OR "
                    "(COALESCE(f.taken_at, f.created_at) = ? AND "
                    "f.id > ?))")
                values.extend([timeline_at, timeline_at, file_id])
            else:  # reverse_chronological (defecto histórico)
                timeline_at, file_id = cursor_key
                conditions.append(
                    "(COALESCE(f.taken_at, f.created_at) < ? OR "
                    "(COALESCE(f.taken_at, f.created_at) = ? AND "
                    "f.id < ?))")
                values.extend([timeline_at, timeline_at, file_id])
        sql = f"""
            SELECT f.*, af.position AS album_position,
                   af.added_at AS album_added_at
            FROM files f
            JOIN album_files af ON af.file_id=f.id AND af.album_id=?
            WHERE {' AND '.join(conditions) if conditions else '1=1'}
            ORDER BY {album_file_order(sort_order)}
            LIMIT ?
        """
        return conn.execute(sql, [album_id, *values, limit]).fetchall()

    def list_live_hashes(self, conn, *, after_sha256: str | None,
                         limit: int):
        """Una fila por sha256 VIVO (deleted_at IS NULL), orden sha256
        ASC y cursor ``sha256 > after``: paginación estable sin
        duplicados aunque haya copias deduplicadas del mismo contenido.

        Agregados entre copias vivas del hash: favorite = alguna copia
        favorita, taken_at = máximo no nulo, size = mínimo (max_size
        permite detectar tamaños incoherentes entre copias).
        backup_item_confirmed: alguna fila (viva o en papelera) con
        este sha256 está en backup_items de un backup con
        confirmed_at no nulo, es decir, el hash viajó en un paquete
        confirmado aunque la copia viva actual se subiera después.
        Sin nombres ni rutas: solo lo que el cliente necesita para
        decidir si puede liberar espacio local."""
        return conn.execute(
            """SELECT f.sha256 AS sha256,
                      MIN(f.size) AS size,
                      MAX(f.size) AS max_size,
                      MAX(COALESCE(f.favorite, 0)) AS favorite,
                      MAX(f.taken_at) AS taken_at,
                      MAX(CASE WHEN f.backed_up_at IS NOT NULL
                               THEN 1 ELSE 0 END) AS backed_up_marked,
                      EXISTS(
                          SELECT 1
                          FROM backup_items bi
                          JOIN backups b ON b.id = bi.backup_id
                          JOIN files bf ON bf.id = bi.file_id
                          WHERE b.confirmed_at IS NOT NULL
                            AND bf.sha256 = f.sha256
                      ) AS backup_item_confirmed
               FROM files f
               WHERE f.deleted_at IS NULL
                 AND (? IS NULL OR f.sha256 > ?)
               GROUP BY f.sha256
               ORDER BY f.sha256 ASC
               LIMIT ?""",
            (after_sha256, after_sha256, limit),
        ).fetchall()

    def live_object_paths(self, conn, sha256s):
        """Rutas de objeto distintas referenciadas por filas vivas de
        estos hashes (verificación física de una página, sin N+1).
        Uso interno: las rutas nunca salen en la respuesta."""
        if not sha256s:
            return []
        return conn.execute(
            f"""SELECT DISTINCT sha256, object_path FROM files
                WHERE deleted_at IS NULL
                  AND sha256 IN ({self.placeholders(sha256s)})""",
            list(sha256s),
        ).fetchall()

    def live_ids(self, conn, file_ids) -> set[str]:
        """Subconjunto de ``file_ids`` que existe y está vivo."""
        if not file_ids:
            return set()
        rows = conn.execute(
            f"""SELECT id FROM files
                WHERE deleted_at IS NULL
                  AND id IN ({self.placeholders(file_ids)})""",
            list(file_ids),
        ).fetchall()
        return {r["id"] for r in rows}

    # -- Acciones en bloque por ids (bulk-actions 1.10.0) ---------------
    # Solo vivos: la papelera nunca se toca desde bulk-actions.
    def bulk_set_favorite(self, conn, file_ids, favorite: bool, ts: int) -> int:
        if not file_ids:
            return 0
        return conn.execute(
            f"""UPDATE files SET favorite=?, updated_at=?
                WHERE deleted_at IS NULL
                  AND id IN ({self.placeholders(file_ids)})""",
            [1 if favorite else 0, ts, *file_ids],
        ).rowcount

    def bulk_move(self, conn, file_ids, folder_id, folder: str, ts: int) -> int:
        if not file_ids:
            return 0
        return conn.execute(
            f"""UPDATE files SET folder_id=?, folder=?, updated_at=?
                WHERE deleted_at IS NULL
                  AND id IN ({self.placeholders(file_ids)})""",
            [folder_id, folder, ts, *file_ids],
        ).rowcount

    def bulk_trash_ids(self, conn, file_ids, ts: int) -> int:
        if not file_ids:
            return 0
        return conn.execute(
            f"""UPDATE files SET deleted_at=?, updated_at=?
                WHERE deleted_at IS NULL
                  AND id IN ({self.placeholders(file_ids)})""",
            [ts, ts, *file_ids],
        ).rowcount

    def count_references(self, conn, *, sha256: str, object_path: str, exclude_id: str) -> int:
        return conn.execute(
            """SELECT COUNT(*) c FROM files
               WHERE id<>? AND (sha256=? OR object_path=?)""",
            (exclude_id, sha256, object_path),
        ).fetchone()["c"]

    def count_path_references(self, conn, column: str, path: str | None, exclude_id: str) -> int:
        if not path:
            return 0
        assert column in {"thumb_path", "preview_path", "object_path"}
        return conn.execute(
            f"SELECT COUNT(*) c FROM files WHERE id<>? AND {column}=?", (exclude_id, path)
        ).fetchone()["c"]

    def count_derivative_path_references(self, conn, path: str | None,
                                         exclude_id: str | None = None) -> int:
        """References to a derivative path from any row (live or trashed)
        in either derivative column; 0 means the file is an orphan."""
        if not path:
            return 0
        return conn.execute(
            """SELECT COUNT(*) c FROM files
               WHERE (thumb_path=? OR preview_path=?)
                 AND (? IS NULL OR id<>?)""",
            (path, path, exclude_id, exclude_id),
        ).fetchone()["c"]

    def count_any_path_references(self, conn, path: str | None,
                                  exclude_id: str | None = None) -> int:
        """Rows referencing ``path`` as object OR derivative (any column).

        Physical deletion must respect every column: a path shared
        between one row's object and another row's derivative (or
        between thumb and preview) is still in use."""
        if not path:
            return 0
        return conn.execute(
            """SELECT COUNT(*) c FROM files
               WHERE (object_path=? OR thumb_path=? OR preview_path=?)
                 AND (? IS NULL OR id<>?)""",
            (path, path, path, exclude_id, exclude_id),
        ).fetchone()["c"]

    # -- Bulk trash/restore/purge + trash summary (server 1.8.0) -------
    def aggregate_by_trash_state(self, conn, *, trashed: bool):
        """Count/logical bytes/age bounds for live or trashed rows."""
        condition = "deleted_at IS NOT NULL" if trashed else "deleted_at IS NULL"
        return conn.execute(
            f"""SELECT COUNT(*) AS files,
                       COALESCE(SUM(size),0) AS logical_bytes,
                       MIN(deleted_at) AS oldest_deleted_at,
                       MAX(deleted_at) AS newest_deleted_at
                FROM files WHERE {condition}"""
        ).fetchone()

    def trash_only_physical_bytes(self, conn) -> int:
        """Object bytes whose SHA exists only in the trash (distinct
        SHA, so dedup copies count once). This is what emptying the
        trash would free in objects, derivatives aside; objects also
        referenced by a live row are excluded."""
        return conn.execute(
            """SELECT COALESCE(SUM(size),0) AS bytes FROM (
                   SELECT sha256, MAX(size) AS size FROM files
                   WHERE deleted_at IS NOT NULL
                     AND sha256 NOT IN (SELECT sha256 FROM files
                                        WHERE deleted_at IS NULL)
                   GROUP BY sha256)"""
        ).fetchone()["bytes"]

    def list_trashed(self, conn):
        return conn.execute(
            "SELECT * FROM files WHERE deleted_at IS NOT NULL"
        ).fetchall()

    def list_live_references(self, conn):
        """SHA + every physical path still referenced by a live row."""
        return conn.execute(
            """SELECT sha256, object_path, thumb_path, preview_path
               FROM files WHERE deleted_at IS NULL"""
        ).fetchall()

    def trash_all_live(self, conn, ts: int) -> int:
        """Move every live row to the trash. Rows already trashed keep
        their original ``deleted_at`` (age is not reset)."""
        cursor = conn.execute(
            """UPDATE files SET deleted_at=?, updated_at=?
               WHERE deleted_at IS NULL""",
            (ts, ts),
        )
        return cursor.rowcount

    def restore_all_trashed(self, conn, ts: int) -> int:
        cursor = conn.execute(
            """UPDATE files SET deleted_at=NULL, updated_at=?
               WHERE deleted_at IS NOT NULL""",
            (ts,),
        )
        return cursor.rowcount

    def delete_all_trashed(self, conn) -> int:
        """Delete every trashed record. Backup packages, folders and
        devices are never touched; only backup_items links to the
        purged rows go away and uploads lose their file_id pointer
        (same semantics as the individual purge)."""
        if self.table_exists(conn, "shares"):
            conn.execute(
                """UPDATE shares SET revoked_at=COALESCE(revoked_at, ?)
                   WHERE target_type='file' AND target_id IN
                       (SELECT id FROM files WHERE deleted_at IS NOT NULL)""",
                (now_ts(),),
            )
        conn.execute(
            """DELETE FROM backup_items WHERE file_id IN
                   (SELECT id FROM files WHERE deleted_at IS NOT NULL)"""
        )
        # Relaciones de álbum de los purgados, explícito: un snapshot
        # restaurado puede no traer FKs/CASCADE (y puede no traer la
        # tabla si es anterior a v4).
        if self.table_exists(conn, "album_files"):
            conn.execute(
                """DELETE FROM album_files WHERE file_id IN
                       (SELECT id FROM files WHERE deleted_at IS NOT NULL)"""
            )
        if self.table_exists(conn, "file_versions"):
            conn.execute(
                """DELETE FROM file_versions WHERE file_id IN
                       (SELECT id FROM files
                         WHERE deleted_at IS NOT NULL)""")
        if self.table_exists(conn, "taggings"):
            conn.execute(
                """DELETE FROM taggings WHERE target_type='file'
                       AND target_id IN
                       (SELECT id FROM files
                         WHERE deleted_at IS NOT NULL)""")
            conn.execute(
                "DELETE FROM tags WHERE id NOT IN "
                "(SELECT tag_id FROM taggings)")
        if self.table_exists(conn, "comments"):
            conn.execute(
                """DELETE FROM comments WHERE target_type='file'
                       AND target_id IN
                       (SELECT id FROM files
                         WHERE deleted_at IS NOT NULL)""")
        conn.execute(
            """UPDATE uploads SET file_id=NULL WHERE file_id IN
                   (SELECT id FROM files WHERE deleted_at IS NOT NULL)"""
        )
        cursor = conn.execute(
            "DELETE FROM files WHERE deleted_at IS NOT NULL"
        )
        return cursor.rowcount
