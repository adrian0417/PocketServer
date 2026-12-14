"""Fotos en movimiento (motion photos, servidor 1.27.0).

Un motion photo es una imagen (casi siempre JPEG) con un MP4 corto
anexado tras la imagen principal. El original se conserva intacto:
solo se registran ``is_motion``/``motion_offset``/``motion_length``/
``motion_duration_ms`` y el endpoint ``/motion`` sirve el slice MP4
con Range, sin extraer ni duplicar el vídeo en disco.

Detector reutilizable y acotado (nunca carga el archivo entero):

- Cabecera: se recorren los segmentos JPEG por seek y solo se leen
  los payloads APPn/COM (XMP incluido) con topes; si no es JPEG se
  lee una cabecera acotada. Ahí viven los marcadores GCamera
  (``MotionPhoto``/``MicroVideo``, contenedor ``Item:*``) y las
  variantes Samsung/Oppo/realme/OnePlus/vivo (tokens
  MotionPhoto/LivePhoto/MicroVideo con prefijos de fabricante).
- Cola: si la cabecera no trae marcador se lee una cola acotada
  (directorio SEF de Samsung / pie propietario Oppo-realme, donde
  puede vivir ``MotionPhoto_Data`` y similares).
- Offset/longitud explícitos (``Item:Length`` del contenedor,
  ``MicroVideoOffset`` desde el final, ``*Motion*Length/Offset``)
  se validan contra la caja ``ftyp`` MP4 en el offset calculado.
- Sin datos explícitos se busca ``ftyp`` en una ventana de cola
  acotada y se exige un recorrido de cajas MP4 coherente
  (``ftyp`` + ``moov``/``mdat``) que termine cerca del EOF
  (se tolera un trailer tipo SEF tras el MP4 y se recorta).
- La duración sale de ``moov/mvhd`` solo si es fiable (timescale y
  duración positivos y plausibles); si no, ``None`` honesto.

Sin marcador no hay motion aunque haya un MP4 anexado, y con
marcador pero sin MP4 validable tampoco: nunca se inventa un slice.

``is_motion`` en BD es tri-estado interno: ``NULL`` = aún no
revisado (backfill pendiente), ``0`` = revisado sin motion,
``1`` = motion con offset/longitud. La API serializa siempre bool.
Eso hace el backfill idempotente sin columna extra: reejecutarlo
solo toca filas ``NULL`` y un objeto deduplicado se escanea una vez
por SHA-256, actualizando todas sus filas.
"""
from __future__ import annotations

import re
import struct
import time
import unicodedata
from dataclasses import dataclass
from pathlib import Path

# Topes de lectura: cabecera por segmentos (seeks, no payloads
# grandes), cola de marcador y ventana de búsqueda de ftyp.
MAX_HEAD_SCAN_BYTES = 4 * 1024 * 1024
MAX_SEGMENT_PAYLOAD = 256 * 1024
MAX_HEAD_TEXT_BYTES = 1024 * 1024
MAX_RAW_HEAD_BYTES = 256 * 1024
TAIL_MARKER_BYTES = 32 * 1024
TAIL_SCAN_BYTES = 16 * 1024 * 1024
# Trailer tras el MP4 tolerado (SEF Samsung y pies propietarios).
MAX_TRAILER_BYTES = 2 * 1024 * 1024
MIN_MOTION_BYTES = 64
MAX_MOTION_BYTES = 256 * 1024 * 1024
MIN_MOTION_OFFSET = 128
MAX_PLAUSIBLE_DURATION_MS = 180_000

_MP4_BRANDS = {
    b"isom", b"iso2", b"iso3", b"iso4", b"iso5", b"iso6", b"iso7",
    b"iso8", b"iso9", b"mp41", b"mp42", b"avc1", b"dash", b"M4V ",
    b"M4VH", b"M4VP", b"mp4v", b"3gp4", b"3gp5", b"3gp6", b"3g2a",
    b"MSNV", b"NDAS", b"NDSC", b"NDSH", b"NDSM", b"NDSP", b"NDSS",
    b"NDXC", b"NDXH", b"NDXM", b"NDXP", b"NDXS",
}

