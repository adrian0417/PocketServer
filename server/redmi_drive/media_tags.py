"""Metadatos de audio y texto de documentos (1.32.0, fase 4 bloque D).

Extracción acotada y defensiva, sin dependencias: ID3v2 (MP3),
Vorbis comment + picture (FLAC/OGG), átomos iTunes básicos (M4A/MP4)
y texto de documentos (texto plano, RTF, OOXML zip, PDF simple).
Nunca se carga el archivo entero: cabeceras acotadas y, para OOXML,
solo las entradas XML de texto con tope de bytes descomprimidos.
Todo fallo devuelve vacío: la biblioteca sigue funcionando sin tags.
"""
from __future__ import annotations

import html
import re
import struct
import zipfile
import zlib
from pathlib import Path

MAX_TAG_BYTES = 2 * 1024 * 1024
MAX_COVER_BYTES = 4 * 1024 * 1024
MAX_DOC_TEXT = 256 * 1024
MAX_OOXML_XML = 4 * 1024 * 1024

AUDIO_EXTS = ("mp3", "m4a", "aac", "ogg", "opus", "flac", "wav", "wma")
DOCUMENT_EXTS = ("pdf", "txt", "md", "markdown", "csv", "json", "log",
                 "rtf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
                 "odt", "ods", "odp")
TEXT_EDITABLE_EXTS = ("txt", "md", "markdown", "csv", "json", "log")
_DOC_MIMES = {
    "application/pdf", "application/msword",
    "application/vnd.openxmlformats-officedocument."
    "wordprocessingml.document",
    "application/vnd.ms-excel",
    "application/vnd.openxmlformats-officedocument."
    "spreadsheetml.sheet",
    "application/vnd.ms-powerpoint",
    "application/vnd.openxmlformats-officedocument."
    "presentationml.presentation",
    "application/rtf", "text/rtf",
    "application/vnd.oasis.opendocument.text",
    "application/vnd.oasis.opendocument.spreadsheet",
    "application/vnd.oasis.opendocument.presentation",
}


def ext_of(name: str) -> str:
    return Path(str(name or "")).suffix.lower().lstrip(".")


def is_audio(name: str, mime: str) -> bool:
    return (mime or "").startswith("audio/") or ext_of(name) in AUDIO_EXTS


def is_document(name: str, mime: str) -> bool:
    mime = (mime or "").lower()
    return (mime in _DOC_MIMES or mime.startswith("text/")
            or ext_of(name) in DOCUMENT_EXTS)


def is_text_editable(name: str, mime: str) -> bool:
    return ext_of(name) in TEXT_EDITABLE_EXTS or (
        (mime or "").startswith("text/")
        and ext_of(name) not in ("html", "htm", "xml"))


def _clean(value, limit=300) -> str:
    text = re.sub(r"\s+", " ", str(value or "")).strip("\x00 ")
    return text[:limit]


def _int_prefix(value):
    match = re.match(r"\s*(\d+)", str(value or ""))
    return int(match.group(1)) if match else None


def _year(value):
    match = re.search(r"(19|20)\d{2}", str(value or ""))
    return int(match.group(0)) if match else None


def empty_tags(source="") -> dict:
    return {"title": "", "artist": "", "album": "", "album_artist": "",
            "track_no": None, "disc_no": None, "year": None,
            "genre": "", "duration_ms": None, "has_cover": False,
            "cover_mime": None, "source": source}


# -- ID3v2 -------------------------------------------------------------

_ID3_FRAMES = {
    "TIT2": "title", "TPE1": "artist", "TALB": "album",
    "TPE2": "album_artist", "TCON": "genre",
}
_ID3_ENCODINGS = {0: "latin-1", 1: "utf-16", 2: "utf-16-be",
                  3: "utf-8"}


def _id3_text(payload: bytes) -> str:
    if not payload:
        return ""
    encoding = _ID3_ENCODINGS.get(payload[0], "latin-1")
    try:
        return _clean(payload[1:].decode(encoding, "replace")
                      .split("\x00")[0])
    except Exception:
        return ""


