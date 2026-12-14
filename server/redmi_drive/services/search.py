from __future__ import annotations

import base64
import hashlib
import json

from ..analysis import ALGO_VERSIONS, fold, fts_match_query
from ..db import Database
from ..errors import ValidationError
from ..http.serializers import file_to_dict
from ..motion import is_motion_search_term
from ..validation import file_type_condition, parse_bool, parse_int

"""Búsqueda avanzada + ordenación (servidor 1.14.0).

Una sola consulta con EXISTS para álbum (sin duplicados ni N+1),
índices de schema v8 y cursor opaco ligado a orden/dirección/filtros:
un cursor de otra búsqueda u orden se rechaza con 400 en vez de
paginar mal en silencio.
"""

SORTS = ("name", "taken", "uploaded", "size")
DIRECTIONS = ("asc", "desc")

# Expresión de clave por orden. taken = fecha original efectiva
# (captura si existe, si no subida), coherente con la timeline.
_SORT_EXPR = {
    "name": "lower(f.name)",
    "taken": "COALESCE(f.taken_at, f.created_at)",
    "uploaded": "f.created_at",
    "size": "f.size",
}

_CURSOR_TAG = "search-v1"


def _first(query: dict, key: str):
    values = query.get(key)
    return values[0] if values else None


def _escape_like(text: str) -> str:
    return (text.replace("\\", "\\\\").replace("%", "\\%")
            .replace("_", "\\_"))


def parse_sort(query: dict, *, default_sort="uploaded",
               default_direction="desc") -> tuple[str, str]:
    sort = (_first(query, "sort") or default_sort).strip().lower()
    direction = (_first(query, "direction")
                 or default_direction).strip().lower()
    if sort not in SORTS:
        raise ValidationError(
            "sort no válido (name|taken|uploaded|size)",
            code="invalid_sort")
    if direction not in DIRECTIONS:
        raise ValidationError("direction no válido (asc|desc)",
                              code="invalid_direction")
    return sort, direction


def _filter_hash(parts: list) -> str:
    raw = json.dumps(parts, ensure_ascii=False,
                     separators=(",", ":")).encode()
    return hashlib.sha256(raw).hexdigest()[:16]


def encode_search_cursor(sort: str, direction: str, key, item_id: str,
                         filter_hash: str) -> str:
    raw = json.dumps([_CURSOR_TAG, sort, direction, key, item_id,
                      filter_hash], ensure_ascii=False,
                     separators=(",", ":")).encode()
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


def decode_search_cursor(cursor: str, sort: str, direction: str,
                         filter_hash: str):
    try:
        if not isinstance(cursor, str) or not cursor or len(cursor) > 2048:
            raise ValueError
        padded = cursor + "=" * (-len(cursor) % 4)
        payload = json.loads(base64.urlsafe_b64decode(padded))
        if (not isinstance(payload, list) or len(payload) != 6
                or payload[0] != _CURSOR_TAG or payload[1] != sort
                or payload[2] != direction
                or payload[5] != filter_hash
                or not isinstance(payload[4], str)):
            raise ValueError
        key = payload[3]
        if sort == "name":
            if not isinstance(key, str):
                raise ValueError
        elif not isinstance(key, int) or isinstance(key, bool):
            raise ValueError
        return key, payload[4]
    except Exception:
        raise ValidationError("Cursor no válido", code="invalid_cursor")


def _sort_key(row, sort: str):
    if sort == "name":
        return (row["name"] or "").lower()
    if sort == "taken":
        taken = row["taken_at"]
        return int(taken if taken is not None else row["created_at"])
    if sort == "size":
        return int(row["size"])
    return int(row["created_at"])


def _cursor_condition(sort: str, direction: str, key, item_id: str):
    expr = _SORT_EXPR[sort]
    op = ">" if direction == "asc" else "<"
    return (f"({expr} {op} ? OR ({expr} = ? AND f.id {op} ?))",
            [key, key, item_id])


def _order_by(sort: str, direction: str) -> str:
    sql_dir = "ASC" if direction == "asc" else "DESC"
    return f"{_SORT_EXPR[sort]} {sql_dir}, f.id {sql_dir}"


def _parse_epoch(query, key):
    raw = _first(query, key)
    if raw is None or raw == "":
        return None
    return parse_int(raw, 0, minimum=0, maximum=4102444800, field=key)


def _parse_size(query, key):
    raw = _first(query, key)
    if raw is None or raw == "":
        return None
    return parse_int(raw, 0, minimum=0, field=key)


