from __future__ import annotations

import base64
import json
import re
from pathlib import Path

from .errors import ValidationError
from .motion import is_motion_search_term


def now_ts() -> int:
    import time
    return int(time.time())


def parse_scopes(value) -> list[str]:
    """Stored scopes are space/comma separated; the API exposes a list."""
    if isinstance(value, (list, tuple, set, frozenset)):
        return sorted(str(v) for v in value if str(v))
    return [part for part in str(value or "").replace(",", " ").split() if part]


def safe_logical_name(value, fallback: str = "archivo") -> str:
    value = str(value or "").replace("\\", "/").strip()
    # Sin caracteres de control (romperían cabeceras/logs); el nombre lógico
    # nunca se usa como ruta física, que va direccionada por SHA-256.
    value = "".join(ch for ch in value if ch >= " " and ch != "\x7f")
    name = Path(value).name.strip()
    if name in {".", ".."}:
        name = ""
    return name[:255] or fallback


_MIME_RE = re.compile(
    r"^[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*$"
)


def validate_mime(value, fallback: str = "application/octet-stream") -> str:
    """Normaliza un MIME declarado por el cliente.

    Acepta cualquier tipo bien formado (PDF, ZIP, vídeo, binarios…); quita
    parámetros (``text/plain; charset=utf-8`` -> ``text/plain``) y rechaza
    valores malformados con un error claro en vez de guardarlos tal cual.
    Vacío/ausente usa el fallback (adivinado por extensión o genérico).
    """
    mime = str(value or "").split(";", 1)[0].strip().lower()
    if not mime:
        return fallback
    if len(mime) > 127 or not _MIME_RE.match(mime):
        raise ValidationError(f"Tipo MIME no válido: {value!r}")
    return mime


def safe_folder_path(value) -> str:
    parts = []
    for part in str(value or "").replace("\\", "/").split("/"):
        part = part.strip()
        if part and part not in {".", ".."}:
            parts.append(part[:128])
    return "/".join(parts)[:512]


def safe_folder_name(value) -> str:
    name = str(value or "").replace("\\", "/").strip().strip("/")
    if not name or "/" in name or name in {".", ".."}:
        raise ValidationError("Nombre de carpeta no válido")
    return name[:128]


def parse_bool(value, default=None):
    if value is None:
        return default
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float)):
        return bool(value)
    text = str(value).strip().lower()
    if text in {"1", "true", "yes", "si", "sí"}:
        return True
    if text in {"0", "false", "no"}:
        return False
    if text == "all":
        return "all"
    raise ValidationError(f"Valor booleano no válido: {value}")


def parse_int(value, default: int, *, minimum=None, maximum=None, field="valor") -> int:
    try:
        result = int(value) if value is not None else default
    except (TypeError, ValueError):
        raise ValidationError(f"{field} debe ser un entero")
    if minimum is not None:
        result = max(minimum, result)
    if maximum is not None:
        result = min(maximum, result)
    return result


def encode_cursor(created_at: int, item_id: str) -> str:
    raw = json.dumps([created_at, item_id], separators=(",", ":")).encode()
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


def decode_cursor(cursor: str) -> tuple[int, str]:
    try:
        padded = cursor + "=" * (-len(cursor) % 4)
        created_at, item_id = json.loads(base64.urlsafe_b64decode(padded))
        return int(created_at), str(item_id)
    except Exception:
        raise ValidationError("Cursor no válido")


def validate_sha256(value) -> str:
    sha = str(value or "").lower()
    if sha and (len(sha) != 64 or any(c not in "0123456789abcdef" for c in sha)):
        raise ValidationError("SHA-256 no válido")
    return sha


# -- hashes vivos para liberar espacio (servidor 1.11.0) ---------------
# GET /api/files/live-hashes pagina por sha256 ASC (una entrada por
# contenido vivo, copias deduplicadas agrupadas). El cursor es opaco:
# base64url sin padding de JSON ["live-hashes-v1", ultimo_sha256]; el
# cliente lo devuelve tal cual (URL-encoded) y null marca el final.
# limit por defecto 500, acotado a [1, 1000] como el resto de listados
# (parse_int recorta fuera de rango; no entero -> 400).
LIVE_HASHES_DEFAULT_LIMIT = 500
LIVE_HASHES_MAX_LIMIT = 1000
_LIVE_HASH_CURSOR_TAG = "live-hashes-v1"


