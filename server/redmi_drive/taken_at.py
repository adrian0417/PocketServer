"""Fecha de captura (``taken_at``) y su fuente (``taken_source``).

Servidor 1.10.1 / schema v5. Este módulo es la única fuente de verdad
para:

- prioridades de fuente (una fuente solo sustituye a otra de prioridad
  estrictamente menor; nunca se sobrescribe una fuente >=),
- la fuente efectiva que serializa la API (``capture`` legacy cuando
  hay ``taken_at`` sin fuente almacenada, ``upload`` cuando no hay
  fecha de captura),
- extracción acotada de la fecha original desde el objeto almacenado:
  EXIF (Pillow opcional), contenedor MP4/MOV (``mvhd``/``tkhd``, UTC),
  PDF ``CreationDate`` y nombre de archivo conservador.

Zona horaria: EXIF sin offset y el nombre de archivo no llevan zona;
se interpretan en la hora local del servidor (``time.mktime``, con el
DST de esa fecha). En el Redmi eso es la zona configurada en Android/
Termux; documentado en README. EXIF con ``OffsetTimeOriginal``/
``OffsetTimeDigitized``, el contenedor MP4/MOV y un PDF con offset/Z
son instantes absolutos y no dependen de la zona del servidor.

Ningún parser modifica el original: solo abre en lectura, no decodifica
la imagen (Pillow lee la cabecera/EXIF) y los escaneos de vídeo/PDF
están acotados en bytes y en número de cajas. Todo candidato se valida
en ``1990-01-01T00:00:00Z .. ahora+48h`` (ver ``validation``).
"""
from __future__ import annotations

import re
import struct
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path

from .validation import is_valid_taken_at

try:
    from PIL import Image
except Exception:  # Pillow opcional (HEIC/WebP según build de Pillow)
    Image = None

# Prioridades: exif/mediastore 100, container/pdf 90, date_modified 50,
# filename 20, upload/none 0. ``capture`` es la fuente legacy (taken_at
# anterior a schema v5, origen desconocido pero de captura: cliente o
# EXIF), así que se protege como 100 y nunca se sobrescribe.
TAKEN_SOURCE_PRIORITY = {
    "exif": 100,
    "mediastore": 100,
    "capture": 100,
    "container": 90,
    "pdf": 90,
    "date_modified": 50,
    "filename": 20,
    "upload": 0,
    "none": 0,
}

# Fuentes que pueden almacenarse en files.taken_source/uploads.
STORED_TAKEN_SOURCES = frozenset(
    {"exif", "mediastore", "container", "pdf", "date_modified", "filename"}
)

# Fuentes que el cliente puede declarar en el reconcile por SHA-256.
RECONCILE_TAKEN_SOURCES = frozenset({"mediastore", "date_modified"})


def effective_taken_source(taken_at, stored_source) -> str:
    """Fuente que expone la API para una fila.

    Sin ``taken_at`` no hay fecha de captura: ``upload`` (la timeline
    cae a ``created_at``), sea cual sea el valor almacenado. Con
    ``taken_at`` y fuente almacenada conocida se devuelve la real; con
    ``taken_at`` sin fuente (legacy pre-v5) o con una fuente desconocida
    se devuelve ``capture``.
    """
    if taken_at is None:
        return "upload"
    if stored_source in TAKEN_SOURCE_PRIORITY and stored_source not in (
            "upload", "none"):
        return stored_source
    return "capture"


def taken_source_priority(taken_at, stored_source) -> int:
    """Prioridad efectiva de la fecha actual de una fila.

    0 sin fecha y también con una fecha fuera del rango válido
    (legacy anterior a 1.10.1 pudo guardar un EXIF de 1970): una fecha
    corrupta no bloquea su sustitución por cualquier candidato válido.
    """
    if taken_at is None or not is_valid_taken_at(taken_at):
        return 0
    return TAKEN_SOURCE_PRIORITY[effective_taken_source(taken_at, stored_source)]


def candidate_priority(source) -> int:
    return TAKEN_SOURCE_PRIORITY.get(source, 0)


def should_replace(current_taken_at, current_source,
                   candidate_taken_at, candidate_source) -> bool:
    """True si el candidato mejora la fila.

    Solo con prioridad estrictamente mayor, salvo rellenar la fuente
    almacenada cuando el instante ya es el mismo y la fila es legacy
    sin fuente (no cambia la fecha, solo gana procedencia).
    """
    if candidate_taken_at is None or candidate_source not in STORED_TAKEN_SOURCES:
        return False
    current = taken_source_priority(current_taken_at, current_source)
    candidate = candidate_priority(candidate_source)
    if candidate > current:
        return True
    return (
        candidate == current
        and current_taken_at == candidate_taken_at
        and current_source not in STORED_TAKEN_SOURCES
        and current_taken_at is not None
    )


