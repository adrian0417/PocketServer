"""Compartir temporal solo LAN (servidor 1.12.0).

Modelo:
- Enlace ``/s/<token>`` con token urlsafe de 32 bytes de entropía.
  En BD solo va su SHA-256; el token en claro se devuelve una vez al
  crear y nunca va a logs (redact_log lo tapa), auditoría ni backups.
- Caducidad cerrada: 15 min / 1 h / 24 h. Límite de descargas
  opcional (1..100). Cada GET de descarga cuenta, incluidos los
  Range parciales; HEAD y ver la página no cuentan.
- Solo descarga del objetivo (archivo, o ZIP en streaming de
  carpeta/álbum). Sin listado del resto del Drive: la página pública
  solo muestra nombre, nº/tamaño y caducidad del objetivo.
- Errores públicos genéricos (404 ``share_unavailable``) para token
  inválido/caducado/revocado/agotado/objetivo borrado: no se distingue
  el motivo. Intentos con token inválido: rate limit por IP (429).
- Enviar el archivo a la papelera o borrar carpeta/álbum revoca sus
  enlaces en la misma transacción; restaurar no los resucita.
- Los enlaces NO viajan en backups: el snapshot elimina ``shares`` y
  restore también, así ningún enlace activo resucita al restaurar.
"""
from __future__ import annotations

import binascii
import hashlib
import hmac
import math
import re
import secrets
import struct
import threading
import time
import uuid
from collections import deque
from dataclasses import dataclass, field
from pathlib import Path

from ..config import Config
from ..db import Database
from ..errors import (ConflictError, NotFoundError, PayloadTooLargeError,
                      RateLimitedError, ValidationError)
from ..http.serializers import share_to_dict
from ..repositories import ActivityRepository, ShareRepository
from ..validation import parse_range

TARGET_TYPES = ("file", "folder", "album")
EXPIRY_SECONDS = (900, 3600, 86400)
_TOKEN_RE = re.compile(r"^[A-Za-z0-9_-]{43,64}$")
_UNSAFE_NAME_RE = re.compile(r'[\\/:*?"<>|\x00-\x1f\x7f]')