def encode_live_hash_cursor(sha256: str) -> str:
    raw = json.dumps([_LIVE_HASH_CURSOR_TAG, sha256],
                     separators=(",", ":")).encode()
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


def decode_live_hash_cursor(cursor: str) -> str:
    """Último sha256 de la página anterior; 400 si no es un cursor
    emitido por live-hashes (nunca se interpreta un sha suelto)."""
    try:
        if not isinstance(cursor, str) or not cursor or len(cursor) > 512:
            raise ValueError("cursor fuera de rango")
        padded = cursor + "=" * (-len(cursor) % 4)
        tag, sha256 = json.loads(base64.urlsafe_b64decode(padded))
        if tag != _LIVE_HASH_CURSOR_TAG or not isinstance(sha256, str) \
                or not sha256 or len(sha256) > 128:
            raise ValueError("cursor no reconocido")
        return sha256
    except Exception:
        raise ValidationError("Cursor no válido", code="invalid_cursor")


# -- taken_at / timeline / álbumes (servidor 1.10.0; fuente en 1.10.1) --
# taken_at = instante de captura (epoch segundos) declarado por el
# cliente o leído del original; timeline_at = COALESCE(taken_at,
# created_at). Rango válido para toda fuente (subida, reconcile y
# backfill): 1990-01-01T00:00:00Z .. ahora+48h; fuera de ahí es un
# reloj/EXIF corrupto (p. ej. el epoch 0 de un mvhd sin rellenar).
# En subida, un valor numérico fuera de rango se IGNORA (null) para no
# romper clientes; un tipo no numérico es 400. Las prioridades de
# fuente viven en redmi_drive.taken_at.
TAKEN_AT_MIN = 631152000  # 1990-01-01T00:00:00Z
TAKEN_AT_MAX_FUTURE_SECONDS = 2 * 24 * 3600
MAX_BULK_FILE_IDS = 500
MAX_ALBUM_NAME_LENGTH = 128


def is_valid_taken_at(value, *, now: int | None = None) -> bool:
    if isinstance(value, bool) or not isinstance(value, int):
        return False
    current = now_ts() if now is None else now
    return TAKEN_AT_MIN <= value <= current + TAKEN_AT_MAX_FUTURE_SECONDS


def normalize_taken_at(value, *, now: int | None = None) -> int | None:
    """Normaliza el ``taken_at`` opcional de una subida.

    None/ausente -> None. Numérico fuera de rango (<1990 o futuro
    >ahora+48h) -> None (ignorado, la subida sigue). Tipo no
    numérico (str, bool, lista...) -> ValidationError 400.
    """
    if value is None:
        return None
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ValidationError("taken_at debe ser segundos epoch (entero)")
    if isinstance(value, float):
        if value != value or value in (float("inf"), float("-inf")):
            return None
        value = int(value)
    return value if is_valid_taken_at(value, now=now) else None


def validate_file_ids(value, *, maximum: int = MAX_BULK_FILE_IDS) -> list[str]:
    """Lista de ids de archivo para operaciones en bloque/álbumes.

    Debe ser una lista de strings no vacíos de como mucho ``maximum``
    entradas; se deduplica conservando el orden, así los conteos
    (affected+skipped, added+already_present+skipped) suman ``total``.
    """
    if not isinstance(value, list):
        raise ValidationError("file_ids debe ser una lista de ids")
    if len(value) > maximum:
        raise ValidationError(f"file_ids admite como máximo {maximum} ids")
    result: list[str] = []
    seen: set[str] = set()
    for item in value:
        if not isinstance(item, str) or not item:
            raise ValidationError("file_ids debe contener solo ids (strings)")
        if item not in seen:
            seen.add(item)
            result.append(item)
    return result


def validate_album_name(value) -> str:
    """Nombre de álbum: string no vacío tras trim, <=128, sin controles."""
    if not isinstance(value, str):
        raise ValidationError("El nombre del álbum debe ser texto")
    name = "".join(ch for ch in value if ch >= " " and ch != "\x7f").strip()
    if not name:
        raise ValidationError("El nombre del álbum no puede estar vacío")
    if len(name) > MAX_ALBUM_NAME_LENGTH:
        raise ValidationError(
            f"El nombre del álbum supera {MAX_ALBUM_NAME_LENGTH} caracteres")
    return name


