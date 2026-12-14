from __future__ import annotations

import uuid

from ..validation import now_ts, sanitize_album_theme
from .base import BaseRepository

# Agregados de álbum en una sola consulta (sin N+1): conteo/tamaño/
# latest solo de archivos vivos; portada automática = vivo más
# reciente por timeline_at con thumb/preview si existe, si no el vivo
# más reciente. La elegida (1.13.0) solo manda si sigue siendo
# miembro vivo; si no, el serializador cae a la automática
# (``chosen_cover_is_live``). Requiere schema v7 (migración al
# arrancar); ``cover_file_id`` efectivo lo calcula el serializador.
_ALBUM_AGGREGATES = """
    SELECT a.*,
      COUNT(f.id) AS file_count,
      COALESCE(SUM(f.size), 0) AS total_size,
      MAX(COALESCE(f.taken_at, f.created_at)) AS latest_at,
      (SELECT f2.id FROM album_files af2
         JOIN files f2 ON f2.id = af2.file_id
        WHERE af2.album_id = a.id AND f2.deleted_at IS NULL
        ORDER BY (f2.thumb_path IS NOT NULL OR f2.preview_path IS NOT NULL) DESC,
                 COALESCE(f2.taken_at, f2.created_at) DESC, f2.id DESC
        LIMIT 1) AS auto_cover_file_id,
      EXISTS(
        SELECT 1 FROM album_files af3
          JOIN files f3 ON f3.id = af3.file_id
         WHERE af3.album_id = a.id
           AND af3.file_id = a.chosen_cover_file_id
           AND f3.deleted_at IS NULL
      ) AS chosen_cover_is_live
    FROM albums a
    LEFT JOIN album_files af ON af.album_id = a.id
    LEFT JOIN files f ON f.id = af.file_id AND f.deleted_at IS NULL
"""

# Orden SQL de archivos de un álbum según su sort_order. Compartido
# por listado, manifest y ZIP de compartir para que todos vean el
# mismo orden; los alias son internos fijos (nunca del cliente).
def album_file_order(sort_order: str, file_alias: str = "f",
                     rel_alias: str = "af") -> str:
    assert file_alias in ("f", "fi") and rel_alias == "af"
    f, af = file_alias, rel_alias
    orders = {
        "chronological":
            f"COALESCE({f}.taken_at, {f}.created_at) ASC, {f}.id ASC",
        "reverse_chronological":
            f"COALESCE({f}.taken_at, {f}.created_at) DESC, {f}.id DESC",
        "name": f"lower({f}.name) ASC, {f}.id ASC",
        "manual":
            f"({af}.position IS NULL) ASC, {af}.position ASC, "
            f"{af}.added_at ASC, {f}.id ASC",
    }
    return orders.get(sort_order, orders["reverse_chronological"])


