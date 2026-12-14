from __future__ import annotations

import struct
from pathlib import Path

from .image_info import parse_image_info

"""Metadatos de detalle (1.14.0), extracción acotada y defensiva.

Dimensiones de imagen (Pillow si está; si no, cabecera PNG/JPEG/WebP),
duración/dimensiones/códec de MP4/MOV leyendo solo cabeceras de cajas
(nunca el archivo entero en RAM) y códec de audio por MIME/extensión.
La ubicación EXIF es opt-in por petición, no se persiste y nunca va
en enlaces compartidos. Todo fallo devuelve None: el detalle sigue.
"""

_AUDIO_CODECS = {
    "audio/mpeg": "MP3", "audio/mp4": "AAC", "audio/x-m4a": "AAC",
    "audio/ogg": "Ogg Vorbis", "audio/opus": "Opus",
    "audio/flac": "FLAC", "audio/x-flac": "FLAC", "audio/wav": "WAV",
    "audio/x-wav": "WAV", "audio/aac": "AAC",
}
_VIDEO_CODECS = {
    "avc1": "H.264", "avc3": "H.264", "hvc1": "H.265", "hev1": "H.265",
    "mp4v": "MPEG-4", "vp09": "VP9", "av01": "AV1", "mjpeg": "MJPEG",
}


def _image_dimensions(path: Path):
    try:
        from PIL import Image, ImageOps
        with Image.open(path) as image:
            image = ImageOps.exif_transpose(image)
            width, height = image.size
        if width > 0 and height > 0:
            return int(width), int(height)
    except Exception:
        pass
    try:
        with path.open("rb") as handle:
            data = handle.read(2 * 1024 * 1024)
        info = parse_image_info(data)
        return info.width, info.height
    except Exception:
        return None


def _iter_boxes(handle, start: int, end: int, depth: int = 0):
    """Cajas ISO-BMFF (size,type) sin cargar payloads grandes."""
    if depth > 6:
        return
    offset = start
    while offset + 8 <= end:
        handle.seek(offset)
        header = handle.read(8)
        if len(header) < 8:
            return
        size, box_type = struct.unpack(">I4s", header)
        header_size = 8
        if size == 1:
            raw = handle.read(8)
            if len(raw) < 8:
                return
            size = struct.unpack(">Q", raw)[0]
            header_size = 16
        elif size == 0:
            size = end - offset
        if size < header_size or offset + size > end + 8:
            return
        yield box_type.decode("latin1"), offset + header_size, \
            min(offset + size, end)
        offset += size


def _mp4_info(path: Path) -> dict:
    result: dict = {}
    try:
        file_size = path.stat().st_size
        with path.open("rb") as handle:
            for box_type, start, end in _iter_boxes(handle, 0, file_size):
                if box_type != "moov":
                    continue
                for child, cstart, cend in _iter_boxes(
                        handle, start, end, 1):
                    if child == "mvhd":
                        handle.seek(cstart)
                        data = handle.read(min(32, cend - cstart))
                        if len(data) >= 20:
                            version = data[0]
                            if version == 1 and len(data) >= 32:
                                timescale, duration = struct.unpack(
                                    ">IQ", data[20:32])
                            else:
                                timescale, duration = struct.unpack(
                                    ">II", data[12:20])
                            if timescale > 0 and duration > 0:
                                result["duration_ms"] = int(
                                    duration * 1000 // timescale)
                    elif child == "trak":
                        _mp4_track(handle, cstart, cend, result)
                break
    except Exception:
        return {}
    return result


def _mp4_track(handle, start: int, end: int, result: dict) -> None:
    for box_type, bstart, bend in _iter_boxes(handle, start, end, 2):
        if box_type == "tkhd":
            # width/height fixed-point 16.16 al final de tkhd.
            if bend - bstart >= 8:
                handle.seek(bend - 8)
                raw = handle.read(8)
                if len(raw) == 8:
                    width, height = struct.unpack(">II", raw)
                    width, height = width >> 16, height >> 16
                    if width > 0 and height > 0 and \
                            width * height > (result.get("width", 0)
                                              * result.get("height", 0)):
                        result["width"] = int(width)
                        result["height"] = int(height)
        elif box_type == "mdia":
            for sub, sstart, send in _iter_boxes(
                    handle, bstart, bend, 3):
                if sub == "minf":
                    for leaf, lstart, lend in _iter_boxes(
                            handle, sstart, send, 4):
                        if leaf == "stbl":
                            _mp4_stbl(handle, lstart, lend, result)


def _mp4_stbl(handle, start: int, end: int, result: dict) -> None:
    for box_type, bstart, bend in _iter_boxes(handle, start, end, 5):
        if box_type != "stsd" or bend - bstart < 16:
            continue
        handle.seek(bstart + 8)  # version/flags + entry_count
        entry = handle.read(8)
        if len(entry) == 8:
            codec = entry[4:8].decode("latin1")
            label = _VIDEO_CODECS.get(codec)
            if label and "codec" not in result:
                result["codec"] = label


def extract_media_info(path, *, name: str = "", mime: str = "") -> dict:
    """{width,height,duration_ms,codec} con nulos si se desconocen."""
    info = {"width": None, "height": None, "duration_ms": None,
            "codec": None}
    target = Path(path) if path else None
    if target is None or not target.is_file():
        return info
    mime = (mime or "").lower()
    ext = Path(name).suffix.lower().lstrip(".")
    try:
        if mime.startswith("image/"):
            dims = _image_dimensions(target)
            if dims:
                info["width"], info["height"] = dims
            info["codec"] = mime.split("/", 1)[1].upper() or None
        elif mime.startswith("video/") or ext in ("mp4", "mov", "m4v"):
            info.update(_mp4_info(target))
            if not info["codec"]:
                info["codec"] = ext.upper() or None
        elif mime.startswith("audio/"):
            info["codec"] = _AUDIO_CODECS.get(mime) or (
                ext.upper() or None)
    except Exception:
        pass
    return info


def extract_exif_location(path) -> dict | None:
    """GPS EXIF solo bajo petición explícita; nunca se persiste.

    Devuelve {latitude, longitude} decimales o None. Requiere Pillow;
    sin Pillow no se inventa ubicación.
    """
    try:
        from PIL import Image
        with Image.open(path) as image:
            exif = image.getexif()
            if not exif:
                return None
            gps = {}
            try:
                gps = dict(exif.get_ifd(0x8825) or {})
            except Exception:
                gps = {}
            if not gps:
                return None

            def decimal(values, ref):
                if not values or len(values) < 3:
                    return None
                degrees = float(values[0]) + float(values[1]) / 60 \
                    + float(values[2]) / 3600
                if str(ref).upper() in ("S", "W"):
                    degrees = -degrees
                return degrees

            latitude = decimal(gps.get(2), gps.get(1, "N"))
            longitude = decimal(gps.get(4), gps.get(3, "E"))
            if latitude is None or longitude is None:
                return None
            if not (-90 <= latitude <= 90 and -180 <= longitude <= 180):
                return None
            if latitude == 0 and longitude == 0:
                return None
            return {"latitude": round(latitude, 6),
                    "longitude": round(longitude, 6)}
    except Exception:
        return None
