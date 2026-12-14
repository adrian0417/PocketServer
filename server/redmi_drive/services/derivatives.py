from __future__ import annotations

import hashlib
import io
import threading
from dataclasses import dataclass
from pathlib import Path

from ..db import Database
from ..errors import (
    NotFoundError,
    PayloadTooLargeError,
    UnprocessableError,
    UnsupportedMediaTypeError,
)
from ..http.serializers import file_to_dict
from ..image_info import MIME_TO_FORMAT, ImageParseError, parse_image_info, sniff_format
from ..repositories import FileRepository
from ..storage import Storage
from ..validation import now_ts

try:
    from PIL import Image
except Exception:  # Pillow opcional: el parseo stdlib cubre cabeceras
    Image = None


@dataclass(frozen=True)
class DerivativeSpec:
    kind: str
    column: str
    max_bytes: int
    max_dimension: int


DERIVATIVE_SPECS = {
    "thumbnail": DerivativeSpec("thumbnail", "thumb_path", 512 * 1024, 1024),
    "preview": DerivativeSpec("preview", "preview_path", 2 * 1024 * 1024, 2048),
}

# Solo estos originales pueden recibir derivados del cliente: vídeo y PDF
# (el servidor no tiene ffmpeg ni render de PDF) e imágenes (backfill de
# derivados que el servidor no pudo generar, p. ej. sin Pillow).
_ALLOWED_SOURCE_MIMES = {"application/pdf"}


def source_allows_derivative(mime: str) -> bool:
    return mime.startswith(("video/", "image/")) or mime in _ALLOWED_SOURCE_MIMES