# Tokens de marcador (minúsculas) de los fabricantes conocidos:
# GCamera MotionPhoto/MicroVideo, Samsung MotionPhoto_Data (SEF),
# Oppo/realme/OnePlus OpCamera:MotionPhoto y variantes LivePhoto.
_MARKER_TOKENS = (
    "motionphoto", "motion_photo", "motion photo", "microvideo",
    "livephoto", "live_photo", "live photo", "motionvideo",
    "embeddedvideo", "embedded_video",
)
_DISABLED_RE = re.compile(
    r"(?:motionphoto|microvideo|livephoto)\s*[\"']?\s*[:=]\s*[\"']?"
    r"(?:0|false|no)\b")
_POSITIVE_HINTS = (
    "motionphoto_data", "motionphotoversion",
    "microvideooffset", "microvideoversion",
    "motionphotopresentationtimestampus", "item:semantic",
)
_ATTR_RE = re.compile(
    r"([A-Za-z0-9_:\-.]*(?:motion|microvideo|livephoto|embeddedvideo)"
    r"[A-Za-z0-9_:\-.]*)\s*[\"']?\s*[:=]\s*[\"']?(\d{1,12})\b",
    re.IGNORECASE)
_ITEM_ATTR_RE = re.compile(
    r"Item:(Mime|Semantic|Length|Padding)\s*=\s*[\"']([^\"']*)[\"']",
    re.IGNORECASE)
_ITEM_ELEM_RE = re.compile(
    r"<Item:(Mime|Semantic|Length|Padding)>\s*([^<]*?)\s*</Item:\1>",
    re.IGNORECASE)
_LI_RE = re.compile(
    r"<rdf:li\b([^>]*?)(?:/>|>(.*?)</rdf:li>)",
    re.IGNORECASE | re.DOTALL)


@dataclass(frozen=True)
class MotionInfo:
    """Slice MP4 validado dentro del objeto original."""

    offset: int
    length: int
    duration_ms: int | None = None
    source: str = "scan"  # container|offset|length|scan (diagnóstico)

    @property
    def is_motion(self) -> bool:
        return True


def motion_values(info: MotionInfo | None) -> tuple:
    """(is_motion, offset, length, duration_ms) para persistir."""
    if info is None:
        return (0, None, None, None)
    return (1, int(info.offset), int(info.length),
            int(info.duration_ms) if info.duration_ms else None)


def info_from_row(row) -> MotionInfo | None:
    """MotionInfo desde una fila files, o None si no es motion /
    aún no está revisada / los valores no son coherentes."""
    if row is None:
        return None

    def get(key):
        try:
            return row[key]
        except (KeyError, IndexError, TypeError):
            return None

    if not get("is_motion"):
        return None
    offset, length = get("motion_offset"), get("motion_length")
    if not isinstance(offset, int) or not isinstance(length, int):
        return None
    if offset < 0 or length < MIN_MOTION_BYTES:
        return None
    duration = get("motion_duration_ms")
    return MotionInfo(offset=offset, length=length,
                      duration_ms=duration if isinstance(duration, int)
                      and duration > 0 else None,
                      source="stored")


def is_motion_search_term(query: str) -> bool:
    """True si el término de búsqueda pide fotos en movimiento:
    «motion», «motion photo(s)», «foto(s) en movimiento»,
    «live photo» (con/sin acentos, como token o frase)."""
    if not query:
        return False
    folded = "".join(
        ch for ch in unicodedata.normalize("NFKD", str(query).lower())
        if not unicodedata.combining(ch))
    folded = " ".join(folded.split())
    if folded in ("motion", "motion photo", "motion photos",
                  "foto en movimiento", "fotos en movimiento",
                  "live photo", "live photos", "foto viva",
                  "fotos vivas"):
        return True
    if "foto en movimiento" in folded or \
            "fotos en movimiento" in folded or \
            "motion photo" in folded:
        return True
    return bool(re.search(r"\bmotion\b", folded))


