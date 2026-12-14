"""Generador QR local sin dependencias (1.29.0, clúster).

Puerto fiel del codificador ya probado en la APK
(``sharing/QrCode.kt``): modo byte UTF-8, corrección M, versiones
1-10, máscara por penalización estándar. El servidor lo usa para
servir la imagen QR de unión de nodo (PNG/SVG) sin Pillow ni red.
Puro y testeable: ``encode`` devuelve la matriz sin zona tranquila.
"""
from __future__ import annotations

import struct
import zlib

_ECC_PER_BLOCK = (-1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26)
_NUM_BLOCKS = (-1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5)
_ALIGNMENT = (
    (), (), (6, 18), (6, 22), (6, 26), (6, 30), (6, 34),
    (6, 22, 38), (6, 24, 42), (6, 26, 46), (6, 28, 50),
)


class QrMatrix:
    def __init__(self, version: int, modules: list[list[bool]]):
        self.version = version
        self.modules = modules

    @property
    def size(self) -> int:
        return len(self.modules)

    def dark(self, x: int, y: int) -> bool:
        return self.modules[y][x]


def _raw_data_modules(version: int) -> int:
    result = (16 * version + 128) * version + 64
    if version >= 2:
        num_align = version // 7 + 2
        result -= (25 * num_align - 10) * num_align - 55
        if version >= 7:
            result -= 36
    return result


def _data_capacity_bits(version: int) -> int:
    raw_codewords = _raw_data_modules(version) // 8
    data_codewords = raw_codewords - _ECC_PER_BLOCK[version] * _NUM_BLOCKS[version]
    return data_codewords * 8


def encode(text: str) -> QrMatrix:
    data = text.encode("utf-8")
    for version in range(1, 11):
        capacity_bits = _data_capacity_bits(version)
        count_bits = 8 if version <= 9 else 16
        if 4 + count_bits + len(data) * 8 <= capacity_bits:
            return _encode_version(data, version)
    raise ValueError("Texto demasiado largo para QR local (máx. versión 10-M)")


def _encode_version(data: bytes, version: int) -> QrMatrix:
    codewords = _data_codewords_with_ecc(data, version)
    best = None
    best_penalty = None
    for mask in range(8):
        modules = _draw_matrix(version, codewords, mask)
        penalty = _penalty_score(modules)
        if best_penalty is None or penalty < best_penalty:
            best_penalty = penalty
            best = modules
    return QrMatrix(version, best)