class SearchService:
    """GET /api/search con filtros combinables (AND).

    q (nombre/carpeta, LIKE escapado), type, favorite, folder_id
    (root|id), album_id, taken_from/taken_to (fecha original
    efectiva), uploaded_from/uploaded_to, min_size/max_size,
    trashed (false por defecto), sort/direction, limit/cursor.
    Rangos inclusivos; desde>hasta es 400, no vacío silencioso.
    """

    def __init__(self, db: Database):
        self.db = db

    def search(self, query: dict) -> dict:
        limit = parse_int(_first(query, "limit"), 60, minimum=1,
                          maximum=200, field="limit")
        sort, direction = parse_sort(query)
        where: list[str] = []
        params: list = []
        signature: list = []

        trashed = parse_bool(_first(query, "trashed"), False)
        if trashed is False:
            where.append("f.deleted_at IS NULL")
            signature.append(["trashed", False])
        elif trashed is True:
            where.append("f.deleted_at IS NOT NULL")
            signature.append(["trashed", True])

        q = (_first(query, "q") or "").strip()
        fts_query = None
        if q:
            if len(q) > 200:
                raise ValidationError("q demasiado larga",
                                      code="invalid_query")
            # 1.19.0: q también busca en texto OCR (FTS5 si existe,
            # LIKE de reserva) y en etiquetas automáticas sugeridas/
            # aceptadas (nunca rechazadas). Todo local, sin nube.
            needle = f"%{_escape_like(q.lower())}%"
            clauses = [
                "lower(f.name) LIKE ? ESCAPE '\\'",
                "lower(f.folder) LIKE ? ESCAPE '\\'",
                # IN (subconsulta) y no EXISTS correlacionado: a 50k
                # el EXISTS por fila disparaba la búsqueda (bench C1:
                # OCR 24 s); SQLite materializa el conjunto una vez.
                "f.id IN (SELECT g.target_id FROM taggings g "
                "JOIN tags t ON t.id=g.tag_id "
                "WHERE g.target_type='file' "
                "AND lower(t.name) LIKE ? ESCAPE '\\')",
                "f.sha256 IN (SELECT al.sha256 FROM auto_labels al "
                "WHERE al.status IN ('suggested','accepted') "
                "AND lower(al.label) LIKE ? ESCAPE '\\')",
            ]
            params.extend([needle, needle, needle, needle])
            if is_motion_search_term(q):
                # «motion» / «foto en movimiento»: también las fotos
                # en movimiento aunque el nombre no lo diga.
                clauses.append("COALESCE(f.is_motion,0)=1")
            with self.db.connect() as probe:
                fts_available = self.db.fts_available(probe)
            fts_query = fts_match_query(q) if fts_available else None
            if fts_query:
                clauses.append(
                    "f.sha256 IN (SELECT sha256 FROM analysis_fts "
                    "WHERE kind='ocr' AND analysis_fts MATCH ?)")
                params.append(fts_query)
            else:
                clauses.append(
                    "f.sha256 IN (SELECT ar.sha256 "
                    "FROM analysis_results ar "
                    "WHERE ar.kind='ocr' AND ar.algo_version=? "
                    "AND ar.status='done' "
                    "AND lower(ar.body) LIKE ? ESCAPE '\\')")
                params.extend([ALGO_VERSIONS["ocr"],
                               f"%{_escape_like(fold(q))}%"])
            where.append("(" + " OR ".join(clauses) + ")")
            signature.append(["q", q.lower()])

        file_type = (_first(query, "type") or "").strip().lower()
        if file_type:
            where.append(file_type_condition(file_type, "f."))
            signature.append(["type", file_type])

        favorite = parse_bool(_first(query, "favorite"), None)
        if favorite is not None and favorite != "all":
            where.append("f.favorite=?")
            params.append(1 if favorite else 0)
            signature.append(["favorite", bool(favorite)])

        motion = parse_bool(_first(query, "motion"), None)
        if motion is not None and motion != "all":
            where.append("COALESCE(f.is_motion,0)=?")
            params.append(1 if motion else 0)
            signature.append(["motion", bool(motion)])

        folder_id = _first(query, "folder_id")
        if folder_id is not None and folder_id != "":
            if folder_id == "root":
                where.append("f.folder_id IS NULL")
            else:
                where.append("f.folder_id=?")
                params.append(folder_id)
            signature.append(["folder_id", folder_id])

        tag = (_first(query, "tag") or "").strip()
        if tag:
            if len(tag) > 40:
                raise ValidationError("tag demasiado larga",
                                      code="invalid_tag")
            where.append(
                "EXISTS (SELECT 1 FROM taggings g JOIN tags t "
                "ON t.id=g.tag_id WHERE g.target_type='file' "
                "AND g.target_id=f.id AND lower(t.name)=lower(?))")
            params.append(tag.lstrip("#"))
            signature.append(["tag", tag.lstrip("#").lower()])

        album_id = _first(query, "album_id")
        if album_id:
            where.append(
                "EXISTS (SELECT 1 FROM album_files af "
                "WHERE af.file_id=f.id AND af.album_id=?)")
            params.append(album_id)
            signature.append(["album_id", album_id])

        for key, expr, op in (
                ("taken_from", "COALESCE(f.taken_at,f.created_at)", ">="),
                ("taken_to", "COALESCE(f.taken_at,f.created_at)", "<="),
                ("uploaded_from", "f.created_at", ">="),
                ("uploaded_to", "f.created_at", "<=")):
            value = _parse_epoch(query, key)
            if value is not None:
                where.append(f"{expr}{op}?")
                params.append(value)
                signature.append([key, value])
        for low, high in (("taken_from", "taken_to"),
                          ("uploaded_from", "uploaded_to")):
            lo, hi = _parse_epoch(query, low), _parse_epoch(query, high)
            if lo is not None and hi is not None and lo > hi:
                raise ValidationError(
                    f"{low} es posterior a {high}", code="invalid_range")

        min_size = _parse_size(query, "min_size")
        max_size = _parse_size(query, "max_size")
        if min_size is not None and max_size is not None \
                and min_size > max_size:
            raise ValidationError("min_size supera a max_size",
                                  code="invalid_range")
        if min_size is not None:
            where.append("f.size>=?")
            params.append(min_size)
            signature.append(["min_size", min_size])
        if max_size is not None:
            where.append("f.size<=?")
            params.append(max_size)
            signature.append(["max_size", max_size])

        filter_hash = _filter_hash(signature)
        cursor = _first(query, "cursor")
        if cursor:
            key, item_id = decode_search_cursor(
                cursor, sort, direction, filter_hash)
            condition, values = _cursor_condition(
                sort, direction, key, item_id)
            where.append(condition)
            params.extend(values)

        sql = f"""SELECT f.* FROM files f
                  WHERE {' AND '.join(where) if where else '1=1'}
                  ORDER BY {_order_by(sort, direction)}
                  LIMIT ?"""
        with self.db.connect() as conn:
            rows = conn.execute(sql, [*params, limit + 1]).fetchall()
            total = None
            if not cursor:
                count_sql = f"""SELECT COUNT(*) c FROM files f
                                WHERE {' AND '.join(where) if where else '1=1'}"""
                # Sin cursor, where no lleva condición de cursor.
                total = conn.execute(count_sql, params).fetchone()["c"]
        page = rows[:limit]
        files = [file_to_dict(r) for r in page]
        if q and page:
            self._annotate_matches(files, page, q, fts_query)
        return {
            "files": files,
            "next_cursor": (
                encode_search_cursor(
                    sort, direction, _sort_key(page[-1], sort),
                    page[-1]["id"], filter_hash)
                if len(rows) > limit and page else None),
            "total": total,
            "sort": sort,
            "direction": direction,
        }

    def _annotate_matches(self, files, page, q, fts_query) -> None:
        """Snippet OCR + etiquetas que casaron, solo para la página."""
        shas = sorted({r["sha256"] for r in page})
        if not shas:
            return
        placeholders = ",".join("?" for _ in shas)
        snippets: dict[str, str] = {}
        labels: dict[str, list] = {}
        with self.db.connect() as conn:
            if fts_query:
                try:
                    for row in conn.execute(
                            f"""SELECT sha256,
                                       snippet(analysis_fts, 2, '', '',
                                               '…', 12) AS snip
                                  FROM analysis_fts
                                 WHERE kind='ocr'
                                   AND analysis_fts MATCH ?
                                   AND sha256 IN ({placeholders})""",
                            [fts_query, *shas]):
                        snippets[row["sha256"]] = row["snip"]
                except Exception:
                    snippets = {}
            if not snippets:
                needle = fold(q)
                for row in conn.execute(
                        f"""SELECT sha256, body FROM analysis_results
                             WHERE kind='ocr' AND algo_version=?
                               AND status='done'
                               AND sha256 IN ({placeholders})""",
                        [ALGO_VERSIONS["ocr"], *shas]):
                    body = row["body"] or ""
                    pos = fold(body).find(needle)
                    if pos >= 0:
                        start = max(0, pos - 40)
                        snippets[row["sha256"]] = (
                            ("…" if start else "")
                            + body[start:pos + len(q) + 40].replace(
                                "\n", " ")
                            + "…")
            for row in conn.execute(
                    f"""SELECT sha256, label FROM auto_labels
                         WHERE status IN ('suggested','accepted')
                           AND sha256 IN ({placeholders})
                         ORDER BY confidence DESC""", shas):
                labels.setdefault(row["sha256"], []).append(row["label"])
        for entry, row in zip(files, page):
            matched = []
            if row["sha256"] in snippets:
                entry["ocr_snippet"] = snippets[row["sha256"]]
                matched.append("ocr")
            if labels.get(row["sha256"]):
                entry["auto_labels"] = labels[row["sha256"]][:5]
                if fold(q) in " ".join(labels[row["sha256"]]):
                    matched.append("auto_label")
            if matched:
                entry["matched_in"] = matched
