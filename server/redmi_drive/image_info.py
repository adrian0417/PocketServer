"""Stdlib-only image header parsing (JPEG/PNG/WebP).

Used to validate client-supplied derivatives without depending on Pillow
being installed in Termux: format sniffing by magic bytes plus dimension
extraction and basic structural checks. When Pillow is available the
derivative service additionally decodes the image to catch corruption
beyond the header; this module never needs it.
"""
from __future__ import annotations

import binascii
import struct
from dataclasses import dataclass


class ImageParseError(ValueError):
    """Magic bytes matched a format but the image is not parseable."""


@dataclass(frozen=True)
class ImageInfo:
    format: str  # "jpeg" | "png" | "webp"
    width: int
    height: int

    @property
    def mime(self) -> str:
        return _FORMATS[self.format][0]

    @property
    def extension(self) -> str:
        return _FORMATS[self.format][1]


# format -> (mime, file extension)
_FORMATS = {
    "jpeg": ("image/jpeg", "jpg"),
    "png": ("image/png", "png"),
    "webp": ("image/webp", "webp"),
}

MIME_TO_FORMAT = {mime: fmt for fmt, (mime, _ext) in _FORMATS.items()}

_PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"


def sniff_format(data: bytes) -> str | None:
    """Return the format implied by the magic bytes, or None."""
    if data[:3] == b"\xff\xd8\xff":
        return "jpeg"
    if data[:8] == _PNG_SIGNATURE:
        return "png"
    if len(data) >= 12 and data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return "webp"
    return None


def parse_image_info(data: bytes) -> ImageInfo:
    """Parse dimensions/structure of a JPEG, PNG or WebP byte string.

    Raises ImageParseError for unknown magic bytes and for images whose
    headers/chunks are truncated or inconsistent. Callers that need to
    distinguish "magic does not match the declared type" (415) from
    "corrupt image" (422) should call sniff_format first.
    """
    fmt = sniff_format(data)
    if fmt is None:
        raise ImageParseError("Formato de imagen no reconocido")
    parser = {"jpeg": _parse_jpeg, "png": _parse_png, "webp": _parse_webp}[fmt]
    width, height = parser(data)
    if width <= 0 or height <= 0:
        raise ImageParseError("Dimensiones de imagen no válidas")
    return ImageInfo(format=fmt, width=width, height=height)


def _parse_png(data: bytes) -> tuple[int, int]:
    # Walk every chunk: bounds + CRC, IHDR first, IEND required. This
    # catches truncated/corrupt PNGs without decoding IDAT.
    offset = len(_PNG_SIGNATURE)
    width = height = None
    seen_iend = False
    first = True
    while offset < len(data):
        if offset + 8 > len(data):
            raise ImageParseError("PNG truncado (cabecera de chunk incompleta)")
        length = struct.unpack(">I", data[offset:offset + 4])[0]
        chunk_type = data[offset + 4:offset + 8]
        end = offset + 8 + length + 4  # header + payload + CRC
        if end > len(data):
            raise ImageParseError("PNG truncado (chunk incompleto)")
        payload = data[offset + 8:offset + 8 + length]
        expected_crc = struct.unpack(">I", data[offset + 8 + length:end])[0]
        if binascii.crc32(chunk_type + payload) & 0xFFFFFFFF != expected_crc:
            raise ImageParseError(f"PNG corrupto (CRC de {chunk_type!r})")
        if first and chunk_type != b"IHDR":
            raise ImageParseError("PNG sin IHDR inicial")
        first = False
        if chunk_type == b"IHDR":
            if length != 13:
                raise ImageParseError("IHDR de PNG no válido")
            width, height = struct.unpack(">II", payload[:8])
        elif chunk_type == b"IEND":
            seen_iend = True
            break
        offset = end
    if width is None or not seen_iend:
        raise ImageParseError("PNG incompleto (falta IHDR o IEND)")
    return width, height


# Start-of-frame markers carrying dimensions (all SOFn except DHT/JPG/DAC).
_JPEG_SOF = {0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7,
             0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF}
_JPEG_STANDALONE = {0x01, 0xD8, 0xD9} | set(range(0xD0, 0xD8))


def _parse_jpeg(data: bytes) -> tuple[int, int]:
    offset = 2  # skip SOI (FF D8); sniffing already saw FF D8 FF
    width = height = None
    while offset < len(data):
        # Markers are FF-prefixed; encoders may pad with extra FF bytes.
        if data[offset] != 0xFF:
            raise ImageParseError("JPEG corrupto (se esperaba un marcador)")
        while offset < len(data) and data[offset] == 0xFF:
            offset += 1
        if offset >= len(data):
            break
        marker = data[offset]
        offset += 1
        if marker == 0x00:
            continue  # stuffed FF inside scan data; should not appear here
        if marker in _JPEG_STANDALONE:
            if marker == 0xD9:  # EOI before any frame/scan
                break
            continue
        if offset + 2 > len(data):
            raise ImageParseError("JPEG truncado (longitud de segmento)")
        segment_length = struct.unpack(">H", data[offset:offset + 2])[0]
        if segment_length < 2 or offset + segment_length > len(data):
            raise ImageParseError("JPEG truncado (segmento incompleto)")
        if marker in _JPEG_SOF:
            if segment_length < 7:
                raise ImageParseError("Segmento SOF de JPEG no válido")
            # payload: precision(1), height(2), width(2)
            height, width = struct.unpack(">HH", data[offset + 3:offset + 7])
        elif marker == 0xDA:  # SOS: entropy-coded data follows
            if width is None:
                raise ImageParseError("JPEG sin SOF antes del escaneo")
            return width, height
        offset += segment_length
    raise ImageParseError("JPEG incompleto (sin SOF/SOS)")


def _parse_webp(data: bytes) -> tuple[int, int]:
    riff_size = struct.unpack("<I", data[4:8])[0]
    riff_end = 8 + riff_size
    if riff_end > len(data):
        raise ImageParseError("WebP truncado (RIFF más grande que el cuerpo)")
    offset = 12
    while offset + 8 <= riff_end:
        chunk_type = data[offset:offset + 4]
        chunk_size = struct.unpack("<I", data[offset + 4:offset + 8])[0]
        payload_start = offset + 8
        payload_end = payload_start + chunk_size
        if payload_end > riff_end:
            raise ImageParseError("WebP truncado (chunk incompleto)")
        payload = data[payload_start:payload_end]
        if chunk_type == b"VP8X":
            if chunk_size < 10:
                raise ImageParseError("VP8X de WebP no válido")
            width = int.from_bytes(payload[4:7], "little") + 1
            height = int.from_bytes(payload[7:10], "little") + 1
            return width, height
        if chunk_type == b"VP8L":
            if chunk_size < 5 or payload[0] != 0x2F:
                raise ImageParseError("VP8L de WebP no válido")
            bits = int.from_bytes(payload[1:5], "little")
            return (bits & 0x3FFF) + 1, ((bits >> 14) & 0x3FFF) + 1
        if chunk_type == b"VP8 ":
            if chunk_size < 10 or payload[3:6] != b"\x9d\x01\x2a":
                raise ImageParseError("VP8 de WebP no válido")
            width = struct.unpack("<H", payload[6:8])[0] & 0x3FFF
            height = struct.unpack("<H", payload[8:10])[0] & 0x3FFF
            return width, height
        offset = payload_end + (chunk_size % 2)  # chunks are even-aligned
    raise ImageParseError("WebP sin chunk de imagen (VP8/VP8L/VP8X)")