# -- álbumes tematizados (servidor 1.13.0, schema v7) -------------------
# El acento NO es un color libre: es una paleta Aurora ya verificada
# WCAG AA en claro/oscuro (default/oceano/bosque/atardecer, los mismos
# valores que ThemePalette en la APK). Así el servidor nunca guarda un
# color arbitrario que rompa contraste y los clientes viejos ignoran
# los campos nuevos. La plantilla sugiere acento/orden al crear; no
# impone nada al editar (PATCH de plantilla no reescribe el acento).
ALBUM_TEMPLATES = ("viaje", "familia", "trabajo", "minimal")
ALBUM_ACCENTS = ("default", "oceano", "bosque", "atardecer")
ALBUM_COVER_MODES = ("auto", "chosen")
# chronological = captura ascendente (historia), reverse_chronological
# = captura descendente (el orden histórico de la timeline, defecto),
# name = nombre A-Z, manual = posición guardada en album_files.
ALBUM_SORT_ORDERS = ("chronological", "reverse_chronological", "name",
                     "manual")
ALBUM_TEMPLATE_DEFAULTS = {
    "viaje": {"accent": "oceano", "sort_order": "chronological"},
    "familia": {"accent": "atardecer",
                "sort_order": "reverse_chronological"},
    "trabajo": {"accent": "default", "sort_order": "name"},
    "minimal": {"accent": "default",
                "sort_order": "reverse_chronological"},
}
MAX_ALBUM_DESCRIPTION_LENGTH = 500
MAX_ALBUM_MANUAL_ORDER = 1000


def _validate_album_enum(value, allowed, *, field: str, code: str) -> str:
    if not isinstance(value, str) or value.strip().lower() not in allowed:
        raise ValidationError(
            f"{field} no válido: {value!r} ({'|'.join(allowed)})",
            code=code)
    return value.strip().lower()


def validate_album_template(value) -> str:
    return _validate_album_enum(
        value, ALBUM_TEMPLATES, field="template",
        code="invalid_album_template")


def validate_album_accent(value) -> str:
    return _validate_album_enum(
        value, ALBUM_ACCENTS, field="accent", code="invalid_album_accent")


def validate_album_cover_mode(value) -> str:
    return _validate_album_enum(
        value, ALBUM_COVER_MODES, field="cover_mode",
        code="invalid_album_cover_mode")


def validate_album_sort_order(value) -> str:
    return _validate_album_enum(
        value, ALBUM_SORT_ORDERS, field="sort_order",
        code="invalid_album_sort_order")


def validate_album_description(value) -> str:
    """Descripción: texto multilínea <=500, sin controles salvo \\n.

    ``null`` limpia la descripción. Se recortan espacios extremos y
    líneas en blanco repetidas se conservan tal cual (es texto del
    usuario, no se reescribe)."""
    if value is None:
        return ""
    if not isinstance(value, str):
        raise ValidationError("La descripción del álbum debe ser texto",
                              code="invalid_album_description")
    text = "".join(
        ch for ch in value.replace("\r\n", "\n").replace("\r", "\n")
        if ch == "\n" or (ch >= " " and ch != "\x7f")
    ).strip()
    if len(text) > MAX_ALBUM_DESCRIPTION_LENGTH:
        raise ValidationError(
            f"La descripción supera {MAX_ALBUM_DESCRIPTION_LENGTH} "
            "caracteres", code="invalid_album_description")
    return text


def validate_album_chosen_cover(value) -> str | None:
    """Id de portada elegida: string no vacío o null (automática)."""
    if value is None:
        return None
    if not isinstance(value, str) or not value.strip() \
            or len(value) > 128:
        raise ValidationError(
            "chosen_cover_file_id debe ser un id de archivo o null",
            code="invalid_cover")
    return value.strip()


def sanitize_album_theme(row) -> dict:
    """Tema seguro desde una fila (posiblemente legacy/ajena).

    Valores desconocidos caen a los defectos minimal/default/auto/
    reverse_chronological en vez de romper la serialización: la
    migración sanea la BD y esto cubre filas sin migrar."""
    def get(key, default=None):
        try:
            value = row[key]
        except (KeyError, IndexError, TypeError):
            return default
        return default if value is None else value

    template = get("template", "minimal")
    if template not in ALBUM_TEMPLATES:
        template = "minimal"
    accent = get("accent", "default")
    if accent not in ALBUM_ACCENTS:
        accent = "default"
    cover_mode = get("cover_mode", "auto")
    if cover_mode not in ALBUM_COVER_MODES:
        cover_mode = "auto"
    sort_order = get("sort_order", "reverse_chronological")
    if sort_order not in ALBUM_SORT_ORDERS:
        sort_order = "reverse_chronological"
    description = get("description", "")
    if not isinstance(description, str):
        description = ""
    chosen = get("chosen_cover_file_id")
    if not isinstance(chosen, str) or not chosen:
        chosen = None
        if cover_mode == "chosen":
            cover_mode = "auto"
    return {
        "template": template,
        "description": description[:MAX_ALBUM_DESCRIPTION_LENGTH],
        "accent": accent,
        "cover_mode": cover_mode,
        "chosen_cover_file_id": chosen,
        "sort_order": sort_order,
    }