def _valid_epoch(value, *, now: int | None = None) -> int | None:
    if value is None:
        return None
    value = int(value)
    return value if is_valid_taken_at(value, now=now) else None


def _local_epoch(naive: datetime) -> int | None:
    """Hora local del servidor (con DST de la fecha) -> epoch."""
    try:
        return int(time.mktime(naive.timetuple()))
    except (ValueError, OverflowError, OSError):
        return None


def _offset_epoch(naive: datetime, offset: timedelta) -> int:
    aware = naive.replace(tzinfo=timezone(offset))
    return int(aware.timestamp())


# -- EXIF (Pillow) ------------------------------------------------------
# DateTimeOriginal 36867 <-> OffsetTimeOriginal 36881,
# CreateDate/DateTimeDigitized 36868 <-> OffsetTimeDigitized 36882,
# DateTime 306 <-> OffsetTime 36880. Los tags de captura viven en el
# IFD Exif (0x8769); algunos escritores los dejan en el IFD raíz, así
# que se consultan ambos (el IFD Exif manda).
_EXIF_DATE_TAGS = ((36867, 36881), (36868, 36882), (306, 36880))
_EXIF_OFFSET_RE = re.compile(r"^([+-])(\d{2}):(\d{2})$")


def _exif_text(value) -> str | None:
    if value is None:
        return None
    if isinstance(value, bytes):
        value = value.decode("ascii", "ignore")
    text = str(value).strip("\x00").strip()
    return text or None


def _parse_exif_offset(value) -> timedelta | None:
    text = _exif_text(value)
    if not text:
        return None
    match = _EXIF_OFFSET_RE.match(text)
    if not match:
        return None
    hours, minutes = int(match.group(2)), int(match.group(3))
    if hours > 14 or minutes > 59:
        return None
    delta = timedelta(hours=hours, minutes=minutes)
    return delta if match.group(1) == "+" else -delta


def parse_exif_datetime(value, offset_value=None, *, now=None) -> int | None:
    """``YYYY:MM:DD HH:MM:SS`` EXIF (+offset opcional) -> epoch válido."""
    text = _exif_text(value)
    if not text:
        return None
    try:
        naive = datetime.strptime(text, "%Y:%m:%d %H:%M:%S")
    except ValueError:
        return None
    offset = _parse_exif_offset(offset_value)
    epoch = _offset_epoch(naive, offset) if offset is not None \
        else _local_epoch(naive)
    return _valid_epoch(epoch, now=now)


def extract_exif_taken_at(path, *, now: int | None = None) -> int | None:
    """Fecha EXIF de una imagen vía Pillow, o None.

    Cubre JPEG/TIFF/PNG/WebP y HEIC/HEIF solo si la build de Pillow
    instalada sabe abrirlos (plugin HEIF); si no, devuelve None y el
    backfill cae al nombre de archivo. No decodifica píxeles.
    """
    if Image is None:
        return None
    try:
        with Image.open(Path(path)) as image:
            exif = image.getexif()
            if not exif:
                return None
            merged = dict(exif)
            try:
                merged.update(dict(exif.get_ifd(0x8769)))
            except Exception:
                pass
    except Exception:
        return None
    for date_tag, offset_tag in _EXIF_DATE_TAGS:
        epoch = parse_exif_datetime(
            merged.get(date_tag), merged.get(offset_tag), now=now)
        if epoch is not None:
            return epoch
    return None


# -- Contenedor MP4/MOV (mvhd/tkhd, stdlib acotado) ---------------------
# creation_time: segundos desde 1904-01-01T00:00:00Z (UTC por spec).
_MP4_EPOCH_OFFSET = 2082844800
_MP4_MAX_BOXES = 512
_MP4_CONTAINER_BOXES = {b"moov", b"trak", b"mdia", b"minf", b"stbl",
                        b"edts", b"dinf", b"udta", b"meta"}


def _mp4_creation_epoch(payload: bytes, *, now=None) -> int | None:
    """mvhd/tkhd: version/flags(4) + creation_time (v0: u32, v1: u64)."""
    if len(payload) < 8:
        return None
    version = payload[0]
    if version == 1:
        if len(payload) < 12:
            return None
        created = struct.unpack(">Q", payload[4:12])[0]
    elif version == 0:
        created = struct.unpack(">I", payload[4:8])[0]
    else:
        return None
    if not created:
        return None
    return _valid_epoch(created - _MP4_EPOCH_OFFSET, now=now)