# -- lectura acotada de cabecera/cola -----------------------------------

def _jpeg_head_text(handle, size: int) -> str | None:
    """Texto de segmentos APPn/COM recorriendo el JPEG por seek.

    Devuelve None si no parece JPEG. Se detiene en SOS/EOI: el XMP
    y los marcadores propietarios viven antes de los datos de imagen.
    """
    handle.seek(0)
    if handle.read(2) != b"\xff\xd8":
        return None
    chunks: list[bytes] = []
    total = 0
    offset = 2
    for _ in range(128):
        if offset >= size or offset > MAX_HEAD_SCAN_BYTES:
            break
        handle.seek(offset)
        header = handle.read(4)
        if len(header) < 4 or header[0] != 0xFF:
            break
        marker = header[1]
        # Relleno 0xFF repetido antes del marcador real.
        while marker == 0xFF:
            nxt = handle.read(1)
            if not nxt:
                return "".join(c.decode("latin1") for c in chunks)
            offset += 1
            marker = nxt[0]
            header = b"\xff" + bytes([marker]) + handle.read(2)
            if len(header) < 4:
                break
        if marker in (0xD8, 0x01) or 0xD0 <= marker <= 0xD7:
            offset += 2  # marcadores sin payload
            continue
        if marker in (0xDA, 0xD9):  # SOS / EOI: fin de metadatos
            break
        seg_len = struct.unpack(">H", header[2:4])[0]
        if seg_len < 2 or offset + 2 + seg_len > size + 2:
            break
        payload_len = seg_len - 2
        if (0xE0 <= marker <= 0xEF or marker == 0xFE) \
                and payload_len <= MAX_SEGMENT_PAYLOAD \
                and total < MAX_HEAD_TEXT_BYTES:
            handle.seek(offset + 4)
            payload = handle.read(
                min(payload_len, MAX_HEAD_TEXT_BYTES - total))
            chunks.append(payload)
            total += len(payload)
        offset += 2 + seg_len
    return "".join(c.decode("latin1") for c in chunks)


def _head_text(handle, size: int) -> str:
    text = _jpeg_head_text(handle, size)
    if text:
        return text
    handle.seek(0)
    return handle.read(min(size, MAX_RAW_HEAD_BYTES)).decode("latin1")


def _tail_text(handle, size: int) -> str:
    start = max(0, size - TAIL_MARKER_BYTES)
    handle.seek(start)
    return handle.read(size - start).decode("latin1")


def _has_marker(text: str) -> bool:
    lowered = text.lower()
    if not any(token in lowered for token in _MARKER_TOKENS):
        return False
    # MotionPhoto="0" a secas es un NO explícito (p. ej. XMP de una
    # foto normal editada): solo cuenta si además hay contenedor,
    # offset/longitud, versión o marcador SEF/propietario.
    if _DISABLED_RE.search(lowered) and not any(
            hint in lowered for hint in _POSITIVE_HINTS) \
            and not re.search(
                r"(?:motionphoto|microvideo|livephoto)\s*[\"']?\s*"
                r"[:=]\s*[\"']?(?:1|true|yes)\b", lowered):
        return False
    return True


# -- candidatos explícitos ----------------------------------------------

def _container_candidates(text: str, size: int) -> list[tuple]:
    """(offset, length, source) desde el contenedor GCamera.

    Items en orden de anexado: el offset desde el final suma las
    longitudes del item motion y los posteriores (gainmap etc.);
    como alternativa, la suma de longitudes previas si la primaria
    declara longitud real. Ambos se validan contra ftyp después.
    """
    items: list[dict] = []
    for attrs, body in _LI_RE.findall(text):
        item: dict = {}
        for key, value in _ITEM_ATTR_RE.findall(attrs or ""):
            item[key.lower()] = value.strip()
        for key, value in _ITEM_ELEM_RE.findall(body or ""):
            item.setdefault(key.lower(), value.strip())
        if item:
            items.append(item)
    candidates: list[tuple] = []
    for index, item in enumerate(items):
        semantic = (item.get("semantic") or "").lower()
        mime = (item.get("mime") or "").lower()
        if "motion" not in semantic and "live" not in semantic \
                and mime != "video/mp4":
            continue
        try:
            length = int(item.get("length") or 0)
        except ValueError:
            length = 0
        if length < MIN_MOTION_BYTES:
            continue

        def item_len(entry) -> int | None:
            try:
                value = int(entry.get("length") or 0)
                padding = int(entry.get("padding") or 0)
            except ValueError:
                return None
            return value + padding if value > 0 else None

        tail = [item_len(e) for e in items[index:]]
        if all(v is not None for v in tail):
            candidates.append(
                (size - sum(tail), length, "container"))
        head = [item_len(e) for e in items[:index]]
        if head and all(v is not None for v in head):
            candidates.append((sum(head), length, "container"))
        candidates.append((size - length, length, "container"))
    return candidates