def _parse_id3(data: bytes):
    """(tags, cover_bytes|None, cover_mime|None) desde cabecera ID3v2."""
    tags = empty_tags("id3")
    cover = cover_mime = None
    if len(data) < 10 or data[:3] != b"ID3":
        return tags, cover, cover_mime
    major = data[3]
    size = 0
    for byte in data[6:10]:
        size = (size << 7) | (byte & 0x7F)
    end = min(len(data), 10 + size)
    offset = 10
    while offset + 10 <= end:
        frame_id = data[offset:offset + 4].decode("latin-1", "replace")
        if not frame_id.strip("\x00") or not frame_id.isalnum():
            break
        if major >= 4:
            frame_size = 0
            for byte in data[offset + 4:offset + 8]:
                frame_size = (frame_size << 7) | (byte & 0x7F)
        else:
            frame_size = struct.unpack(
                ">I", data[offset + 4:offset + 8])[0]
        start = offset + 10
        stop = min(end, start + frame_size)
        payload = data[start:stop]
        if frame_id in _ID3_FRAMES:
            tags[_ID3_FRAMES[frame_id]] = _id3_text(payload)
        elif frame_id == "TRCK":
            tags["track_no"] = _int_prefix(_id3_text(payload))
        elif frame_id == "TPOS":
            tags["disc_no"] = _int_prefix(_id3_text(payload))
        elif frame_id in ("TYER", "TDRC", "TDOR"):
            tags["year"] = _year(_id3_text(payload))
        elif frame_id == "TLEN":
            tags["duration_ms"] = _int_prefix(_id3_text(payload))
        elif frame_id == "APIC" and payload and cover is None:
            cover, cover_mime = _parse_apic(payload)
        offset = start + frame_size
        if frame_size <= 0:
            break
    tags["has_cover"] = cover is not None
    tags["cover_mime"] = cover_mime
    return tags, cover, cover_mime


def _parse_apic(payload: bytes):
    try:
        encoding = payload[0]
        mime_end = payload.index(b"\x00", 1)
        mime = payload[1:mime_end].decode("latin-1", "replace")
        pos = mime_end + 2  # mime\0 + picture type
        if encoding in (1, 2):
            desc_end = payload.index(b"\x00\x00", pos)
            pos = desc_end + 2
            if (pos - desc_end) % 2:
                pos += 1
        else:
            pos = payload.index(b"\x00", pos) + 1
        image = payload[pos:]
        if 0 < len(image) <= MAX_COVER_BYTES:
            return image, mime or "image/jpeg"
    except Exception:
        pass
    return None, None


# -- FLAC / Vorbis -----------------------------------------------------

_VORBIS_KEYS = {
    "title": "title", "artist": "artist", "album": "album",
    "albumartist": "album_artist", "album artist": "album_artist",
    "genre": "genre",
}


def _apply_vorbis(tags: dict, comments: list[bytes]) -> None:
    for raw in comments:
        try:
            key, _, value = raw.decode("utf-8", "replace").partition("=")
        except Exception:
            continue
        key = key.strip().lower()
        value = _clean(value)
        if key in _VORBIS_KEYS and value:
            tags[_VORBIS_KEYS[key]] = value
        elif key == "tracknumber":
            tags["track_no"] = _int_prefix(value)
        elif key == "discnumber":
            tags["disc_no"] = _int_prefix(value)
        elif key in ("date", "year"):
            tags["year"] = _year(value)