# Filtro por tipo de la timeline/álbumes. document = PDF, texto y
# Office (msword + OOXML); other = todo lo que no es lo anterior.
_DOCUMENT_MIME_CONDITION = (
    "({a}mime='application/pdf' OR {a}mime LIKE 'text/%' "
    "OR {a}mime='application/msword' "
    "OR {a}mime LIKE 'application/vnd.openxmlformats-officedocument.%')"
)
FILE_TYPES = ("image", "video", "audio", "document", "other", "motion")


def file_type_condition(file_type: str, alias: str = "f.") -> str:
    """Condición SQL (sin parámetros) para ``type=``; alias interno fijo."""
    assert alias in ("f.", "")
    if file_type == "motion":
        return f"COALESCE({alias}is_motion,0)=1"
    if file_type in ("image", "video", "audio"):
        return f"{alias}mime LIKE '{file_type}/%'"
    if file_type == "document":
        return _DOCUMENT_MIME_CONDITION.format(a=alias)
    if file_type == "other":
        known = " OR ".join([
            f"{alias}mime LIKE 'image/%'",
            f"{alias}mime LIKE 'video/%'",
            f"{alias}mime LIKE 'audio/%'",
            _DOCUMENT_MIME_CONDITION.format(a=alias),
        ])
        return f"NOT ({known})"
    raise ValidationError(
        f"type no válido: {file_type!r} (image|video|audio|document|other|motion)",
        code="invalid_type",
    )


def timeline_query_filters(query: dict, alias: str = "f.",
                           include_cursor: bool = True):
    """Parsea los filtros compartidos por timeline, su índice
    (1.28.0) y archivos de álbum -> (limit, where, params).

    Filtros: ``q`` (alias ``search``; nombre/carpeta, más el término
    motion), ``favorite``/``motion`` (true/false, all/ausente=sin
    filtro, como GET /api/files), ``type``, ``folder_id``
    (``root``=raíz, vacío=sin filtro, como GET /api/search),
    ``folder`` (ruta lógica; presente y vacía=raíz, como
    GET /api/files), ``album_id`` (alias ``album``) y ``trashed``
    (ausente/false=solo vivos —el comportamiento histórico—,
    true=solo papelera, all=ambos).

    El cursor es estable sobre (timeline_at, id): reutiliza
    encode/decode_cursor con timeline_at como primer componente.
    Con ``include_cursor=False`` el llamante aplica su propio cursor
    (archivos de álbum con orden distinto al de la timeline) o
    ninguno (índice completo).
    """
    def first(key):
        values = query.get(key)
        return values[0] if values else None

    limit = parse_int(first("limit"), 100, minimum=1, maximum=1000,
                      field="limit")
    where: list[str] = []
    params: list = []
    trashed = parse_bool(first("trashed"), False)
    if trashed is False:
        where.append(f"{alias}deleted_at IS NULL")
    elif trashed is True:
        where.append(f"{alias}deleted_at IS NOT NULL")
    # trashed=all: sin condición de papelera.
    favorite = parse_bool(first("favorite"), None)
    if favorite is not None and favorite != "all":
        where.append(f"{alias}favorite=?")
        params.append(1 if favorite else 0)
    motion = parse_bool(first("motion"), None)
    if motion is not None and motion != "all":
        where.append(f"COALESCE({alias}is_motion,0)=?")
        params.append(1 if motion else 0)
    file_type = first("type")
    if file_type:
        where.append(file_type_condition(file_type.strip().lower(), alias))
    folder_id = first("folder_id")
    if folder_id:
        if folder_id == "root":
            where.append(f"{alias}folder_id IS NULL")
        else:
            where.append(f"{alias}folder_id=?")
            params.append(folder_id)
    elif first("folder") is not None:
        where.append(f"{alias}folder=?")
        params.append(first("folder").strip("/"))
    album_id = first("album_id") or first("album")
    if album_id:
        where.append(
            "EXISTS (SELECT 1 FROM album_files af "
            f"WHERE af.file_id={alias}id AND af.album_id=?)")
        params.append(album_id)
    q = (first("q") or first("search") or "").strip()
    if q:
        clause = (f"(lower({alias}name) LIKE ? "
                  f"OR lower({alias}folder) LIKE ?")
        needle = f"%{q.lower()}%"
        params.extend([needle, needle])
        if is_motion_search_term(q):
            clause += f" OR COALESCE({alias}is_motion,0)=1"
        where.append(clause + ")")
    cursor = first("cursor") if include_cursor else None
    if cursor:
        timeline_at, item_id = decode_cursor(cursor)
        where.append(
            f"(COALESCE({alias}taken_at,{alias}created_at)<? "
            f"OR (COALESCE({alias}taken_at,{alias}created_at)=? "
            f"AND {alias}id<?))")
        params.extend([timeline_at, timeline_at, item_id])
    return limit, where, params