def _attribute_candidates(text: str, size: int) -> list[tuple]:
    """(offset, length, source) desde atributos *Motion*Length/Offset.

    ``MicroVideoOffset`` es desde el final del archivo (spec
    GCamera antigua); otros ``*Offset`` se prueban desde el inicio
    y luego desde el final. Todo candidato se valida con ftyp.
    """
    offsets: list[tuple[int, bool]] = []  # (valor, desde_el_final)
    lengths: list[int] = []
    for name, raw in _ATTR_RE.findall(text):
        lowered = name.lower()
        value = int(raw)
        if value <= 0:
            continue
        if lowered.endswith("offset"):
            offsets.append((value, "microvideo" in lowered))
        elif lowered.endswith(("length", "size")):
            if value >= MIN_MOTION_BYTES:
                lengths.append(value)
    candidates: list[tuple] = []
    for value, from_end in offsets:
        starts = [size - value, value] if from_end else [value,
                                                          size - value]
        for start in starts:
            for length in lengths or [None]:
                candidates.append((start, length, "offset"))
    for length in lengths:
        candidates.append((size - length, length, "length"))
    return candidates


# -- validación MP4 -------------------------------------------------------

def _read_box_header(handle, offset: int, end: int):
    """(tipo, tamaño_total, payload_inicio) o None si no es caja."""
    if offset + 8 > end:
        return None
    handle.seek(offset)
    header = handle.read(8)
    if len(header) < 8:
        return None
    size, box_type = struct.unpack(">I4s", header)
    header_size = 8
    if size == 1:
        raw = handle.read(8)
        if len(raw) < 8:
            return None
        size = struct.unpack(">Q", raw)[0]
        header_size = 16
    elif size == 0:
        size = end - offset
    if size < header_size or offset + size > end:
        return None
    if not all(32 <= b < 127 for b in box_type):
        return None
    return box_type, size, offset + header_size


def _is_ftyp(handle, offset: int, end: int) -> bool:
    box = _read_box_header(handle, offset, end)
    if box is None or box[0] != b"ftyp":
        return False
    _, box_size, payload = box
    handle.seek(payload)
    brands = handle.read(min(box_size - (payload - offset), 64))
    if len(brands) < 8:
        return False
    found = {brands[0:4]}
    found.update(brands[i:i + 4] for i in range(8, len(brands) - 3, 4))
    return bool(found & _MP4_BRANDS)


def _mvhd_duration_ms(handle, start: int, end: int) -> int | None:
    offset = start
    for _ in range(64):
        box = _read_box_header(handle, offset, end)
        if box is None:
            return None
        box_type, box_size, payload = box
        if box_type == b"mvhd":
            handle.seek(payload)
            data = handle.read(min(32, offset + box_size - payload))
            if len(data) < 20:
                return None
            if data[0] == 1:
                if len(data) < 32:
                    return None
                timescale, duration = struct.unpack(">IQ", data[20:32])
            elif data[0] == 0:
                timescale, duration = struct.unpack(">II", data[12:20])
            else:
                return None
            if timescale <= 0 or duration <= 0:
                return None
            ms = duration * 1000 // timescale
            if ms <= 0 or ms > MAX_PLAUSIBLE_DURATION_MS:
                return None
            return int(ms)
        offset += box_size
    return None