def _parse_flac(data: bytes):
    tags = empty_tags("flac")
    cover = cover_mime = None
    if data[:4] != b"fLaC":
        return tags, cover, cover_mime
    offset = 4
    while offset + 4 <= len(data):
        header = data[offset]
        last = bool(header & 0x80)
        block_type = header & 0x7F
        length = int.from_bytes(data[offset + 1:offset + 4], "big")
        start = offset + 4
        block = data[start:start + length]
        if block_type == 0 and len(block) >= 34:  # STREAMINFO
            packed = int.from_bytes(block[10:18], "big")
            sample_rate = packed >> 44
            total_samples = packed & ((1 << 36) - 1)
            if sample_rate and total_samples:
                tags["duration_ms"] = int(
                    total_samples * 1000 // sample_rate)
        elif block_type == 4 and len(block) >= 8:  # Vorbis comment
            pos = 4 + int.from_bytes(block[:4], "little")
            if pos + 4 <= len(block):
                count = int.from_bytes(block[pos:pos + 4], "little")
                pos += 4
                comments = []
                for _ in range(min(count, 256)):
                    if pos + 4 > len(block):
                        break
                    clen = int.from_bytes(
                        block[pos:pos + 4], "little")
                    pos += 4
                    comments.append(block[pos:pos + clen])
                    pos += clen
                _apply_vorbis(tags, comments)
        elif block_type == 6 and cover is None:  # PICTURE
            cover, cover_mime = _parse_flac_picture(block)
        offset = start + length
        if last or length < 0:
            break
    tags["has_cover"] = cover is not None
    tags["cover_mime"] = cover_mime
    return tags, cover, cover_mime


def _parse_flac_picture(block: bytes):
    try:
        pos = 4
        mime_len = int.from_bytes(block[pos:pos + 4], "big")
        pos += 4
        mime = block[pos:pos + mime_len].decode("latin-1", "replace")
        pos += mime_len
        desc_len = int.from_bytes(block[pos:pos + 4], "big")
        pos += 4 + desc_len + 16  # desc + w/h/depth/colors
        data_len = int.from_bytes(block[pos:pos + 4], "big")
        pos += 4
        image = block[pos:pos + data_len]
        if 0 < len(image) <= MAX_COVER_BYTES:
            return image, mime or "image/jpeg"
    except Exception:
        pass
    return None, None


def _parse_ogg(data: bytes):
    """Vorbis/Opus comment dentro de las primeras páginas Ogg."""
    tags = empty_tags("ogg")
    marker = data.find(b"\x03vorbis")
    header_len = 7
    if marker < 0:
        marker = data.find(b"OpusTags")
        header_len = 8
    if marker < 0:
        return tags, None, None
    pos = marker + header_len
    try:
        vendor_len = int.from_bytes(data[pos:pos + 4], "little")
        pos += 4 + vendor_len
        count = int.from_bytes(data[pos:pos + 4], "little")
        pos += 4
        comments = []
        for _ in range(min(count, 256)):
            clen = int.from_bytes(data[pos:pos + 4], "little")
            pos += 4
            comments.append(data[pos:pos + clen])
            pos += clen
        _apply_vorbis(tags, comments)
    except Exception:
        pass
    return tags, None, None


# -- MP4/M4A átomos iTunes ---------------------------------------------

_MP4_ATOMS = {
    b"\xa9nam": "title", b"\xa9ART": "artist", b"aART": "album_artist",
    b"\xa9alb": "album", b"\xa9gen": "genre",
}


def _iter_atoms(data: bytes, start: int, end: int, depth=0):
    offset = start
    while offset + 8 <= end and depth <= 6:
        size = struct.unpack(">I", data[offset:offset + 4])[0]
        atom = data[offset + 4:offset + 8]
        header = 8
        if size == 1 and offset + 16 <= end:
            size = struct.unpack(">Q", data[offset + 8:offset + 16])[0]
            header = 16
        elif size == 0:
            size = end - offset
        if size < header or offset + size > end + 8:
            return
        yield atom, offset + header, min(offset + size, end)
        offset += size


def _parse_mp4(data: bytes):
    tags = empty_tags("mp4")
    cover = cover_mime = None

    def walk(start, end, depth=0):
        nonlocal cover, cover_mime
        for atom, astart, aend in _iter_atoms(data, start, end, depth):
            if atom in (b"moov", b"udta", b"meta", b"ilst"):
                inner = astart + 4 if atom == b"meta" else astart
                walk(inner, aend, depth + 1)
            elif atom in _MP4_ATOMS or atom in (
                    b"trkn", b"disk", b"\xa9day", b"covr"):
                for child, cstart, cend in _iter_atoms(
                        data, astart, aend, depth + 1):
                    if child != b"data" or cend - cstart < 8:
                        continue
                    payload = data[cstart + 8:cend]
                    if atom in _MP4_ATOMS:
                        tags[_MP4_ATOMS[atom]] = _clean(
                            payload.decode("utf-8", "replace"))
                    elif atom == b"trkn" and len(payload) >= 4:
                        tags["track_no"] = struct.unpack(
                            ">H", payload[2:4])[0] or None
                    elif atom == b"disk" and len(payload) >= 4:
                        tags["disc_no"] = struct.unpack(
                            ">H", payload[2:4])[0] or None
                    elif atom == b"\xa9day":
                        tags["year"] = _year(payload.decode(
                            "utf-8", "replace"))
                    elif atom == b"covr" and cover is None and \
                            0 < len(payload) <= MAX_COVER_BYTES:
                        cover = payload
                        cover_mime = ("image/png"
                                      if payload[:8] == b"\x89PNG\r\n\x1a\n"
                                      else "image/jpeg")

    try:
        walk(0, len(data))
    except Exception:
        pass
    tags["has_cover"] = cover is not None
    tags["cover_mime"] = cover_mime
    return tags, cover, cover_mime


def read_audio_tags(path, *, name="", mime=""):
    """(tags, cover_bytes|None). Lee solo la cabecera acotada."""
    target = Path(path) if path else None
    if target is None or not target.is_file():
        return empty_tags(), None
    try:
        with target.open("rb") as handle:
            data = handle.read(MAX_TAG_BYTES)
    except OSError:
        return empty_tags(), None
    ext = ext_of(name) or ext_of(target.name)
    if data[:3] == b"ID3" or ext == "mp3":
        tags, cover, _ = _parse_id3(data)
    elif data[:4] == b"fLaC" or ext == "flac":
        tags, cover, _ = _parse_flac(data)
    elif data[:4] == b"OggS" or ext in ("ogg", "opus"):
        tags, cover, _ = _parse_ogg(data)
    elif ext in ("m4a", "mp4", "aac") or data[4:8] == b"ftyp":
        tags, cover, _ = _parse_mp4(data)
    else:
        tags, cover = empty_tags(), None
    if not tags["title"]:
        tags["title"] = _clean(Path(name or target.name).stem)
    return tags, cover


# -- Texto de documentos ------------------------------------------------

def _decode_text(data: bytes) -> str:
    for encoding in ("utf-8-sig", "utf-16", "latin-1"):
        try:
            return data.decode(encoding)
        except Exception:
            continue
    return data.decode("utf-8", "replace")


def _rtf_text(data: bytes) -> str:
    text = data.decode("latin-1", "replace")
    text = re.sub(r"\\par[d]?\b", "\n", text)
    text = re.sub(r"\\'[0-9a-fA-F]{2}", " ", text)
    text = re.sub(r"\\[a-zA-Z]+-?\d* ?", "", text)
    return text.replace("{", "").replace("}", "")


def _xml_text(xml: bytes) -> str:
    text = xml.decode("utf-8", "replace")
    text = re.sub(r"</w:p>|</a:p>|</text:p>|</row>", "\n", text)
    text = re.sub(r"<[^>]+>", " ", text)
    return html.unescape(text)


def _ooxml_text(path: Path, ext: str) -> str:
    wanted = {
        "docx": ("word/document.xml",),
        "xlsx": ("xl/sharedStrings.xml",),
        "pptx": tuple(f"ppt/slides/slide{i}.xml" for i in range(1, 65)),
        "odt": ("content.xml",), "ods": ("content.xml",),
        "odp": ("content.xml",),
    }.get(ext, ())
    parts = []
    total = 0
    with zipfile.ZipFile(path) as archive:
        names = set(archive.namelist())
        for entry in wanted:
            if entry not in names:
                continue
            info = archive.getinfo(entry)
            if info.file_size > MAX_OOXML_XML:
                continue
            with archive.open(entry) as handle:
                xml = handle.read(MAX_OOXML_XML)
            chunk = _xml_text(xml)
            parts.append(chunk)
            total += len(chunk)
            if total > MAX_DOC_TEXT:
                break
    return "\n".join(parts)


def _pdf_text(data: bytes) -> str:
    """Texto PDF simple: cadenas Tj/TJ en streams Flate o en claro.

    No es un motor PDF: sin OCR ni layout. Si no extrae nada, el
    visor de la app renderiza páginas y el OCR local (si se activó)
    sigue disponible por búsqueda.
    """
    chunks = []
    for match in re.finditer(rb"stream\r?\n(.*?)endstream", data,
                             re.S):
        raw = match.group(1)
        try:
            raw = zlib.decompress(raw)
        except Exception:
            pass
        for literal in re.finditer(rb"\((?:\\.|[^()\\])*\)\s*Tj",
                                   raw):
            inner = literal.group(0)[1:literal.group(0).rfind(b")")]
            inner = inner.replace(b"\\(", b"(").replace(
                b"\\)", b")").replace(b"\\\\", b"\\")
            chunks.append(inner.decode("latin-1", "replace"))
        for array in re.finditer(rb"\[(.*?)\]\s*TJ", raw, re.S):
            pieces = re.findall(rb"\((?:\\.|[^()\\])*\)",
                                array.group(1))
            chunks.append("".join(
                p[1:-1].decode("latin-1", "replace") for p in pieces))
        if sum(len(c) for c in chunks) > MAX_DOC_TEXT:
            break
    return "\n".join(c for c in chunks if c.strip())


def extract_document_text(path, *, name="", mime="") -> dict:
    """{text, truncated, editable, source} acotado a MAX_DOC_TEXT."""
    target = Path(path) if path else None
    ext = ext_of(name) or (ext_of(target.name) if target else "")
    editable = is_text_editable(name, mime)
    if target is None or not target.is_file():
        return {"text": "", "truncated": False, "editable": editable,
                "source": "missing"}
    text, source = "", "none"
    try:
        if ext in TEXT_EDITABLE_EXTS or (mime or "").startswith("text/"):
            with target.open("rb") as handle:
                data = handle.read(MAX_DOC_TEXT + 1)
            text, source = _decode_text(data), "text"
        elif ext == "rtf" or mime in ("application/rtf", "text/rtf"):
            with target.open("rb") as handle:
                text = _rtf_text(handle.read(MAX_DOC_TEXT * 2))
            source = "rtf"
        elif ext in ("docx", "xlsx", "pptx", "odt", "ods", "odp"):
            text, source = _ooxml_text(target, ext), "ooxml"
        elif ext == "pdf" or mime == "application/pdf":
            with target.open("rb") as handle:
                text = _pdf_text(handle.read(8 * 1024 * 1024))
            source = "pdf"
    except Exception:
        text, source = "", "error"
    text = re.sub(r"[ \t]+", " ", text)
    text = re.sub(r"\n{3,}", "\n\n", text).strip()
    truncated = len(text) > MAX_DOC_TEXT
    return {"text": text[:MAX_DOC_TEXT], "truncated": truncated,
            "editable": editable, "source": source}