def timeline_next_cursor(rows, page, limit: int) -> str | None:
    """next_cursor de una página timeline (rows = limit+1 si hay más)."""
    if len(rows) > limit and page:
        last = page[-1]
        try:
            taken_at = last["taken_at"]
        except (KeyError, IndexError):
            taken_at = None
        timeline_at = taken_at if taken_at is not None else last["created_at"]
        return encode_cursor(timeline_at, last["id"])
    return None


# Cursor de salto a sección del índice timeline (1.28.0). El cursor
# normal es keyset «después de (timeline_at, id)»: la condición es
# timeline_at<T OR (timeline_at=T AND id<I). Para empezar EXACTAMENTE
# en el primer elemento de una sección (el de mayor timeline_at de la
# sección, max_at) basta un id sintético mayor que cualquier id real
# con T=max_at: incluye todos los de max_at (son de esta sección: un
# mismo instante cae siempre en el mismo mes) y todo lo posterior, y
# excluye lo anterior (timeline_at>max_at). Los ids reales son UUID
# ASCII; el centinela es el mayor codepoint Unicode repetido, mayor
# en comparación binaria UTF-8 de SQLite que cualquier id plausible.
# Así cada sección —también la primera— trae un cursor string
# uniforme, sin necesitar el elemento anterior ni una consulta extra.
_TIMELINE_SECTION_CURSOR_ID = "\U0010ffff" * 8


def timeline_section_cursor(max_at: int) -> str:
    """Cursor para GET /api/timeline que empieza en la sección cuyo
    elemento más reciente tiene timeline_at=max_at (ver arriba)."""
    return encode_cursor(int(max_at), _TIMELINE_SECTION_CURSOR_ID)


# Cursor de archivos de álbum (1.13.0): opaco, ligado al orden
# efectivo para que un cursor de un orden no se interprete en otro.
# JSON ["album-v1", sort_order, clave...] en base64url sin padding:
# fecha -> [timeline_at, id]; nombre -> [name, id];
# manual -> [position|null, added_at, id].
_ALBUM_CURSOR_TAG = "album-v1"


def encode_album_cursor(sort_order: str, row) -> str:
    def get(key, default=None):
        try:
            return row[key]
        except (KeyError, IndexError, TypeError):
            return default

    if sort_order == "name":
        key = [str(get("name", "")), str(row["id"])]
    elif sort_order == "manual":
        position = get("album_position")
        key = [position if isinstance(position, int) else None,
               int(get("album_added_at", 0) or 0), str(row["id"])]
    else:
        taken_at = get("taken_at")
        timeline_at = taken_at if taken_at is not None else row["created_at"]
        key = [int(timeline_at), str(row["id"])]
    raw = json.dumps([_ALBUM_CURSOR_TAG, sort_order, *key],
                     separators=(",", ":")).encode()
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


def decode_album_cursor(cursor: str, sort_order: str) -> list:
    """Clave del cursor si fue emitido para este orden; si no, 400."""
    try:
        if not isinstance(cursor, str) or not cursor or len(cursor) > 1024:
            raise ValueError("cursor fuera de rango")
        padded = cursor + "=" * (-len(cursor) % 4)
        payload = json.loads(base64.urlsafe_b64decode(padded))
        if not isinstance(payload, list) or len(payload) < 3 \
                or payload[0] != _ALBUM_CURSOR_TAG \
                or payload[1] != sort_order:
            raise ValueError("cursor de otro orden")
        key = payload[2:]
        if sort_order == "name":
            if len(key) != 2 or not all(isinstance(k, str) for k in key):
                raise ValueError("clave de nombre no válida")
        elif sort_order == "manual":
            if len(key) != 3 \
                    or not (key[0] is None or isinstance(key[0], int)) \
                    or isinstance(key[0], bool) \
                    or not isinstance(key[1], int) \
                    or isinstance(key[1], bool) \
                    or not isinstance(key[2], str):
                raise ValueError("clave manual no válida")
        else:
            if len(key) != 2 or not isinstance(key[0], int) \
                    or isinstance(key[0], bool) \
                    or not isinstance(key[1], str):
                raise ValueError("clave de fecha no válida")
        return key
    except Exception:
        raise ValidationError("Cursor no válido", code="invalid_cursor")


