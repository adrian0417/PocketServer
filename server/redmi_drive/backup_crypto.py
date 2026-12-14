"""Cifrado de paquetes de backup (bloque C3, 1.21.0), solo stdlib.

Formato ``RDBK1`` en streaming, pensado para Termux/Redmi y para la
APK (misma construcción en Kotlin, sin dependencias):

- Cabecera: una línea JSON (``magic``, ``kdf``, ``iterations``,
  ``salt``/``nonce`` en base64, ``chunk_size``, nombre original).
- Claves: PBKDF2-HMAC-SHA256(frase, salt, iteraciones, 64 B) ->
  clave de cifrado (32 B) + clave MAC (32 B) independientes.
- Flujo: bloques de 64 KiB; keystream = HMAC-SHA256(clave_cifrado,
  nonce || contador_global_de_bloque_32B) en modo contador (PRF),
  XOR con el texto plano. Cada chunk lleva su MAC
  HMAC-SHA256(clave_mac, cabecera_hash || índice || longitud ||
  ciphertext) (encrypt-then-MAC): cualquier alteración, reordenación
  o truncado se detecta al verificar/descifrar.
- Chunk final vacío autenticado: un truncado que elimine chunks
  enteros también se detecta (falta el marcador final).

La frase NUNCA se almacena ni se registra: vive solo en la petición
que cifra/verifica y en la memoria del proceso durante la operación.
Perder la frase = paquete irrecuperable; no hay puerta trasera.

Nota honesta: es una construcción propia con primitivas estándar
(HMAC/PBKDF2 de hashlib, aceleradas en C), no un AEAD normalizado
tipo AES-GCM/ChaCha20-Poly1305, porque la stdlib de Python no trae
ninguno y el Redmi no debe cargar dependencias nativas. La
construcción (PRF en contador + EtM por chunk con salt/nonce únicos
por paquete) es criptográficamente sólida si la frase es fuerte.
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import struct

MAGIC = "RDBK1"
CHUNK_SIZE = 64 * 1024
DEFAULT_ITERATIONS = 310_000  # PBKDF2-HMAC-SHA256; ~0,2-1 s en Redmi
MIN_PASSPHRASE = 12
_MAX_HEADER = 4096


class BackupCryptoError(ValueError):
    """Frase incorrecta o paquete cifrado alterado/truncado."""


def validate_passphrase(value) -> str:
    if not isinstance(value, str) or len(value) < MIN_PASSPHRASE:
        raise BackupCryptoError(
            f"La frase de backup debe tener al menos {MIN_PASSPHRASE} "
            "caracteres; no se almacena en ningún sitio")
    if len(value) > 512:
        raise BackupCryptoError("Frase de backup demasiado larga")
    return value


def _derive(passphrase: str, salt: bytes, iterations: int):
    material = hashlib.pbkdf2_hmac(
        "sha256", passphrase.encode("utf-8"), salt, iterations, dklen=64)
    return material[:32], material[32:]


def _keystream(enc_key: bytes, nonce: bytes, start_block: int,
               length: int) -> bytes:
    out = bytearray()
    block = start_block
    while len(out) < length:
        out += hmac.new(enc_key, nonce + struct.pack(">Q", block),
                        hashlib.sha256).digest()
        block += 1
    return bytes(out[:length])


def _xor(data: bytes, stream: bytes) -> bytes:
    return (int.from_bytes(data, "little")
            ^ int.from_bytes(stream, "little")).to_bytes(len(data), "little")


def _chunk_mac(mac_key: bytes, header_hash: bytes, index: int,
               ciphertext: bytes) -> bytes:
    return hmac.new(
        mac_key,
        header_hash + struct.pack(">QI", index, len(ciphertext))
        + ciphertext,
        hashlib.sha256).digest()


def encrypt_stream(src, dst, passphrase: str, *,
                   original_name: str = "",
                   iterations: int = DEFAULT_ITERATIONS) -> dict:
    """Cifra src->dst en streaming. Devuelve metadatos sin secretos."""
    validate_passphrase(passphrase)
    salt = os.urandom(16)
    nonce = os.urandom(16)
    header = {
        "magic": MAGIC, "version": 1, "kdf": "pbkdf2-hmac-sha256",
        "iterations": int(iterations),
        "salt": base64.b64encode(salt).decode(),
        "nonce": base64.b64encode(nonce).decode(),
        "chunk_size": CHUNK_SIZE, "original_name": original_name[:200],
    }
    header_line = (json.dumps(header, separators=(",", ":"))
                   .encode() + b"\n")
    header_hash = hashlib.sha256(header_line).digest()
    enc_key, mac_key = _derive(passphrase, salt, int(iterations))
    dst.write(header_line)
    index = 0
    block = 0
    plain_bytes = 0
    plain_hash = hashlib.sha256()
    while True:
        chunk = src.read(CHUNK_SIZE)
        if not chunk:
            break
        plain_hash.update(chunk)
        plain_bytes += len(chunk)
        stream = _keystream(enc_key, nonce, block, len(chunk))
        block += (len(chunk) + 31) // 32
        ciphertext = _xor(chunk, stream)
        dst.write(struct.pack(">I", len(ciphertext)))
        dst.write(_chunk_mac(mac_key, header_hash, index, ciphertext))
        dst.write(ciphertext)
        index += 1
    # Marcador final vacío autenticado (detecta truncados limpios).
    dst.write(struct.pack(">I", 0))
    dst.write(_chunk_mac(mac_key, header_hash, index, b""))
    return {"format": MAGIC, "iterations": int(iterations),
            "plain_bytes": plain_bytes,
            "plain_sha256": plain_hash.hexdigest(), "chunks": index}


def _read_exact(src, n: int) -> bytes:
    data = src.read(n)
    while len(data) < n:
        more = src.read(n - len(data))
        if not more:
            break
        data += more
    return data


def decrypt_stream(src, dst, passphrase: str) -> dict:
    """Descifra verificando cada MAC. dst puede ser None (solo
    verificar + hash del texto plano, sin escribir nada)."""
    validate_passphrase(passphrase)
    header_line = src.readline(_MAX_HEADER + 1)
    if not header_line.endswith(b"\n") or len(header_line) > _MAX_HEADER:
        raise BackupCryptoError("Cabecera RDBK1 no válida")
    try:
        header = json.loads(header_line)
        if header.get("magic") != MAGIC or header.get("version") != 1:
            raise ValueError
        salt = base64.b64decode(header["salt"], validate=True)
        nonce = base64.b64decode(header["nonce"], validate=True)
        iterations = int(header["iterations"])
        chunk_size = int(header["chunk_size"])
    except Exception:
        raise BackupCryptoError("Cabecera RDBK1 no válida") from None
    if not (10_000 <= iterations <= 5_000_000) or len(salt) < 16 \
            or len(nonce) < 16 or not (1024 <= chunk_size <= 4 << 20):
        raise BackupCryptoError("Parámetros RDBK1 fuera de rango")
    header_hash = hashlib.sha256(header_line).digest()
    enc_key, mac_key = _derive(passphrase, salt, iterations)
    index = 0
    block = 0
    plain_bytes = 0
    plain_hash = hashlib.sha256()
    while True:
        raw_len = _read_exact(src, 4)
        if len(raw_len) < 4:
            raise BackupCryptoError(
                "Paquete truncado: falta el marcador final")
        (length,) = struct.unpack(">I", raw_len)
        if length > chunk_size:
            raise BackupCryptoError("Chunk RDBK1 demasiado grande")
        mac = _read_exact(src, 32)
        ciphertext = _read_exact(src, length) if length else b""
        if len(mac) < 32 or len(ciphertext) < length:
            raise BackupCryptoError("Paquete truncado")
        expected = _chunk_mac(mac_key, header_hash, index, ciphertext)
        if not hmac.compare_digest(mac, expected):
            raise BackupCryptoError(
                "Verificación fallida: frase incorrecta o paquete "
                "alterado (no se ha restaurado nada)")
        if length == 0:
            if src.read(1):
                raise BackupCryptoError("Datos tras el marcador final")
            break
        stream = _keystream(enc_key, nonce, block, length)
        block += (length + 31) // 32
        plain = _xor(ciphertext, stream)
        plain_hash.update(plain)
        plain_bytes += length
        if dst is not None:
            dst.write(plain)
        index += 1
    return {"format": MAGIC, "iterations": iterations,
            "plain_bytes": plain_bytes,
            "plain_sha256": plain_hash.hexdigest(), "chunks": index,
            "original_name": str(header.get("original_name") or "")}