def extract_container_taken_at(path, *, now: int | None = None) -> int | None:
    """``mvhd`` (preferido) o primer ``tkhd`` válido de un MP4/MOV.

    Recorre cajas buscando (seek) sin leer el contenido multimedia:
    como mucho ``_MP4_MAX_BOXES`` cabeceras y 32 bytes por mvhd/tkhd.
    Tamaños de caja incoherentes con el archivo abortan la rama.
    """
    try:
        size = Path(path).stat().st_size
        handle = Path(path).open("rb")
    except OSError:
        return None
    mvhd = None
    tkhd = None
    boxes = 0
    with handle:
        # Pila de rangos [inicio, fin) por explorar; moov puede ir al
        # final (faststart ausente), así que se busca en todo el archivo
        # pero solo saltando entre cabeceras de caja.
        stack = [(0, size)]
        while stack and boxes < _MP4_MAX_BOXES:
            start, end = stack.pop()
            pos = start
            while pos + 8 <= end and boxes < _MP4_MAX_BOXES:
                boxes += 1
                try:
                    handle.seek(pos)
                    header = handle.read(16)
                except OSError:
                    return mvhd if mvhd is not None else tkhd
                if len(header) < 8:
                    break
                box_size, box_type = struct.unpack(">I4s", header[:8])
                header_size = 8
                if box_size == 1:  # largesize u64
                    if len(header) < 16:
                        break
                    box_size = struct.unpack(">Q", header[8:16])[0]
                    header_size = 16
                elif box_size == 0:  # hasta el fin del contenedor
                    box_size = end - pos
                if box_size < header_size or pos + box_size > end:
                    break  # caja corrupta: no seguir esta rama
                payload_start = pos + header_size
                payload_end = pos + box_size
                if box_type in (b"mvhd", b"tkhd"):
                    try:
                        handle.seek(payload_start)
                        payload = handle.read(min(32, payload_end - payload_start))
                    except OSError:
                        payload = b""
                    epoch = _mp4_creation_epoch(payload, now=now)
                    if box_type == b"mvhd" and mvhd is None:
                        mvhd = epoch
                    elif box_type == b"tkhd" and tkhd is None:
                        tkhd = epoch
                    if mvhd is not None:
                        return mvhd
                elif box_type in _MP4_CONTAINER_BOXES:
                    inner = payload_start + (4 if box_type == b"meta" else 0)
                    if inner < payload_end:
                        stack.append((inner, payload_end))
                pos += box_size
    return mvhd if mvhd is not None else tkhd


# -- PDF CreationDate (escaneo acotado) ---------------------------------
_PDF_SCAN_BYTES = 1024 * 1024  # cabeza + cola; nunca el PDF entero
_PDF_CREATION_RE = re.compile(
    rb"/CreationDate\s*\(\s*D:(\d{4})(\d{2})(\d{2})"
    rb"(?:(\d{2})(?:(\d{2})(?:(\d{2}))?)?)?"
    rb"\s*(Z|[+-]\d{2}'\d{2}'|[+-]\d{2}'?)?\s*\)"
)
_PDF_XMP_RE = re.compile(
    rb"<xmp:CreateDate>\s*(\d{4})-(\d{2})-(\d{2})[T ]"
    rb"(\d{2}):(\d{2}):(\d{2})(?:\.\d+)?\s*(Z|[+-]\d{2}:?\d{2})?\s*</xmp:CreateDate>"
)


def _pdf_epoch(parts, zone: bytes | None, *, now=None) -> int | None:
    year, month, day, hour, minute, second = (
        int(p) if p else 0 for p in parts)
    try:
        naive = datetime(year, month, day, hour, minute, second)
    except ValueError:
        return None
    if not zone:
        return _valid_epoch(_local_epoch(naive), now=now)
    text = zone.decode("ascii", "ignore").replace("'", "").strip()
    if text == "Z":
        return _valid_epoch(_offset_epoch(naive, timedelta(0)), now=now)
    match = re.match(r"^([+-])(\d{2}):?(\d{2})?$", text)
    if not match:
        return _valid_epoch(_local_epoch(naive), now=now)
    hours, minutes = int(match.group(2)), int(match.group(3) or 0)
    if hours > 14 or minutes > 59:
        return None
    delta = timedelta(hours=hours, minutes=minutes)
    if match.group(1) == "-":
        delta = -delta
    return _valid_epoch(_offset_epoch(naive, delta), now=now)