class DerivativeService:
    """Client-supplied derivatives (PUT /api/files/{id}/derivatives/{kind}).

    The Android client renders video frames / PDF pages itself and uploads
    the resulting JPEG/WebP/PNG. Derivatives are content-addressed under
    derivatives/client/{file_sha256}-{kind}-{derivative_sha256}.{ext} and
    shared by every live row with the same original SHA-256.
    """

    def __init__(self, db: Database, files: FileRepository, storage: Storage):
        self.db = db
        self.files = files
        self.storage = storage
        # Serializa escritura+actualización+limpieza de huérfanos: dos PUT
        # concurrentes del mismo kind no deben borrar el derivado vigente.
        self._lock = threading.Lock()

    def put_derivative(self, file_id: str, kind: str, data: bytes,
                       content_type: str | None,
                       expected_sha256: str | None = None) -> dict:
        spec = DERIVATIVE_SPECS.get(kind)
        if spec is None:
            raise NotFoundError("Tipo de derivado no encontrado",
                                code="derivative_kind_not_found")
        # Validación/hash/decode/escritura FUERA de mutation_lock
        # (1.17.0): antes retenían el lock y bloqueaban el init de
        # la siguiente subida. Solo re-apuntar filas y limpiar
        # huérfanos toma el lock, revalidando la fila. El _lock
        # propio sigue serializando PUTs entre sí.
        with self._lock:
            return self._put_derivative(file_id, spec, data,
                                        content_type, expected_sha256)

    def _put_derivative(self, file_id, spec, data, content_type,
                        expected_sha256) -> dict:
        with self.db.connect() as conn:
            row = self.files.get(conn, file_id)
        if not row or row["deleted_at"] is not None:
            raise NotFoundError("Archivo no encontrado", code="file_not_found")
        if not source_allows_derivative(row["mime"]):
            raise UnsupportedMediaTypeError(
                f"Los archivos {row['mime']} no admiten derivados del cliente",
                code="derivative_not_allowed_for_type", mime=row["mime"],
            )
        declared_mime = str(content_type or "").split(";", 1)[0].strip().lower()
        declared_format = MIME_TO_FORMAT.get(declared_mime)
        if declared_format is None:
            raise UnsupportedMediaTypeError(
                "El derivado debe ser image/jpeg, image/webp o image/png",
                code="unsupported_derivative_type", content_type=declared_mime or None,
            )
        if len(data) > spec.max_bytes:
            raise PayloadTooLargeError(
                f"El derivado {spec.kind} supera el límite de {spec.max_bytes} bytes",
                code="derivative_too_large", kind=spec.kind,
                max_bytes=spec.max_bytes, size=len(data),
            )
        derivative_sha256 = hashlib.sha256(data).hexdigest()
        if expected_sha256 is not None and \
                str(expected_sha256).strip().lower() != derivative_sha256:
            raise UnprocessableError(
                "X-Derivative-Sha256 no coincide con el cuerpo recibido",
                code="derivative_hash_mismatch",
                expected_sha256=str(expected_sha256).strip().lower(),
                actual_sha256=derivative_sha256,
            )
        if not data:
            raise UnprocessableError("El derivado está vacío",
                                     code="derivative_corrupt")
        sniffed = sniff_format(data)
        if sniffed != declared_format:
            raise UnsupportedMediaTypeError(
                "Los magic bytes no coinciden con el Content-Type declarado",
                code="derivative_type_mismatch", content_type=declared_mime,
                detected_format=sniffed,
            )
        try:
            info = parse_image_info(data)
        except ImageParseError as exc:
            raise UnprocessableError(f"Imagen no parseable: {exc}",
                                     code="derivative_corrupt") from exc
        if info.width > spec.max_dimension or info.height > spec.max_dimension:
            raise PayloadTooLargeError(
                f"El derivado {spec.kind} supera la dimensión máxima de "
                f"{spec.max_dimension}px ({info.width}x{info.height})",
                code="derivative_dimensions_too_large", kind=spec.kind,
                max_dimension=spec.max_dimension,
                width=info.width, height=info.height,
            )
        self._verify_with_pillow(data, info)

        target = self.storage.client_derivative_path(
            row["sha256"], spec.kind, derivative_sha256, info.extension)
        # Content-addressed + replace atómico: escribir fuera del
        # lock es seguro; si la fila muere entretanto, la
        # revalidación de abajo limpia el huérfano y da 404.
        self.storage.write_bytes_atomic(target, data)

        ts = now_ts()
        with self.storage.mutation_lock, self.db.connect() as conn:
            current = self.files.get(conn, file_id)
            if not current or current["deleted_at"] is not None or \
                    current["sha256"] != row["sha256"]:
                if self.files.count_derivative_path_references(
                        conn, str(target)) == 0:
                    self.storage.unlink_if_exists(target)
                raise NotFoundError(
                    "Archivo no encontrado", code="file_not_found")
            live_rows = self.files.list_live_by_sha(conn, row["sha256"])
            old_paths = {r[spec.column] for r in live_rows if r[spec.column]}
            conn.execute(
                f"UPDATE files SET {spec.column}=?, derivative_error=NULL, "
                "updated_at=? WHERE sha256=? AND deleted_at IS NULL",
                (str(target), ts, row["sha256"]),
            )
            conn.execute(
                "UPDATE files SET status='processed' WHERE sha256=? "
                "AND deleted_at IS NULL AND thumb_path IS NOT NULL "
                "AND preview_path IS NOT NULL",
                (row["sha256"],),
            )
            # Huérfanos: rutas anteriores que ya ninguna fila (viva o en
            # papelera, en ninguna de las dos columnas) referencia.
            orphan_paths = [
                path for path in old_paths
                if path != str(target)
                and self.files.count_derivative_path_references(conn, path) == 0
            ]
            updated = self.files.get(conn, file_id)
            for path in orphan_paths:
                try:
                    self.storage.unlink_if_exists(path)
                except OSError:
                    pass  # huérfano: no invalida el PUT confirmado
        return {"file": file_to_dict(updated)}

    @staticmethod
    def _verify_with_pillow(data: bytes, info) -> None:
        """Decode-check with Pillow when available (bounded: dimensions
        were already limited, so this cannot be a decompression bomb)."""
        if Image is None:
            return
        expected = {"jpeg": "JPEG", "png": "PNG", "webp": "WEBP"}[info.format]
        try:
            with Image.open(io.BytesIO(data)) as image:
                if image.format != expected or image.size != (info.width, info.height):
                    raise UnprocessableError(
                        "La imagen no coincide con su cabecera",
                        code="derivative_corrupt")
                image.load()
        except UnprocessableError:
            raise
        except Exception as exc:
            raise UnprocessableError(f"Imagen corrupta: {exc}",
                                     code="derivative_corrupt") from exc