def hash_share_token(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def safe_zip_segment(value: str, fallback: str = "archivo") -> str:
    """Un segmento de ruta ZIP seguro: sin separadores ni traversal."""
    leaf = str(value or "").replace("\\", "/").rsplit("/", 1)[-1]
    name = _UNSAFE_NAME_RE.sub("_", leaf).strip()
    name = name.strip(". ")
    if name in {"", ".", ".."}:
        name = fallback
    if len(name) > 120:
        stem, dot, ext = name.rpartition(".")
        if dot and 0 < len(ext) <= 16 and stem:
            name = stem[:120 - len(ext) - 1] + "." + ext
        else:
            name = name[:120]
    return name.strip(". ") or fallback


def dedupe_arcnames(names: list[str]) -> list[str]:
    """Nombres únicos insensibles a mayúsculas: ``a.txt``, ``a (2).txt``."""
    seen: set[str] = set()
    result = []
    for name in names:
        candidate = name
        counter = 2
        while candidate.lower() in seen:
            directory, _, leaf = name.rpartition("/")
            stem, dot, ext = leaf.rpartition(".")
            if dot and stem and len(ext) <= 16:
                leaf = f"{stem} ({counter}).{ext}"
            else:
                leaf = f"{leaf} ({counter})"
            candidate = f"{directory}/{leaf}" if directory else leaf
            counter += 1
        seen.add(candidate.lower())
        result.append(candidate)
    return result


@dataclass
class ZipEntry:
    arcname: str
    path: Path
    size: int
    mtime: int


@dataclass
class ShareTarget:
    """Objetivo resuelto y verificado en disco, listo para servir."""
    share: dict
    kind: str  # "file" | "zip"
    display_name: str
    download_name: str
    mime: str
    total_size: int
    file_count: int
    file_path: Path | None = None
    entries: list[ZipEntry] = field(default_factory=list)


class _AttemptLimiter:
    """Rate limit de tokens inválidos por IP, con bloqueo escalado.

    Separado del limiter de auth: adivinar enlaces no debe bloquear
    la API autenticada ni al revés. Reloj inyectable para tests.
    """

    def __init__(self, config: Config, clock=time.time):
        self.clock = clock
        self.max_failures = max(1, config.share_max_failures)
        self.window = max(1, config.share_window_seconds)
        self.block_base = max(1, config.share_block_base_seconds)
        self.block_max = max(self.block_base, config.share_block_max_seconds)
        self._buckets: dict[str, dict] = {}
        self._lock = threading.Lock()

    def _bucket(self, ip: str) -> dict:
        return self._buckets.setdefault(
            ip or "unknown",
            {"failures": deque(), "blocked_until": 0.0, "blocks": 0})

    def check(self, ip: str) -> None:
        now = self.clock()
        with self._lock:
            if len(self._buckets) > 4096:
                idle = [k for k, b in self._buckets.items()
                        if not b["failures"] and b["blocked_until"] <= now]
                for key in idle:
                    del self._buckets[key]
            bucket = self._bucket(ip)
            while bucket["failures"] and bucket["failures"][0] <= now - self.window:
                bucket["failures"].popleft()
            retry = bucket["blocked_until"] - now
        if retry > 0:
            raise RateLimitedError(
                "Demasiados intentos; espera antes de reintentar",
                retry_after=math.ceil(retry))

    def record_failure(self, ip: str) -> int | None:
        now = self.clock()
        with self._lock:
            bucket = self._bucket(ip)
            while bucket["failures"] and bucket["failures"][0] <= now - self.window:
                bucket["failures"].popleft()
            if bucket["blocked_until"] > now:
                return None
            bucket["failures"].append(now)
            if len(bucket["failures"]) >= self.max_failures:
                bucket["blocks"] += 1
                block = min(self.block_base * (2 ** (bucket["blocks"] - 1)),
                            self.block_max)
                bucket["blocked_until"] = now + block
                bucket["failures"].clear()
                return block
        return None


class ShareService:
    def __init__(self, config: Config, db: Database,
                 shares: ShareRepository, audit=None, clock=time.time,
                 activity=None):
        self.config = config
        self.db = db
        self.shares = shares
        self.audit = audit
        self.activity = activity or ActivityRepository(db)
        self.clock = clock
        self.limiter = _AttemptLimiter(config, clock=clock)

    def _now(self) -> int:
        return int(self.clock())

    def _audit(self, conn, event: str, *, share_id: str, detail: str,
               auth=None, ip: str = "", ts: int | None = None) -> None:
        if event in ("share_create", "share_revoke", "share_download"):
            row = conn.execute(
                "SELECT target_type, target_name FROM shares WHERE id=?",
                (share_id,)).fetchone()
            self.activity.record(
                conn, event=event,
                target_type=row["target_type"] if row else "share",
                target_id=share_id,
                target_name=row["target_name"] if row else None,
                device_id=getattr(auth, "device_id", None),
                created_at=self._now() if ts is None else ts)
        if self.audit is None:
            return
        self.audit.record(
            conn, event=event,
            device_id=getattr(auth, "device_id", None), ip=ip or None,
            detail=f"share_id={share_id} {detail}".strip(),
            created_at=self._now() if ts is None else ts)

    # -- API autenticada (scope drive) --------------------------------
    def create_share(self, payload: dict, *, auth=None, ip: str = "") -> dict:
        unknown = set(payload) - {"target_type", "target_id",
                                  "expires_in_seconds", "max_downloads"}
        if unknown:
            raise ValidationError(
                f"Campos no válidos: {', '.join(sorted(unknown))}")
        target_type = payload.get("target_type")
        if target_type not in TARGET_TYPES:
            raise ValidationError(
                "target_type debe ser file, folder o album",
                code="invalid_target_type")
        target_id = payload.get("target_id")
        if not isinstance(target_id, str) or not target_id.strip():
            raise ValidationError("Falta target_id")
        expires_in = payload.get("expires_in_seconds")
        if isinstance(expires_in, bool) or expires_in not in EXPIRY_SECONDS:
            raise ValidationError(
                "expires_in_seconds debe ser 900, 3600 o 86400",
                code="invalid_expiry")
        max_downloads = payload.get("max_downloads")
        if max_downloads is not None:
            if isinstance(max_downloads, bool) or not isinstance(max_downloads, int) \
                    or not 1 <= max_downloads <= self.config.share_max_downloads:
                raise ValidationError(
                    f"max_downloads debe ser 1..{self.config.share_max_downloads} o null",
                    code="invalid_max_downloads")
        now = self._now()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            summary = self._target_summary(conn, target_type, target_id)
            if summary is None:
                raise NotFoundError("Objetivo no encontrado",
                                    code="share_target_not_found")
            name, file_count, total_size = summary
            if target_type != "file" and file_count == 0:
                raise ValidationError(
                    "La carpeta o álbum no tiene archivos vivos que compartir",
                    code="share_empty")
            self._check_zip_limits(target_type, file_count, total_size)
            if not self._objects_verified(conn, target_type, target_id):
                raise ConflictError(
                    "Falta algún objeto del objetivo en el servidor; "
                    "no se crea el enlace",
                    code="share_object_missing")
            token = secrets.token_urlsafe(32)
            share_id = str(uuid.uuid4())
            self.shares.insert(
                conn, share_id=share_id, token_hash=hash_share_token(token),
                target_type=target_type, target_id=target_id,
                target_name=name,
                created_by_device_id=getattr(auth, "device_id", None),
                created_at=now, expires_at=now + expires_in,
                max_downloads=max_downloads)
            self._audit(conn, "share_create", share_id=share_id,
                        detail=f"target_type={target_type} "
                               f"expires_in={expires_in} "
                               f"max_downloads={max_downloads or 'unlimited'}",
                        auth=auth, ip=ip, ts=now)
            row = self.shares.get(conn, share_id)
        share = share_to_dict(row, now=now, target_name=name,
                              file_count=file_count, total_size=total_size)
        # El token en claro solo aparece en esta respuesta.
        share["token"] = token
        share["path"] = f"/s/{token}"
        share["download_path"] = f"/s/{token}/download"
        return {"share": share}

    def list_shares(self, query: dict | None = None) -> dict:
        now = self._now()
        with self.db.connect() as conn:
            rows = self.shares.list_recent(conn, 50)
            shares = []
            for row in rows:
                summary = self._target_summary(
                    conn, row["target_type"], row["target_id"])
                if summary is None:
                    shares.append(share_to_dict(
                        row, now=now, target_name=row["target_name"],
                        target_exists=False))
                else:
                    name, file_count, total_size = summary
                    shares.append(share_to_dict(
                        row, now=now, target_name=name,
                        file_count=file_count, total_size=total_size))
        return {"shares": shares}

    def revoke_share(self, share_id: str, *, auth=None, ip: str = "") -> dict:
        now = self._now()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            row = self.shares.get(conn, share_id)
            if row is None:
                raise NotFoundError("Enlace no encontrado",
                                    code="share_not_found")
            changed = self.shares.revoke(conn, share_id, now)
            if changed:
                self._audit(conn, "share_revoke", share_id=share_id,
                            detail=f"target_type={row['target_type']} reason=manual",
                            auth=auth, ip=ip, ts=now)
            row = self.shares.get(conn, share_id)
            summary = self._target_summary(
                conn, row["target_type"], row["target_id"])
        if summary is None:
            share = share_to_dict(row, now=now,
                                  target_name=row["target_name"],
                                  target_exists=False)
        else:
            share = share_to_dict(row, now=now, target_name=summary[0],
                                  file_count=summary[1],
                                  total_size=summary[2])
        return {"share": share, "revoked": True,
                "already_revoked": changed == 0}

    # -- Acceso público con token --------------------------------------
    def public_info(self, token: str, *, ip: str = "") -> ShareTarget:
        """Página del enlace: resuelve sin contar descarga."""
        return self._resolve(token, ip=ip)

    def claim_download(self, token: str, *, ip: str = "",
                       head_only: bool = False,
                       range_header: str | None = None) -> ShareTarget:
        """Valida todo y, salvo HEAD, reserva una descarga atómicamente.

        El Range se valida antes de contar: un 416 no consume límite.
        """
        target = self._resolve(token, ip=ip)
        if target.kind == "file" and range_header and not head_only:
            try:
                parse_range(range_header, target.total_size)
            except ValueError:
                # El handler re-parsea y responde 416 con Content-Range.
                return target
        if head_only:
            return target
        now = self._now()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            claimed = self.shares.claim_download(
                conn, target.share["id"], now)
            if not claimed:
                raise self._unavailable()
            self._audit(conn, "share_download", share_id=target.share["id"],
                        detail=f"target_type={target.share['target_type']} "
                               f"kind={target.kind} bytes={target.total_size}",
                        ip=ip, ts=now)
            row = self.shares.get(conn, target.share["id"])
        target.share = share_to_dict(
            row, now=now, target_name=target.display_name,
            file_count=target.file_count, total_size=target.total_size)
        return target

    @staticmethod
    def _unavailable() -> NotFoundError:
        return NotFoundError("Enlace no válido o caducado",
                             code="share_unavailable")

    def _resolve(self, token: str, *, ip: str) -> ShareTarget:
        self.limiter.check(ip)
        if not token or not _TOKEN_RE.match(token):
            self._record_invalid(ip)
            raise self._unavailable()
        token_hash = hash_share_token(token)
        now = self._now()
        with self.db.connect() as conn:
            row = self.shares.get_by_token_hash(conn, token_hash)
            if row is None or not hmac.compare_digest(
                    row["token_hash"], token_hash):
                self._record_invalid(ip)
                raise self._unavailable()
            if row["revoked_at"] is not None or row["expires_at"] <= now or (
                    row["max_downloads"] is not None
                    and row["download_count"] >= row["max_downloads"]):
                raise self._unavailable()
            target = self._build_target(conn, row, now)
        if target is None:
            raise self._unavailable()
        return target

    def _record_invalid(self, ip: str) -> None:
        block = self.limiter.record_failure(ip)
        if block and self.audit is not None:
            try:
                with self.db.connect() as conn:
                    self.audit.record(
                        conn, event="share_attempts_blocked", device_id=None,
                        ip=ip or None, detail=f"retry_after={block}",
                        created_at=self._now())
            except Exception:
                pass

    def _target_summary(self, conn, target_type: str, target_id: str):
        """(nombre, nº vivos, bytes) o None si no existe/no vivo."""
        if target_type == "file":
            row = self.shares.live_file(conn, target_id)
            if row is None:
                return None
            return row["name"], 1, int(row["size"])
        if target_type == "folder":
            row = self.shares.live_folder(conn, target_id)
            if row is None:
                return None
            agg = self.shares.folder_summary(conn, target_id)
            return row["name"], int(agg["file_count"]), int(agg["total_size"])
        row = self.shares.album(conn, target_id)
        if row is None:
            return None
        agg = self.shares.album_summary(conn, target_id)
        return row["name"], int(agg["file_count"]), int(agg["total_size"])

    def _check_zip_limits(self, target_type: str, file_count: int,
                          total_size: int) -> None:
        if target_type == "file":
            return
        if file_count > self.config.share_max_zip_files or \
                total_size > self.config.share_max_zip_bytes:
            raise PayloadTooLargeError(
                "La carpeta o álbum supera el límite de ZIP compartido "
                f"({self.config.share_max_zip_files} archivos / "
                f"{self.config.share_max_zip_bytes} bytes)",
                code="share_too_large")

    def _objects_verified(self, conn, target_type: str,
                          target_id: str) -> bool:
        if target_type == "file":
            row = self.shares.live_file(conn, target_id)
            return row is not None and self._verified_object(row) is not None
        rows = (self.shares.folder_files(conn, target_id)
                if target_type == "folder"
                else self.shares.album_files(conn, target_id))
        return all(self._verified_object(r) is not None for r in rows)

    @staticmethod
    def _verified_object(row) -> Path | None:
        path = Path(row["object_path"])
        try:
            if not path.is_file() or path.stat().st_size != int(row["size"]):
                return None
        except OSError:
            return None
        return path

    def _build_target(self, conn, row, now: int) -> ShareTarget | None:
        target_type, target_id = row["target_type"], row["target_id"]
        if target_type == "file":
            file_row = self.shares.live_file(conn, target_id)
            if file_row is None:
                return None
            path = self._verified_object(file_row)
            if path is None:
                return None
            name = file_row["name"]
            return ShareTarget(
                share=share_to_dict(row, now=now, target_name=name,
                                    file_count=1,
                                    total_size=int(file_row["size"])),
                kind="file", display_name=name,
                download_name=safe_zip_segment(name),
                mime=file_row["mime"], total_size=int(file_row["size"]),
                file_count=1, file_path=path)
        if target_type == "folder":
            folder = self.shares.live_folder(conn, target_id)
            if folder is None:
                return None
            display = folder["name"]
            base_path = folder["path"]
            rows = self.shares.folder_files(conn, target_id)
        elif target_type == "album":
            album = self.shares.album(conn, target_id)
            if album is None:
                return None
            display = album["name"]
            base_path = ""
            rows = self.shares.album_files(conn, target_id)
        else:
            return None
        total_size = sum(int(r["size"]) for r in rows)
        # Si creció por encima del límite tras crear el enlace, la
        # descarga se rechaza sin contar (413 en claim vía excepción
        # específica no genérica: el poseedor ya tiene el token).
        self._check_zip_limits(target_type, len(rows), total_size)
        arcnames = []
        for r in rows:
            if target_type == "folder":
                relative = r["folder_path"]
                if relative == base_path:
                    relative = ""
                elif relative.startswith(base_path + "/"):
                    relative = relative[len(base_path) + 1:]
                segments = [safe_zip_segment(part, "carpeta")
                            for part in relative.split("/") if part]
                segments.append(safe_zip_segment(r["name"]))
                arcnames.append("/".join(segments))
            else:
                arcnames.append(safe_zip_segment(r["name"]))
        entries = []
        for arcname, r in zip(dedupe_arcnames(arcnames), rows):
            path = self._verified_object(r)
            if path is None:
                return None
            entries.append(ZipEntry(
                arcname=arcname, path=path, size=int(r["size"]),
                mtime=int(r["created_at"])))
        zip_name = safe_zip_segment(display, "compartido") + ".zip"
        return ShareTarget(
            share=share_to_dict(row, now=now, target_name=display,
                                file_count=len(entries),
                                total_size=total_size),
            kind="zip", display_name=display, download_name=zip_name,
            mime="application/zip", total_size=total_size,
            file_count=len(entries), entries=entries)


def _dos_datetime(mtime: int) -> tuple[int, int]:
    parts = time.localtime(max(315532800, min(mtime, 4354819198)))
    dos_time = (parts.tm_hour << 11) | (parts.tm_min << 5) | (parts.tm_sec // 2)
    dos_date = ((parts.tm_year - 1980) << 9) | (parts.tm_mon << 5) | parts.tm_mday
    return dos_time, dos_date


def stream_zip(entries: list[ZipEntry]):
    """ZIP stored en streaming: descriptor de datos + directorio final.

    Sin compresión (el Redmi no gasta CPU; fotos/vídeo ya van
    comprimidos) y sin cargar archivos en RAM. Los límites de tamaño
    (≤2 GiB) hacen innecesario ZIP64. Si un objeto cambia de tamaño
    durante la lectura el stream se corta: mejor un ZIP truncado que
    uno con tamaños/CRC incoherentes.
    """
    central = []
    offset = 0
    for entry in entries:
        name = entry.arcname.encode("utf-8")
        dos_time, dos_date = _dos_datetime(entry.mtime)
        header = struct.pack(
            "<IHHHHHIIIHH", 0x04034B50, 20, 0x0808, 0, dos_time, dos_date,
            0, 0, 0, len(name), 0) + name
        yield header
        crc = 0
        written = 0
        with entry.path.open("rb") as handle:
            while written < entry.size:
                chunk = handle.read(min(256 * 1024, entry.size - written))
                if not chunk:
                    raise OSError("objeto truncado durante el ZIP")
                crc = binascii.crc32(chunk, crc)
                written += len(chunk)
                yield chunk
        descriptor = struct.pack(
            "<IIII", 0x08074B50, crc & 0xFFFFFFFF, entry.size, entry.size)
        yield descriptor
        central.append(struct.pack(
            "<IHHHHHHIIIHHHHHII", 0x02014B50, 20, 20, 0x0808, 0,
            dos_time, dos_date, crc & 0xFFFFFFFF, entry.size, entry.size,
            len(name), 0, 0, 0, 0, 0o100644 << 16, offset) + name)
        offset += len(header) + entry.size + len(descriptor)
    central_blob = b"".join(central)
    yield central_blob
    yield struct.pack(
        "<IHHHHIIH", 0x06054B50, 0, 0, len(entries), len(entries),
        len(central_blob), offset, 0)