def parse_range(header: str | None, size: int) -> tuple[int, int] | None:
    """Parsea un único ``Range: bytes=...`` -> (inicio, fin_inclusivo).

    Devuelve None si no hay cabecera. Lanza ValueError si es inválida o
    queda fuera del archivo (el handler responde 416). Rangos múltiples
    no se soportan: los clientes de vídeo usan un intervalo por petición.
    Vive aquí para que sharing valide el Range antes de contar la
    descarga; handlers lo reexporta por compatibilidad.
    """
    if not header:
        return None
    text = header.strip()
    if not text.startswith("bytes=") or "," in text:
        raise ValueError("Range no soportado")
    spec = text[len("bytes="):].strip()
    start_text, sep, end_text = spec.partition("-")
    if not sep:
        raise ValueError("Range no válido")
    start_text, end_text = start_text.strip(), end_text.strip()
    try:
        if start_text == "":
            suffix = int(end_text)
            if suffix <= 0 or size == 0:
                raise ValueError("Range fuera del archivo")
            return max(0, size - suffix), size - 1
        start = int(start_text)
        end = int(end_text) if end_text else size - 1
    except ValueError:
        raise ValueError("Range no válido")
    if start < 0 or start >= size or end < start:
        raise ValueError("Range fuera del archivo")
    return start, min(end, size - 1)


# -- Más Drive 3B (1.15.0): etiquetas/comentarios ----------------------
MAX_TAG_LENGTH = 40
MAX_TAGS_PER_TARGET = 20
MAX_COMMENT_LENGTH = 1000
MAX_COMMENTS_PER_TARGET = 200

def normalize_tag(value) -> str:
    """Etiqueta visible: trim, espacios colapsados, sin controles/# inicial."""
    if not isinstance(value, str):
        raise ValidationError("La etiqueta debe ser texto", code="invalid_tag")
    text = "".join(ch if ch >= " " and ch != "\x7f" else " " for ch in value)
    text = " ".join(text.strip().lstrip("#").split())
    if not text:
        raise ValidationError("La etiqueta no puede estar vacía", code="invalid_tag")
    if len(text) > MAX_TAG_LENGTH:
        raise ValidationError(f"La etiqueta supera {MAX_TAG_LENGTH} caracteres", code="invalid_tag")
    if "/" in text or chr(92) in text:
        raise ValidationError("La etiqueta no puede contener barras", code="invalid_tag")
    return text

def validate_tags(value) -> list[str]:
    """Lista de etiquetas deduplicada case-insensitive, orden conservado.
    Acepta también un string separado por comas (UI simple)."""
    if isinstance(value, str):
        value = [part for part in value.split(",")]
    if not isinstance(value, list):
        raise ValidationError("tags debe ser una lista", code="invalid_tag")
    if len(value) > MAX_TAGS_PER_TARGET:
        raise ValidationError(f"Como máximo {MAX_TAGS_PER_TARGET} etiquetas", code="too_many_tags")
    out, seen = [], set()
    for item in value:
        if isinstance(item, str) and not item.strip():
            continue
        tag = normalize_tag(item)
        if tag.lower() not in seen:
            seen.add(tag.lower()); out.append(tag)
    return out

def validate_comment(value) -> str:
    if not isinstance(value, str):
        raise ValidationError("El comentario debe ser texto", code="invalid_comment")
    text = "".join(ch if ch in "\n\t" or (ch >= " " and ch != "\x7f") else " " for ch in value)
    text = "\n".join(line.rstrip() for line in text.strip().splitlines()).strip()
    if not text:
        raise ValidationError("El comentario no puede estar vacío", code="invalid_comment")
    if len(text) > MAX_COMMENT_LENGTH:
        raise ValidationError(f"El comentario supera {MAX_COMMENT_LENGTH} caracteres", code="invalid_comment")
    return text