def _data_codewords_with_ecc(data: bytes, version: int) -> bytes:
    capacity_bits = _data_capacity_bits(version)
    bits: list[bool] = []

    def append(value: int, length: int) -> None:
        for i in range(length - 1, -1, -1):
            bits.append(((value >> i) & 1) != 0)

    append(0b0100, 4)  # modo byte
    append(len(data), 8 if version <= 9 else 16)
    for byte in data:
        append(byte, 8)
    append(0, min(4, capacity_bits - len(bits)))
    append(0, (8 - len(bits) % 8) % 8)
    pad = 0xEC
    while len(bits) < capacity_bits:
        append(pad, 8)
        pad ^= 0xEC ^ 0x11
    data_codewords = bytearray(len(bits) // 8)
    for i, bit in enumerate(bits):
        if bit:
            data_codewords[i // 8] |= 0x80 >> (i % 8)
    num_blocks = _NUM_BLOCKS[version]
    ecc_len = _ECC_PER_BLOCK[version]
    raw_codewords = _raw_data_modules(version) // 8
    num_short_blocks = num_blocks - raw_codewords % num_blocks
    short_block_len = raw_codewords // num_blocks
    divisor = _reed_solomon_divisor(ecc_len)
    blocks = []
    offset = 0
    for i in range(num_blocks):
        dat_len = short_block_len - ecc_len + (1 if i >= num_short_blocks else 0)
        block_data = bytes(data_codewords[offset:offset + dat_len])
        offset += dat_len
        ecc = _reed_solomon_remainder(block_data, divisor)
        block = bytearray(short_block_len + 1)
        block[:len(block_data)] = block_data
        block[len(block) - ecc_len:] = ecc
        blocks.append(block)
    result = bytearray()
    for i in range(short_block_len + 1):
        for index, block in enumerate(blocks):
            if i != short_block_len - ecc_len or index >= num_short_blocks:
                result.append(block[i])
    return bytes(result)


def _reed_solomon_divisor(degree: int) -> bytearray:
    result = bytearray(degree)
    result[degree - 1] = 1
    root = 1
    for _ in range(degree):
        for j in range(len(result)):
            result[j] = _reed_solomon_multiply(result[j], root)
            if j + 1 < len(result):
                result[j] ^= result[j + 1]
        root = _reed_solomon_multiply(root, 0x02)
    return result


def _reed_solomon_remainder(data: bytes, divisor: bytearray) -> bytes:
    result = bytearray(len(divisor))
    for byte in data:
        factor = byte ^ result[0]
        del result[0]
        result.append(0)
        for i in range(len(result)):
            result[i] ^= _reed_solomon_multiply(divisor[i], factor)
    return bytes(result)


def _reed_solomon_multiply(x: int, y: int) -> int:
    z = 0
    for i in range(7, -1, -1):
        z = ((z << 1) ^ (0x11D if (z >> 7) != 0 else 0)) & 0x1FF
        if ((y >> i) & 1) != 0:
            z ^= x
    return z & 0xFF


def _draw_matrix(version: int, codewords: bytes, mask: int) -> list[list[bool]]:
    size = version * 4 + 17
    modules = [[False] * size for _ in range(size)]
    function = [[False] * size for _ in range(size)]

    def set_module(x: int, y: int, dark: bool) -> None:
        if 0 <= x < size and 0 <= y < size:
            modules[y][x] = dark
            function[y][x] = True

    for i in range(size):
        set_module(6, i, i % 2 == 0)
        set_module(i, 6, i % 2 == 0)

    def finder(cx: int, cy: int) -> None:
        for dy in range(-4, 5):
            for dx in range(-4, 5):
                dist = max(abs(dx), abs(dy))
                set_module(cx + dx, cy + dy, dist != 2 and dist != 4)

    finder(3, 3)
    finder(size - 4, 3)
    finder(3, size - 4)
    align = _ALIGNMENT[version]
    for i, cy in enumerate(align):
        for j, cx in enumerate(align):
            if not ((i == 0 and j == 0)
                    or (i == 0 and j == len(align) - 1)
                    or (i == len(align) - 1 and j == 0)):
                for dy in range(-2, 3):
                    for dx in range(-2, 3):
                        set_module(cx + dx, cy + dy,
                                   max(abs(dx), abs(dy)) != 1)
    _draw_format_bits(modules, function, mask)
    if version >= 7:
        rem = version
        for _ in range(12):
            rem = (rem << 1) ^ (0x1F25 if (rem >> 11) != 0 else 0)
        bits = (version << 12) | rem
        for i in range(18):
            dark = ((bits >> i) & 1) != 0
            set_module(size - 11 + i % 3, i // 3, dark)
            set_module(i // 3, size - 11 + i % 3, dark)
    bit_index = 0
    total_bits = len(codewords) * 8
    right = size - 1
    while right >= 1:
        if right == 6:
            right = 5
        for vertical in range(size):
            for j in range(2):
                x = right - j
                upward = ((right + 1) & 2) == 0
                y = size - 1 - vertical if upward else vertical
                if not function[y][x]:
                    dark = False
                    if bit_index < total_bits:
                        dark = ((codewords[bit_index // 8]
                                 >> (7 - bit_index % 8)) & 1) != 0
                        bit_index += 1
                    if _mask_bit(mask, x, y):
                        dark = not dark
                    modules[y][x] = dark
        right -= 2
    return modules


def _mask_bit(mask: int, x: int, y: int) -> bool:
    if mask == 0:
        return (x + y) % 2 == 0
    if mask == 1:
        return y % 2 == 0
    if mask == 2:
        return x % 3 == 0
    if mask == 3:
        return (x + y) % 3 == 0
    if mask == 4:
        return (x // 3 + y // 2) % 2 == 0
    if mask == 5:
        return (x * y) % 2 + (x * y) % 3 == 0
    if mask == 6:
        return ((x * y) % 2 + (x * y) % 3) % 2 == 0
    if mask == 7:
        return ((x + y) % 2 + (x * y) % 3) % 2 == 0
    return False


def _draw_format_bits(modules, function, mask: int) -> None:
    size = len(modules)
    data = mask  # nivel M = 0b00
    rem = data
    for _ in range(10):
        rem = (rem << 1) ^ (0x537 if (rem >> 9) != 0 else 0)
    bits = ((data << 10) | rem) ^ 0x5412

    def set_module(x: int, y: int, dark: bool) -> None:
        modules[y][x] = dark
        function[y][x] = True

    def bit(i: int) -> bool:
        return ((bits >> i) & 1) != 0

    for i in range(6):
        set_module(8, i, bit(i))
    set_module(8, 7, bit(6))
    set_module(8, 8, bit(7))
    set_module(7, 8, bit(8))
    for i in range(9, 15):
        set_module(14 - i, 8, bit(i))
    for i in range(8):
        set_module(size - 1 - i, 8, bit(i))
    for i in range(8, 15):
        set_module(8, size - 15 + i, bit(i))
    set_module(8, size - 8, True)


def _penalty_score(modules) -> int:
    size = len(modules)
    result = 0
    for y in range(size):
        result += _run_penalty([modules[y][x] for x in range(size)])
        result += _run_penalty([modules[x][y] for x in range(size)])
    for y in range(size - 1):
        for x in range(size - 1):
            color = modules[y][x]
            if (color == modules[y][x + 1] == modules[y + 1][x]
                    == modules[y + 1][x + 1]):
                result += 3
    finder_like = [True, False, True, True, True, False, True]
    for y in range(size):
        for x in range(size):
            if (x + 7 <= size
                    and [modules[y][x + i] for i in range(7)] == finder_like
                    and (x == 0
                         or (x + 11 <= size and _clear_run(modules, y, x + 7, 4, True))
                         or (x >= 4 and _clear_run(modules, y, x - 4, 4, True)))):
                result += 40
            if (y + 7 <= size
                    and [modules[y + i][x] for i in range(7)] == finder_like
                    and (y == 0
                         or (y + 11 <= size and _clear_run(modules, x, y + 7, 4, False))
                         or (y >= 4 and _clear_run(modules, x, y - 4, 4, False)))):
                result += 40
    dark = sum(row.count(True) for row in modules)
    total = size * size
    k = (abs(dark * 20 - total * 10) + total - 1) // total - 1
    result += max(0, k) * 10
    return result


def _run_penalty(line: list[bool]) -> int:
    result = 0
    run_color = line[0]
    run_length = 1
    for cell in line[1:]:
        if cell == run_color:
            run_length += 1
        else:
            if run_length >= 5:
                result += 3 + (run_length - 5)
            run_color = cell
            run_length = 1
    if run_length >= 5:
        result += 3 + (run_length - 5)
    return result


def _clear_run(modules, fixed: int, start: int, length: int,
               horizontal: bool) -> bool:
    for i in range(length):
        dark = modules[fixed][start + i] if horizontal else modules[start + i][fixed]
        if dark:
            return False
    return True


def render_svg(text: str, *, scale: int = 8, border: int = 4) -> bytes:
    """SVG con zona tranquila; un solo path para los módulos oscuros."""
    matrix = encode(text)
    size = matrix.size + border * 2
    parts = []
    for y in range(matrix.size):
        for x in range(matrix.size):
            if matrix.dark(x, y):
                parts.append(f"M{x + border} {y + border}h1v1h-1z")
    svg = (
        f'<svg xmlns="http://www.w3.org/2000/svg" '
        f'viewBox="0 0 {size} {size}" width="{size * scale}" '
        f'height="{size * scale}" role="img" aria-label="QR NestStore">'
        f'<rect width="{size}" height="{size}" fill="#ffffff"/>'
        f'<path d="{"".join(parts)}" fill="#000000"/></svg>'
    )
    return svg.encode("utf-8")


def render_png(text: str, *, scale: int = 8, border: int = 4) -> bytes:
    """PNG 8-bit grayscale con zona tranquila, solo zlib/struct."""
    matrix = encode(text)
    size = (matrix.size + border * 2) * scale
    raw = bytearray()
    for py in range(size):
        raw.append(0)  # filtro None por fila
        my = py // scale - border
        for px in range(size):
            mx = px // scale - border
            dark = (0 <= mx < matrix.size and 0 <= my < matrix.size
                    and matrix.dark(mx, my))
            raw.append(0 if dark else 255)

    def chunk(kind: bytes, data: bytes) -> bytes:
        return (struct.pack(">I", len(data)) + kind + data
                + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF))

    ihdr = struct.pack(">IIBBBBB", size, size, 8, 0, 0, 0, 0)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr)
            + chunk(b"IDAT", zlib.compress(bytes(raw), 9))
            + chunk(b"IEND", b""))