def _walk_mp4(handle, offset: int, end: int):
    """Recorre cajas top-level desde offset sin cargar payloads.

    Devuelve (longitud, duration_ms) si hay ftyp inicial y moov o
    mdat; la longitud se detiene ante la primera caja inválida
    (trailer SEF/propietario tras el MP4) o en EOF.
    """
    if not _is_ftyp(handle, offset, end):
        return None
    pos = offset
    duration_ms = None
    seen = set()
    for _ in range(128):
        box = _read_box_header(handle, pos, end)
        if box is None:
            break
        box_type, box_size, payload = box
        seen.add(box_type)
        if box_type == b"moov" and duration_ms is None:
            duration_ms = _mvhd_duration_ms(
                handle, payload, pos + box_size)
        pos += box_size
        if pos >= end:
            break
    length = pos - offset
    if length < MIN_MOTION_BYTES or not (seen & {b"moov", b"mdat"}):
        return None
    return length, duration_ms


def _validate_candidate(handle, size: int, offset, length,
                        source: str) -> MotionInfo | None:
    if offset is None or offset < MIN_MOTION_OFFSET or offset >= size:
        return None
    if length is not None and not (
            MIN_MOTION_BYTES <= length <= MAX_MOTION_BYTES
            and offset + length <= size):
        return None
    if not _is_ftyp(handle, offset, size):
        return None
    walked = _walk_mp4(handle, offset, size)
    if walked is not None:
        walk_length, duration_ms = walked
        if length is None:
            # Sin longitud explícita el MP4 debe llegar (casi) al
            # EOF: un trailer enorme indica ftyp ajeno/interior.
            if size - (offset + walk_length) > MAX_TRAILER_BYTES:
                return None
            length = walk_length
        elif walk_length <= length and \
                length - walk_length <= MAX_TRAILER_BYTES:
            # Longitud explícita que incluye trailer SEF: recortar
            # al MP4 real para que el slice sea reproducible.
            length = walk_length
        return MotionInfo(offset=int(offset), length=int(length),
                          duration_ms=duration_ms, source=source)
    if length is None:
        return None
    # ftyp válido + longitud explícita coherente aunque el recorrido
    # de cajas no cierre (moov truncado/raro): slice declarado.
    return MotionInfo(offset=int(offset), length=int(length),
                      duration_ms=None, source=source)


def _scan_tail_candidates(handle, size: int):
    """Offsets candidatos (ftyp) en la ventana de cola, en orden.

    Lectura por bloques de 1 MiB con solape: memoria acotada aunque
    la ventana sea de 16 MiB.
    """
    window_start = max(MIN_MOTION_OFFSET, size - TAIL_SCAN_BYTES)
    pos = window_start
    overlap = b""
    while pos < size:
        handle.seek(pos)
        chunk = handle.read(min(1024 * 1024, size - pos))
        if not chunk:
            break
        data = overlap + chunk
        base = pos - len(overlap)
        start = 0
        while True:
            index = data.find(b"ftyp", start)
            if index < 0:
                break
            candidate = base + index - 4
            if candidate >= MIN_MOTION_OFFSET:
                yield candidate
            start = index + 4
        overlap = data[-8:]
        pos += len(chunk)