class AlbumRepository(BaseRepository):
    """SQL de álbumes y sus relaciones. Un álbum es una colección
    lógica: borrarlo jamás toca archivos ni objetos."""

    table = "albums"

    def list_with_aggregates(self, conn):
        return conn.execute(
            _ALBUM_AGGREGATES
            + " GROUP BY a.id ORDER BY a.updated_at DESC, lower(a.name), a.id"
        ).fetchall()

    def get_with_aggregates(self, conn, album_id: str):
        return conn.execute(
            _ALBUM_AGGREGATES + " WHERE a.id=? GROUP BY a.id", (album_id,)
        ).fetchone()

    def get_by_name_ci(self, conn, name: str, *, exclude_id: str | None = None):
        return conn.execute(
            """SELECT * FROM albums WHERE lower(name)=lower(?)
                 AND (? IS NULL OR id<>?)""",
            (name, exclude_id, exclude_id),
        ).fetchone()

    def create(self, conn, name: str, theme: dict | None = None):
        theme = sanitize_album_theme(theme or {})
        album_id = str(uuid.uuid4())
        ts = now_ts()
        conn.execute(
            """INSERT INTO albums(id,name,created_at,updated_at,template,
                   description,accent,cover_mode,chosen_cover_file_id,
                   sort_order)
               VALUES(?,?,?,?,?,?,?,?,?,?)""",
            (album_id, name, ts, ts, theme["template"],
             theme["description"], theme["accent"], theme["cover_mode"],
             theme["chosen_cover_file_id"], theme["sort_order"]),
        )
        return self.get_with_aggregates(conn, album_id)

    def rename(self, conn, album_id: str, name: str, ts: int) -> int:
        return conn.execute(
            "UPDATE albums SET name=?, updated_at=? WHERE id=?",
            (name, ts, album_id),
        ).rowcount

    # Columnas actualizables vía PATCH (lista blanca; nunca SQL libre).
    _UPDATABLE = ("name", "template", "description", "accent",
                  "cover_mode", "chosen_cover_file_id", "sort_order")

    def update(self, conn, album_id: str, fields: dict, ts: int) -> int:
        assignments = [f"{key}=?" for key in self._UPDATABLE
                       if key in fields]
        if not assignments:
            return 0
        params = [fields[key] for key in self._UPDATABLE if key in fields]
        return conn.execute(
            f"UPDATE albums SET {', '.join(assignments)}, updated_at=? "
            "WHERE id=?",
            [*params, ts, album_id],
        ).rowcount

    def is_live_member(self, conn, album_id: str, file_id: str) -> bool:
        """Portada elegida válida: miembro del álbum y vivo."""
        return conn.execute(
            """SELECT 1 FROM album_files af
                 JOIN files f ON f.id = af.file_id
                WHERE af.album_id=? AND af.file_id=?
                  AND f.deleted_at IS NULL""",
            (album_id, file_id),
        ).fetchone() is not None

    def relation_ids(self, conn, album_id: str) -> list[str]:
        """Ids relacionados en orden manual actual (con papelera)."""
        return [r["file_id"] for r in conn.execute(
            """SELECT file_id FROM album_files WHERE album_id=?
               ORDER BY (position IS NULL) ASC, position ASC,
                        added_at ASC, file_id ASC""",
            (album_id,),
        ).fetchall()]

    def set_manual_order(self, conn, album_id: str,
                         ordered_file_ids: list[str]) -> int:
        """Reordena: listados primero, el resto conserva su orden.

        El llamante valida que todos los listados son relaciones.
        Asigna posiciones 0..n-1 a todas las relaciones en una sola
        transacción (la del llamante)."""
        current = self.relation_ids(conn, album_id)
        listed = [fid for fid in ordered_file_ids if fid in set(current)]
        rest = [fid for fid in current if fid not in set(listed)]
        conn.executemany(
            """UPDATE album_files SET position=?
               WHERE album_id=? AND file_id=?""",
            [(index, album_id, fid)
             for index, fid in enumerate([*listed, *rest])],
        )
        return len(listed)

    def touch(self, conn, album_id: str, ts: int) -> None:
        conn.execute(
            "UPDATE albums SET updated_at=? WHERE id=?", (ts, album_id))

    def delete(self, conn, album_id: str) -> int:
        """Borra álbum + relaciones; devuelve nº de relaciones (archivos
        que se conservan). Explícito, sin depender del CASCADE."""
        kept = self.count_relations(conn, album_id)
        conn.execute("DELETE FROM album_files WHERE album_id=?", (album_id,))
        conn.execute("DELETE FROM albums WHERE id=?", (album_id,))
        return kept

    def count_relations(self, conn, album_id: str) -> int:
        return conn.execute(
            "SELECT COUNT(*) c FROM album_files WHERE album_id=?",
            (album_id,),
        ).fetchone()["c"]

    def relation_file_ids(self, conn, album_id: str, file_ids) -> set[str]:
        if not file_ids:
            return set()
        rows = conn.execute(
            f"""SELECT file_id FROM album_files
                WHERE album_id=? AND file_id IN ({self.placeholders(file_ids)})""",
            [album_id, *file_ids],
        ).fetchall()
        return {r["file_id"] for r in rows}

    def add_relations(self, conn, album_id: str, file_ids, ts: int) -> int:
        # Posición manual al final, en orden de llegada: así el orden
        # manual es estable aunque se añada con otro orden activo.
        # Un snapshot sin columna position (pre-v7 sin migrar) cae al
        # INSERT clásico; la migración la añade al arrancar.
        columns = {r[1] for r in conn.execute(
            "PRAGMA table_info(album_files)")}
        if "position" not in columns:
            cursor = conn.executemany(
                """INSERT OR IGNORE INTO album_files(album_id,file_id,added_at)
                   VALUES(?,?,?)""",
                [(album_id, file_id, ts) for file_id in file_ids],
            )
            return cursor.rowcount if cursor.rowcount and cursor.rowcount > 0 else 0
        base = conn.execute(
            "SELECT COALESCE(MAX(position), -1) AS m FROM album_files "
            "WHERE album_id=?", (album_id,),
        ).fetchone()["m"]
        cursor = conn.executemany(
            """INSERT OR IGNORE INTO album_files(
                   album_id,file_id,added_at,position)
               VALUES(?,?,?,?)""",
            [(album_id, file_id, ts, base + 1 + index)
             for index, file_id in enumerate(file_ids)],
        )
        return cursor.rowcount if cursor.rowcount and cursor.rowcount > 0 else 0

    def remove_relations(self, conn, album_id: str, file_ids) -> int:
        if not file_ids:
            return 0
        return conn.execute(
            f"""DELETE FROM album_files
                WHERE album_id=? AND file_id IN ({self.placeholders(file_ids)})""",
            [album_id, *file_ids],
        ).rowcount

    def albums_for_file(self, conn, file_id: str):
        if not self.table_exists(conn, "album_files"):
            return []
        return conn.execute(
            """SELECT a.id, a.name FROM albums a
                 JOIN album_files af ON af.album_id = a.id
                WHERE af.file_id=?
                ORDER BY lower(a.name), a.id""",
            (file_id,),
        ).fetchall()

    def delete_relations_for_files(self, conn, file_ids) -> int:
        """Limpieza de purga: relaciones de archivos que desaparecen.
        Guardada por existencia de tabla (snapshot v3 sin álbumes)."""
        if not file_ids or not self.table_exists(conn, "album_files"):
            return 0
        return conn.execute(
            f"DELETE FROM album_files WHERE file_id IN ({self.placeholders(file_ids)})",
            list(file_ids),
        ).rowcount

    def delete_relations_for_trashed(self, conn) -> int:
        if not self.table_exists(conn, "album_files"):
            return 0
        return conn.execute(
            """DELETE FROM album_files WHERE file_id IN
                   (SELECT id FROM files WHERE deleted_at IS NOT NULL)"""
        ).rowcount

    def manifest_albums(self, conn) -> list[dict]:
        """Álbumes para el manifest de backup: tema + ids vivos.

        ``file_ids`` va en el orden efectivo del álbum (manual
        incluido); el snapshot del catálogo conserva además las
        posiciones exactas. Sin enlaces ni dispositivos: eso nunca
        viaja en un paquete."""
        if not self.table_exists(conn, "albums"):
            return []
        columns = {r[1] for r in conn.execute("PRAGMA table_info(albums)")}
        themed = "template" in columns
        albums = conn.execute(
            "SELECT * FROM albums ORDER BY created_at, id").fetchall()
        live: dict[str, list[str]] = {a["id"]: [] for a in albums}
        if albums and self.table_exists(conn, "album_files"):
            rel_columns = {r[1] for r in conn.execute(
                "PRAGMA table_info(album_files)")}
            # Una consulta por álbum (son pocos) para respetar el
            # orden propio de cada uno sin N+1 sobre archivos.
            for album in albums:
                theme = sanitize_album_theme(
                    dict(album) if themed else {})
                if "position" in rel_columns:
                    order = album_file_order(theme["sort_order"])
                else:
                    order = album_file_order("reverse_chronological")
                rows = conn.execute(
                    f"""SELECT af.file_id AS file_id
                          FROM album_files af
                          JOIN files f ON f.id = af.file_id
                         WHERE af.album_id=? AND f.deleted_at IS NULL
                         ORDER BY {order}""",
                    (album["id"],),
                ).fetchall()
                live[album["id"]] = [r["file_id"] for r in rows]
        result = []
        for album in albums:
            theme = sanitize_album_theme(dict(album) if themed else {})
            result.append({
                "id": album["id"], "name": album["name"],
                "template": theme["template"],
                "description": theme["description"],
                "accent": theme["accent"],
                "cover_mode": theme["cover_mode"],
                "chosen_cover_file_id": theme["chosen_cover_file_id"],
                "sort_order": theme["sort_order"],
                "file_ids": live[album["id"]],
            })
        return result
