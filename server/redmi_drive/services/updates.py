from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import time
from pathlib import Path

from ..errors import NotFoundError, UnprocessableError, ValidationError

_PACKAGE_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$")
_FILENAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}\.apk$")
_SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
_VERSION_RE = re.compile(r"^[0-9]+(\.[0-9]+){0,3}([-.+][A-Za-z0-9.-]+)?$")
MAX_APK_BYTES = 500 * 1024 * 1024


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def validate_manifest(raw: object) -> dict:
    """Valida y normaliza el manifiesto; nunca acepta rutas del cliente."""
    if not isinstance(raw, dict):
        raise ValidationError("Manifiesto de actualización no válido")
    package = str(raw.get("package", "")).strip()
    filename = str(raw.get("filename", "")).strip()
    version_name = str(raw.get("version_name", "")).strip()
    sha256 = str(raw.get("sha256", "")).strip().lower()
    notes = str(raw.get("notes", "") or "")
    min_server = str(raw.get("min_server_version", "") or "").strip()
    try:
        version_code = int(raw.get("version_code"))
        size = int(raw.get("size"))
        published_at = int(raw.get("published_at") or 0)
    except (TypeError, ValueError):
        raise ValidationError("Manifiesto de actualización no válido") from None
    if not _PACKAGE_RE.match(package):
        raise ValidationError("Paquete de actualización no válido")
    if not _FILENAME_RE.match(filename) or "/" in filename or "\\" in filename:
        raise ValidationError("Nombre de APK no válido")
    if version_code <= 0 or not version_name or len(version_name) > 64:
        raise ValidationError("Versión de actualización no válida")
    if not _SHA256_RE.match(sha256):
        raise ValidationError("SHA-256 de actualización no válido")
    if size <= 0 or size > MAX_APK_BYTES:
        raise ValidationError("Tamaño de actualización no válido")
    if len(notes) > 4000:
        raise ValidationError("Notas de actualización demasiado largas")
    if min_server and not _VERSION_RE.match(min_server):
        raise ValidationError("Versión mínima de servidor no válida")
    return {
        "package": package,
        "version_code": version_code,
        "version_name": version_name,
        "sha256": sha256,
        "size": size,
        "notes": notes,
        "min_server_version": min_server,
        "published_at": published_at,
        "filename": filename,
    }


class AppUpdateService:
    """Publicación y descarga de actualizaciones APK fuera del catálogo.

    El directorio contiene un único manifiesto activo (`manifest.json`) y el
    APK referenciado por nombre seguro. La validación de tamaño/hash se
    cachea por (ruta, tamaño, mtime) para no re-hashear en cada petición.
    """

    def __init__(self, config):
        self.config = config
        self._verified: tuple[str, int, int, str] | None = None

    @property
    def updates_dir(self) -> Path:
        return self.config.updates_dir

    @property
    def manifest_path(self) -> Path:
        return self.updates_dir / "manifest.json"

    def _package_path(self, manifest: dict) -> Path:
        base = self.updates_dir.resolve()
        path = (base / manifest["filename"]).resolve()
        if path.parent != base:
            raise ValidationError("Nombre de APK no válido")
        return path

    def get_manifest(self) -> dict:
        if not self.manifest_path.is_file():
            raise NotFoundError("No hay actualización publicada", code="no_update")
        try:
            raw = json.loads(self.manifest_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            raise UnprocessableError("Manifiesto de actualización ilegible") from exc
        manifest = validate_manifest(raw)
        path = self._package_path(manifest)
        if not path.is_file():
            raise NotFoundError("Paquete de actualización no encontrado", code="no_update")
        stat = path.stat()
        if stat.st_size != manifest["size"]:
            raise UnprocessableError("El tamaño del paquete no coincide con el manifiesto")
        key = (str(path), stat.st_size, stat.st_mtime_ns, manifest["sha256"])
        if self._verified != key:
            if sha256_file(path) != manifest["sha256"]:
                raise UnprocessableError("El SHA-256 del paquete no coincide con el manifiesto")
            self._verified = key
        return manifest

    def manifest_payload(self) -> dict:
        return {"update": self.get_manifest()}

    def download(self) -> tuple[Path, str]:
        manifest = self.get_manifest()
        return self._package_path(manifest), manifest["filename"]

    def publish(
        self,
        apk_path: Path,
        *,
        package: str,
        version_code: int,
        version_name: str,
        notes: str = "",
        min_server_version: str = "",
        filename: str | None = None,
    ) -> dict:
        apk_path = Path(apk_path)
        if not apk_path.is_file():
            raise NotFoundError(f"APK no encontrada: {apk_path}")
        size = apk_path.stat().st_size
        if size <= 0 or size > MAX_APK_BYTES:
            raise ValidationError("Tamaño de APK no válido")
        filename = filename or f"neststore-v{version_name}.apk"
        manifest = validate_manifest({
            "package": package,
            "version_code": version_code,
            "version_name": version_name,
            "sha256": sha256_file(apk_path),
            "size": size,
            "notes": notes,
            "min_server_version": min_server_version,
            "published_at": int(time.time()),
            "filename": filename,
        })
        self.updates_dir.mkdir(parents=True, exist_ok=True)
        destination = self._package_path(manifest)
        if apk_path.resolve() != destination:
            tmp_package = self.updates_dir / f".{filename}.tmp"
            shutil.copyfile(apk_path, tmp_package)
            os.replace(tmp_package, destination)
        tmp_manifest = self.updates_dir / ".manifest.json.tmp"
        tmp_manifest.write_text(
            json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )
        os.replace(tmp_manifest, self.manifest_path)
        self._verified = None
        return self.get_manifest()