def detect_motion(path, *, mime: str | None = None) -> MotionInfo | None:
    """Detecta el MP4 embebido de un motion photo, o None.

    ``mime`` declarado no-imagen (salvo octet-stream genérico)
    descarta sin abrir. Cualquier error de lectura devuelve None:
    detectar nunca debe romper una subida ni el arranque.
    """
    if mime:
        lowered = str(mime).split(";", 1)[0].strip().lower()
        if lowered and not lowered.startswith("image/") \
                and lowered != "application/octet-stream":
            return None
    try:
        target = Path(path)
        size = target.stat().st_size
        if size < MIN_MOTION_OFFSET + MIN_MOTION_BYTES:
            return None
        with target.open("rb") as handle:
            head = _head_text(handle, size)
            text = head
            if not _has_marker(head):
                text = head + "\n" + _tail_text(handle, size)
            if not _has_marker(text):
                return None
            candidates: list[tuple] = []
            candidates.extend(_container_candidates(text, size))
            candidates.extend(_attribute_candidates(text, size))
            seen: set[tuple] = set()
            for offset, length, source in candidates:
                key = (offset, length)
                if key in seen:
                    continue
                seen.add(key)
                info = _validate_candidate(
                    handle, size, offset, length, source)
                if info is not None:
                    return info
            # Sin candidato explícito válido: búsqueda acotada en
            # cola (Samsung SEF / Oppo-realme sin longitud XMP).
            # El primer ftyp con MP4 coherente hasta cerca del EOF
            # es el inicio real; ftyp interiores del mdat quedan
            # después y no se alcanzan.
            for offset in _scan_tail_candidates(handle, size):
                if (offset, None) in seen:
                    continue
                info = _validate_candidate(
                    handle, size, offset, None, "scan")
                if info is not None:
                    return info
            return None
    except Exception:
        return None


# -- backfill idempotente -------------------------------------------------

def backfill_motion(conn, *, limit: int = 1000,
                    deadline: float | None = None,
                    detect=detect_motion) -> dict:
    """Revisa objetos aún sin revisar (is_motion IS NULL).

    Un escaneo por SHA-256 distinto (deduplicados comparten
    resultado en todas sus filas, papelera incluida), acotado por
    ``limit`` objetos y ``deadline`` (monotonic). No-imágenes se
    marcan revisadas en bloque sin abrirlas. Objetos ausentes o
    ilegibles quedan NULL para reintentar en el próximo arranque y
    se cuentan como error, nunca se marcan a ciegas.
    """
    columns = {row[1] for row in conn.execute("PRAGMA table_info(files)")}
    if not {"is_motion", "motion_offset", "motion_length",
            "motion_duration_ms"} <= columns:
        return {"skipped": True, "scanned_objects": 0,
                "motion_objects": 0, "checked_files": 0,
                "motion_files": 0, "errors": 0, "remaining_objects": 0}
    non_image = conn.execute(
        """UPDATE files SET is_motion=0, motion_offset=NULL,
                  motion_length=NULL, motion_duration_ms=NULL
            WHERE is_motion IS NULL
              AND mime NOT LIKE 'image/%'
              AND mime<>'application/octet-stream'""").rowcount
    rows = conn.execute(
        """SELECT sha256, MIN(object_path) AS object_path,
                  MIN(mime) AS mime
             FROM files
            WHERE is_motion IS NULL
            GROUP BY sha256
            ORDER BY MIN(created_at), sha256
            LIMIT ?""", (max(0, int(limit)),)).fetchall()
    stats = {"skipped": False, "scanned_objects": 0,
             "motion_objects": 0, "checked_files": 0, "motion_files": 0,
             "non_image_files": int(non_image or 0), "errors": 0}
    for row in rows:
        if deadline is not None and time.monotonic() >= deadline:
            break
        sha256 = row["sha256"]
        object_path = row["object_path"]
        if not object_path or not Path(object_path).is_file():
            stats["errors"] += 1
            continue
        try:
            info = detect(object_path, mime=row["mime"])
        except Exception:
            stats["errors"] += 1
            continue
        is_motion, offset, length, duration = motion_values(info)
        cursor = conn.execute(
            """UPDATE files SET is_motion=?, motion_offset=?,
                      motion_length=?, motion_duration_ms=?
                WHERE sha256=? AND is_motion IS NULL""",
            (is_motion, offset, length, duration, sha256))
        stats["scanned_objects"] += 1
        stats["checked_files"] += int(cursor.rowcount or 0)
        if info is not None:
            stats["motion_objects"] += 1
            stats["motion_files"] += int(cursor.rowcount or 0)
    remaining = conn.execute(
        """SELECT COUNT(DISTINCT sha256) AS c FROM files
            WHERE is_motion IS NULL""").fetchone()["c"]
    stats["remaining_objects"] = int(remaining or 0)
    return stats