def extract_pdf_taken_at(path, *, now: int | None = None) -> int | None:
    """``/CreationDate (D:...)`` del Info dict o ``xmp:CreateDate``.

    Solo se leen el primer y el último MiB (el Info dict suele ir en el
    trailer, al final; XMP puede ir al principio). Un CreationDate en un
    stream comprimido no se ve: se devuelve None, sin adivinar.
    """
    try:
        target = Path(path)
        size = target.stat().st_size
        with target.open("rb") as handle:
            head = handle.read(min(_PDF_SCAN_BYTES, size))
            tail = b""
            if size > _PDF_SCAN_BYTES:
                handle.seek(max(0, size - _PDF_SCAN_BYTES))
                tail = handle.read(_PDF_SCAN_BYTES)
    except OSError:
        return None
    for chunk in (head, tail):
        if not chunk:
            continue
        match = _PDF_CREATION_RE.search(chunk)
        if match:
            epoch = _pdf_epoch(match.groups()[:6], match.group(7), now=now)
            if epoch is not None:
                return epoch
        match = _PDF_XMP_RE.search(chunk)
        if match:
            epoch = _pdf_epoch(match.groups()[:6], match.group(7), now=now)
            if epoch is not None:
                return epoch
    return None


# -- Nombre de archivo (conservador) ------------------------------------
# Prefijos claros de cámara/captura + fecha/hora completas. Variantes:
# separador _ o - tras el prefijo, fecha YYYYMMDD o YYYY-MM-DD, hora
# HHMMSS o HH-MM-SS, compacto YYYYMMDDHHMMSS, y sufijos tras los
# segundos (milisegundos PXL, _MP, nombre de app en Screenshot, etc.).
# Sin prefijo conocido o sin hora completa no se adivina nada.
_FILENAME_RE = re.compile(
    r"^(?:IMG|VID|PXL|MVIMG|Screenshot)[_-]?"
    r"(?:"
    r"(?P<compact>\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})"
    r"|(?P<date>\d{4})-?(\d{2})-?(\d{2})[_-]"
    r"(?P<hour>\d{2})[-_.]?(\d{2})[-_.]?(\d{2})"
    r")"
    r"(?:\d{3})?(?:\s*\(\d+\))?(?:[._-].*)?$",
    re.IGNORECASE,
)


def extract_filename_taken_at(name, *, now: int | None = None) -> int | None:
    """Fecha del nombre (hora local del servidor) o None."""
    base = Path(str(name or "")).name
    stem = base.rsplit(".", 1)[0] if "." in base else base
    # MVIMG_...MP.jpg / PXL_....MP.jpg: el sufijo compuesto va en el
    # stem; la regex admite sufijo tras los segundos, así que basta el
    # nombre completo sin extensión final. Probar también el nombre
    # entero por si la «extensión» es parte del patrón.
    for candidate in (stem, base):
        match = _FILENAME_RE.match(candidate)
        if not match:
            continue
        groups = [g for g in match.groups() if g is not None]
        if len(groups) != 6:
            continue
        try:
            naive = datetime(*(int(g) for g in groups))
        except ValueError:
            return None
        return _valid_epoch(_local_epoch(naive), now=now)
    return None


# -- Extracción combinada ------------------------------------------------
_IMAGE_EXTENSIONS = {".jpg", ".jpeg", ".png", ".webp", ".heic", ".heif",
                     ".tif", ".tiff", ".gif", ".bmp", ".avif"}
_VIDEO_EXTENSIONS = {".mp4", ".mov", ".m4v", ".3gp", ".3gpp"}


def extract_taken_at(path, *, name: str = "", mime: str = "",
                     now: int | None = None,
                     include_filename: bool = True) -> tuple[int, str] | None:
    """Mejor candidato (epoch, fuente) del objeto, o None.

    Orden por prioridad: EXIF (imagen) > contenedor (vídeo) / PDF >
    nombre de archivo. El tipo se decide por MIME y, si es genérico,
    por la extensión del nombre lógico (el objeto físico no la tiene).
    Un objeto ausente aún puede dar fecha por nombre.
    """
    mime = (mime or "").lower()
    extension = Path(name or "").suffix.lower()
    target = Path(path) if path else None
    exists = bool(target and target.is_file())
    if exists and (mime.startswith("image/") or extension in _IMAGE_EXTENSIONS):
        epoch = extract_exif_taken_at(target, now=now)
        if epoch is not None:
            return epoch, "exif"
    if exists and (mime.startswith("video/") or extension in _VIDEO_EXTENSIONS):
        epoch = extract_container_taken_at(target, now=now)
        if epoch is not None:
            return epoch, "container"
    if exists and (mime == "application/pdf" or extension == ".pdf"):
        epoch = extract_pdf_taken_at(target, now=now)
        if epoch is not None:
            return epoch, "pdf"
    if include_filename:
        epoch = extract_filename_taken_at(name, now=now)
        if epoch is not None:
            return epoch, "filename"
    return None
