from __future__ import annotations

import hashlib
import os
import queue
import shutil
import threading
import time
import uuid
from pathlib import Path
from stat import S_ISREG

from .config import Config
from .db import Database
from .motion import detect_motion, motion_values
from .taken_at import (extract_exif_taken_at, should_replace,
                       taken_source_priority)
from .validation import now_ts

try:
    from PIL import Image, ImageOps
except Exception:  # Pillow opcional
    Image = None
    ImageOps = None


class Storage:
    """Content-addressed object storage plus WebP derivatives."""

    def __init__(self, config: Config, db: Database):
        self.config = config
        self.db = db
        # Process-wide lock serializing every mutation that creates or
        # removes a physical reference: upload dedup/complete, client
        # derivative PUT, server derivative generation and trash purge
        # (individual and bulk). Without it a purge could compute
        # refcounts, commit, and then unlink an object that a
        # concurrent dedup/complete just re-referenced. It is an RLock
        # so nested service calls on the same thread cannot deadlock.
        # Plain reads/downloads and chunk appends do not take it.
        self.mutation_lock = threading.RLock()
        # Cola acotada de derivados del servidor (1.17.0): UN worker
        # genera miniaturas FUERA de mutation_lock. Antes cada
        # derivado Pillow retenía el lock y el init de la siguiente
        # subida esperaba a que terminara (cuello medido: el
        # paralelismo de 2 archivos no mejoraba nada). La cola
        # coalesce duplicados y descarta con contador si se satura:
        # el derivado se regenera en el próximo dedup/backfill.
        self._derivative_queue: queue.Queue = queue.Queue(maxsize=64)
        self._derivative_pending: set[str] = set()
        self._derivative_state_lock = threading.Lock()
        self._derivative_worker: threading.Thread | None = None
        self._derivative_stats = {
            "queued": 0, "coalesced": 0, "dropped": 0,
            "processed": 0, "total_ms": 0.0, "last_ms": 0.0,
        }

    @staticmethod
    def sha256_file(path: Path) -> str:
        digest = hashlib.sha256()
        with path.open("rb") as handle:
            for chunk in iter(lambda: handle.read(1024 * 1024), b""):
                digest.update(chunk)
        return digest.hexdigest()

    def object_path_for(self, sha256: str) -> Path:
        return self.config.objects_dir / sha256[:2] / sha256[2:4] / sha256

    @staticmethod
    def object_size_if_regular(path: str | Path | None) -> int | None:
        """Tamaño en disco si ``path`` es un archivo regular, o None
        si falta, es un directorio/otro tipo o no se puede stat-ear.
        Un solo stat (sin leer el contenido): es la verificación
        física barata de live-hashes; el SHA-256 completo ya se
        comprobó al completar la subida y al crear backups."""
        if not path:
            return None
        try:
            info = os.stat(path)
        except (OSError, ValueError):
            return None
        return info.st_size if S_ISREG(info.st_mode) else None

    def derivative_paths(self, sha256: str) -> tuple[Path, Path]:
        return (
            self.config.derivatives_dir / f"{sha256}-thumb.webp",
            self.config.derivatives_dir / f"{sha256}-preview.webp",
        )

    def client_derivative_path(self, file_sha256: str, kind: str,
                               derivative_sha256: str, extension: str) -> Path:
        """Content-addressed path for a client-supplied derivative.

        Naming by both hashes gives natural dedup: re-uploading the same
        derivative for the same original (from any row sharing the SHA)
        lands on the same file.
        """
        return (self.config.client_derivatives_dir
                / f"{file_sha256}-{kind}-{derivative_sha256}.{extension}")

    @staticmethod
    def is_client_derivative_path(path: str | Path | None) -> bool:
        return bool(path) and Path(path).parent.name == "client"

    @staticmethod
    def derivative_content_type(path: str | Path) -> str:
        return {
            ".jpg": "image/jpeg",
            ".jpeg": "image/jpeg",
            ".png": "image/png",
            ".webp": "image/webp",
        }.get(Path(path).suffix.lower(), "application/octet-stream")

    @staticmethod
    def write_bytes_atomic(path: Path, data: bytes) -> None:
        """Write via tmp file in the same directory + os.replace."""
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_name(f".{path.name}.{uuid.uuid4().hex}.tmp")
        try:
            with tmp.open("wb") as handle:
                handle.write(data)
                handle.flush()
                os.fsync(handle.fileno())
            os.replace(tmp, path)
        finally:
            tmp.unlink(missing_ok=True)

    def disk_usage(self):
        return shutil.disk_usage(self.config.data_dir)

    @property
    def pillow_available(self) -> bool:
        return Image is not None

    def process_derivatives_async(self, file_id: str) -> None:
        """Encola el derivado sin bloquear la subida que lo disparó."""
        with self._derivative_state_lock:
            if file_id in self._derivative_pending:
                self._derivative_stats["coalesced"] += 1
                return
            try:
                self._derivative_queue.put_nowait(file_id)
            except queue.Full:
                self._derivative_stats["dropped"] += 1
                return
            self._derivative_pending.add(file_id)
            self._derivative_stats["queued"] += 1
            if self._derivative_worker is None or \
                    not self._derivative_worker.is_alive():
                self._derivative_worker = threading.Thread(
                    target=self._derivative_worker_loop,
                    name="redmi-drive-derivatives", daemon=True)
                self._derivative_worker.start()

    def _derivative_worker_loop(self) -> None:
        while True:
            file_id = self._derivative_queue.get()
            started = time.monotonic()
            try:
                self.process_derivatives(file_id)
            except Exception:
                # Un derivado fallido nunca tumba el worker ni la
                # subida: queda derivative_error/backfill.
                pass
            finally:
                elapsed_ms = (time.monotonic() - started) * 1000.0
                with self._derivative_state_lock:
                    self._derivative_pending.discard(file_id)
                    self._derivative_stats["processed"] += 1
                    self._derivative_stats["total_ms"] += elapsed_ms
                    self._derivative_stats["last_ms"] = elapsed_ms
                self._derivative_queue.task_done()

    def derivative_queue_stats(self) -> dict:
        """Estado de la cola de derivados para /api/diagnostics."""
        with self._derivative_state_lock:
            stats = dict(self._derivative_stats)
            pending = len(self._derivative_pending)
        processed = stats["processed"]
        return {
            "pending": pending,
            "queued": stats["queued"],
            "coalesced": stats["coalesced"],
            "dropped": stats["dropped"],
            "processed": processed,
            "avg_ms": round(stats["total_ms"] / processed, 2)
            if processed else 0.0,
            "last_ms": round(stats["last_ms"], 2),
            "workers": 1,
        }

    def process_derivatives(self, file_id: str) -> None:
        """Genera derivados fuera de mutation_lock (1.17.0).

        El trabajo caro (EXIF, decode Pillow, WebP) va sin lock sobre
        archivos temporales; solo la publicación (replace + marcar
        filas) toma mutation_lock y revalida que el archivo sigue
        vivo con el mismo SHA, para no resucitar derivados de un
        purge concurrente ni pisar un derivado del cliente.
        """
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM files WHERE id=?", (file_id,)).fetchone()
        if not row:
            return
        # Motion oportunista (1.27.0): si la fila aún no está
        # revisada (legacy/restaurada), detectar acotado y persistir
        # para todas las copias del SHA, haya o no derivados.
        try:
            if "is_motion" in row.keys() and row["is_motion"] is None:
                info = detect_motion(row["object_path"],
                                     mime=row["mime"])
                with self.db.connect() as conn:
                    conn.execute(
                        """UPDATE files SET is_motion=?,
                                  motion_offset=?, motion_length=?,
                                  motion_duration_ms=?
                            WHERE sha256=? AND is_motion IS NULL""",
                        (*motion_values(info), row["sha256"]))
        except Exception:
            pass
        if not row["mime"].startswith("image/"):
            return
        # Backfill EXIF oportunista antes de los retornos por
        # derivados ya presentes. Escrituras cortas por id/sha: si un
        # purge concurrente borra la fila, el UPDATE no toca nada.
        try:
            priority = taken_source_priority(row["taken_at"],
                                             row["taken_source"])
        except (KeyError, IndexError):
            priority = 0
        if priority < 100 and Image is not None:
            self._backfill_taken_at_from_exif(row)
        try:
            from .media_info import extract_media_info
            info = extract_media_info(
                row["object_path"], name=row["name"], mime=row["mime"])
            if info.get("width"):
                with self.db.connect() as conn:
                    if "width" in {r[1] for r in conn.execute(
                            "PRAGMA table_info(files)")}:
                        conn.execute(
                            "UPDATE files SET width=?, height=?, "
                            "codec=COALESCE(codec,?) WHERE sha256=?",
                            (info["width"], info["height"],
                             info.get("codec"), row["sha256"]))
        except Exception:
            pass
        if row["thumb_path"] and row["preview_path"] \
                and Path(row["thumb_path"]).exists() \
                and Path(row["preview_path"]).exists():
            return
        thumb, preview = self.derivative_paths(row["sha256"])
        if thumb.exists() and preview.exists():
            with self.mutation_lock:
                if self._still_live(file_id, row["sha256"]):
                    self._mark_processed(file_id, thumb, preview)
            return
        if Image is None:
            if not row["thumb_path"] and not row["preview_path"]:
                self._mark_derivative_error(
                    file_id, "Pillow no está instalado; se sirve el original")
            return
        source = Path(row["object_path"])
        thumb.parent.mkdir(parents=True, exist_ok=True)
        tmp_thumb = thumb.with_name(
            f".{thumb.name}.{uuid.uuid4().hex}.tmp")
        tmp_preview = preview.with_name(
            f".{preview.name}.{uuid.uuid4().hex}.tmp")
        try:
            with Image.open(source) as image:
                # draft(): decode JPEG reducido a ~2048px en vez de
                # decodificar el original completo (12-50 Mpx en un
                # Redmi 10C). Con orientación EXIF que gira, la caja
                # va intercambiada. Sin efecto en PNG/WebP.
                try:
                    orientation = image.getexif().get(274, 1)
                except Exception:
                    orientation = 1
                box = (2048, 2048)
                image.draft("RGB", box)
                image = ImageOps.exif_transpose(image)
                if image.mode not in ("RGB", "RGBA"):
                    image = image.convert("RGB")
                preview_image = image.copy()
                preview_image.thumbnail((2048, 2048))
                # method=2: WebP mucho más rápido que method=4 en
                # CPU débil a igual calidad (archivo algo mayor).
                preview_image.save(
                    tmp_preview, "WEBP", quality=82, method=2)
                thumb_image = preview_image.copy()
                thumb_image.thumbnail((512, 512))
                thumb_image.save(
                    tmp_thumb, "WEBP", quality=75, method=2)
        except Exception as exc:
            tmp_thumb.unlink(missing_ok=True)
            tmp_preview.unlink(missing_ok=True)
            self._mark_derivative_error(
                file_id, f"No se pudo procesar la imagen: {exc}")
            return
        # Publicación atómica bajo lock con revalidación.
        with self.mutation_lock:
            if not self._still_live(file_id, row["sha256"]):
                tmp_thumb.unlink(missing_ok=True)
                tmp_preview.unlink(missing_ok=True)
                return
            if preview.exists():
                tmp_preview.unlink(missing_ok=True)
            else:
                os.replace(tmp_preview, preview)
            if thumb.exists():
                tmp_thumb.unlink(missing_ok=True)
            else:
                os.replace(tmp_thumb, thumb)
            self._mark_processed(file_id, thumb, preview)

    def _still_live(self, file_id: str, sha256: str) -> bool:
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT sha256, deleted_at FROM files WHERE id=?",
                (file_id,)).fetchone()
        return bool(row and row["sha256"] == sha256
                    and row["deleted_at"] is None)

    def _backfill_taken_at_from_exif(self, row) -> None:
        """Rellena/mejora taken_at desde EXIF (DateTimeOriginal 36867,
        CreateDate 36868 o DateTime 306, con su offset si viene) en
        todas las filas vivas del mismo SHA cuya fuente sea de menor
        prioridad que exif. Nunca sobrescribe mediastore/exif/capture.
        Cualquier fallo se ignora: no debe romper los derivados."""
        try:
            taken_at = extract_exif_taken_at(Path(row["object_path"]))
            if taken_at is None:
                return
            ts = now_ts()
            with self.db.connect() as conn:
                rows = conn.execute(
                    """SELECT id, taken_at, taken_source FROM files
                       WHERE sha256=? AND deleted_at IS NULL""",
                    (row["sha256"],),
                ).fetchall()
                for live in rows:
                    if should_replace(live["taken_at"], live["taken_source"],
                                      taken_at, "exif"):
                        conn.execute(
                            """UPDATE files SET taken_at=?,
                                   taken_source='exif', updated_at=?
                               WHERE id=?""",
                            (taken_at, ts, live["id"]),
                        )
        except Exception:
            return

    def _mark_processed(self, file_id: str, thumb: Path, preview: Path) -> None:
        """Point every live row sharing the SHA at the server derivatives,
        without overwriting a client-supplied derivative (backfill race:
        the async worker must not clobber a PUT that landed meanwhile)."""
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT sha256 FROM files WHERE id=?", (file_id,)).fetchone()
            if not row:
                return
            rows = conn.execute(
                "SELECT * FROM files WHERE sha256=? AND deleted_at IS NULL",
                (row["sha256"],),
            ).fetchall()
            for live in rows:
                final_thumb = live["thumb_path"] \
                    if self.is_client_derivative_path(live["thumb_path"]) else str(thumb)
                final_preview = live["preview_path"] \
                    if self.is_client_derivative_path(live["preview_path"]) else str(preview)
                conn.execute(
                    """UPDATE files SET thumb_path=?, preview_path=?,
                       status='processed', derivative_error=NULL, updated_at=?
                       WHERE id=?""",
                    (final_thumb, final_preview, now_ts(), live["id"]),
                )

    def _mark_derivative_error(self, file_id: str, message: str) -> None:
        with self.db.connect() as conn:
            conn.execute(
                "UPDATE files SET derivative_error=?, updated_at=? WHERE id=?",
                (message, now_ts(), file_id),
            )

    @staticmethod
    def unlink_if_exists(path: str | Path | None) -> bool:
        if not path:
            return False
        target = Path(path)
        try:
            target.unlink()
            return True
        except FileNotFoundError:
            return False
