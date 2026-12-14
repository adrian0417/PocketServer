#!/usr/bin/env python3
"""Restaura paquetes de backup incrementales de Redmi Drive a un directorio de datos.

Uso:
  python3 tools/restore_backup.py paquete1.tar.gz [paquete2.tar.gz ...] \
      --dest ~/redmi-drive-data
  python3 tools/restore_backup.py paquete1.tar.gz paquete2.tar.gz --verify-only

Semántica incremental: cada paquete solo contiene los objetos nuevos desde
el anterior confirmado, así que hay que conservar TODOS los paquetes
confirmados y pasarlos en orden (del más antiguo al más nuevo). El
catálogo restaurado es el snapshot del último paquete; los objetos se
acumulan de todos. Si faltan objetos de paquetes anteriores la
restauración falla salvo que se pase --allow-incomplete.

Qué hace:
  - Verifica cada paquete antes de escribir nada: manifiesto
    (format=redmi-drive-backup-v1), SHA-256/tamaño de cada objeto y de
    cada derivado listado en el manifiesto (``derivatives``; los paquetes
    antiguos sin esa clave se aceptan igual), integridad del catálogo y,
    si existe, el sidecar .sha256 del paquete.
  - Extracción tar segura: rechaza rutas absolutas, ``..``, symlinks,
    hardlinks, dispositivos y cualquier entrada fuera de
    objects/, derivatives/ (incl. derivatives/client/), manifest.json,
    catalog.sqlite3 y README.txt.
  - Recrea el layout de datos: objects/, derivatives/, uploads/,
    backups/, updates/ y catalog.sqlite3.
  - Reescribe en el catálogo object_path a destino, thumb/preview a la
    ruta restaurada (derivatives/ o derivatives/client/) o a null si el
    derivado no existe en destino (la API sirve el original),
    backups.package_path a destino/backups/<filename> y elimina las
    subidas incompletas (sus temporales no van en el backup).
  - Los paquetes aportados se consideran copias externas confirmadas: se
    registran en backups (confirmados) y sus archivos se marcan
    backed_up_at si aún no lo estaban. Con --copy-packages además se
    copian los .tar.gz a destino/backups/ (duplica espacio; por defecto
    no se copian y package_available será false en la API).
  - Se niega a escribir en un destino no vacío salvo --force explícito.
    Nunca lee ni escribe token.txt ni server-id.txt: la frase de paso y
    el server_id se crean/configuran aparte al arrancar el servidor
    sobre el directorio restaurado (o se conservan los existentes si se
    restaura con --force sobre un directorio que ya los tenía).
  - Los álbumes y taken_at/taken_source (servidor 1.10.0/1.10.1)
    viajan en el snapshot del catálogo y se conservan tal cual; el
    manifest los lista además (``albums`` con archivos vivos,
    ``taken_at``/``taken_source`` por archivo) y los paquetes
    antiguos sin esas claves restauran igual. El informe incluye
    ``albums_restored``.
  - El tema de álbum (1.13.0: plantilla, descripción, acento Aurora,
    portada elegida y orden, incluida la posición manual) viaja en
    el snapshot y en el manifest; al restaurar se sanean valores
    ajenos a defectos seguros y una portada que ya no es miembro
    vivo se olvida (la API cae a la automática). Los enlaces
    temporales y dispositivos siguen sin viajar nunca.
  - Los dispositivos emparejados y la auditoría NO se restauran: los
    paquetes nuevos ya no los contienen, y si un paquete antiguo o
    ajeno trae las tablas devices/audit_log se eliminan del catálogo
    restaurado (con VACUUM) para no resucitar dispositivos revocados
    ni importar hashes de tokens. Tras restaurar hay que reemparejar
    cada dispositivo con la frase maestra.

Solo biblioteca estándar; no necesita el paquete redmi_drive.
"""
from __future__ import annotations

import argparse
import base64
import getpass
import hashlib
import hmac
import json
import os
import re
import shutil
import sqlite3
import struct
import sys
import tarfile
import tempfile
from dataclasses import dataclass, field
from pathlib import Path, PurePosixPath

BACKUP_FORMAT = "redmi-drive-backup-v1"
_SHA_RE = re.compile(r"^[0-9a-f]{64}$")
_LAYOUT_DIRS = ("objects", "derivatives", "uploads", "backups", "updates")
_CHUNK = 1024 * 1024


class RestoreError(Exception):
    """Error claro y accionable de verificación/restauración."""


def sha256_stream(handle) -> tuple[str, int]:
    digest = hashlib.sha256()
    size = 0
    for chunk in iter(lambda: handle.read(_CHUNK), b""):
        digest.update(chunk)
        size += len(chunk)
    return digest.hexdigest(), size


def sha256_file(path: Path) -> tuple[str, int]:
    with path.open("rb") as handle:
        return sha256_stream(handle)


def object_relpath(sha256: str) -> str:
    return f"objects/{sha256[:2]}/{sha256[2:4]}/{sha256}"


@dataclass
class PackageInfo:
    path: Path
    manifest: dict
    objects: dict[str, int] = field(default_factory=dict)  # sha256 -> size
    derivatives: dict[str, tuple] = field(default_factory=dict)  # arcname -> (sha256, size)
    catalog_path: Path | None = None  # extracted to temp during verification
    catalog_backup_ids: set = field(default_factory=set)

    @property
    def backup_id(self) -> str:
        return self.manifest["backup_id"]

    @property
    def created_at(self) -> int:
        return int(self.manifest["created_at"])


# --------------------------------------------------------------------------
# Safe tar handling
# --------------------------------------------------------------------------
def _safe_member_name(member: tarfile.TarInfo, package: Path) -> str:
    name = member.name
    if member.issym() or member.islnk():
        raise RestoreError(f"{package.name}: enlace no permitido en el paquete: {name!r}")
    if member.isdev() or member.isfifo():
        raise RestoreError(f"{package.name}: dispositivo/FIFO no permitido: {name!r}")
    if not (member.isfile() or member.isdir()):
        raise RestoreError(f"{package.name}: tipo de entrada no permitido: {name!r}")
    if "\\" in name or name.startswith("/") or PurePosixPath(name).is_absolute():
        raise RestoreError(f"{package.name}: ruta no segura en el paquete: {name!r}")
    parts = [p for p in PurePosixPath(name).parts if p not in ("", ".")]
    if not parts or any(p == ".." for p in parts):
        raise RestoreError(f"{package.name}: ruta con traversal en el paquete: {name!r}")
    return "/".join(parts)


_DERIVATIVE_NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*\.(jpg|jpeg|png|webp)$")


def _is_derivative_arcname(name: str) -> bool:
    """derivatives/<name> (server WebP) or derivatives/client/<name>."""
    parts = name.split("/")
    if len(parts) == 2 and parts[0] == "derivatives":
        return bool(_DERIVATIVE_NAME_RE.match(parts[1]))
    if len(parts) == 3 and parts[:2] == ["derivatives", "client"]:
        return bool(_DERIVATIVE_NAME_RE.match(parts[2]))
    return False


def _classify(name: str, package: Path) -> str:
    """Return 'object'|'derivative'|'manifest'|'catalog'|'readme'|'dir' or raise."""
    if name in ("manifest.json", "catalog.sqlite3", "README.txt"):
        return {"manifest.json": "manifest", "catalog.sqlite3": "catalog",
                "README.txt": "readme"}[name]
    parts = name.split("/")
    if parts[0] == "objects":
        if len(parts) == 1:
            return "dir"
        if len(parts) == 4 and _SHA_RE.match(parts[3]) \
                and parts[1] == parts[3][:2] and parts[2] == parts[3][2:4]:
            return "object"
        raise RestoreError(f"{package.name}: objeto con ruta no canónica: {name!r}")
    if parts[0] == "derivatives":
        if name in ("derivatives", "derivatives/client"):
            return "dir"
        if _is_derivative_arcname(name):
            return "derivative"
        raise RestoreError(f"{package.name}: derivado con ruta no canónica: {name!r}")
    raise RestoreError(f"{package.name}: entrada inesperada en el paquete: {name!r}")


def _open_package(path: Path) -> tarfile.TarFile:
    if not path.is_file():
        raise RestoreError(f"No existe el paquete: {path}")
    try:
        return tarfile.open(path, "r:*")
    except tarfile.TarError as exc:
        raise RestoreError(f"{path.name}: no es un tar válido ({exc})") from exc


def _verify_sidecar(path: Path) -> None:
    sidecar = path.with_name(path.name + ".sha256")
    if not sidecar.is_file():
        return
    tokens = sidecar.read_text(encoding="utf-8", errors="replace").split()
    if not tokens or not _SHA_RE.match(tokens[0]):
        raise RestoreError(f"{sidecar.name}: sidecar .sha256 no válido")
    actual, _ = sha256_file(path)
    if actual != tokens[0]:
        raise RestoreError(
            f"{path.name}: SHA-256 del paquete no coincide con {sidecar.name} "
            f"(esperado {tokens[0]}, actual {actual})")


def _validate_manifest(manifest, package: Path) -> dict:
    if not isinstance(manifest, dict):
        raise RestoreError(f"{package.name}: manifest.json no es un objeto JSON")
    if manifest.get("format") != BACKUP_FORMAT:
        raise RestoreError(
            f"{package.name}: formato de manifiesto no soportado: "
            f"{manifest.get('format')!r} (esperado {BACKUP_FORMAT!r})")
    if not isinstance(manifest.get("backup_id"), str) or not manifest["backup_id"]:
        raise RestoreError(f"{package.name}: manifiesto sin backup_id")
    if not isinstance(manifest.get("created_at"), int):
        raise RestoreError(f"{package.name}: manifiesto sin created_at válido")
    files = manifest.get("files")
    if not isinstance(files, list):
        raise RestoreError(f"{package.name}: manifiesto sin lista de archivos")
    seen_ids = set()
    for entry in files:
        if not isinstance(entry, dict):
            raise RestoreError(f"{package.name}: entrada de manifiesto no válida")
        sha = entry.get("sha256", "")
        if not _SHA_RE.match(str(sha)):
            raise RestoreError(f"{package.name}: sha256 no válido en manifiesto: {sha!r}")
        if not isinstance(entry.get("size"), int) or entry["size"] < 0:
            raise RestoreError(f"{package.name}: tamaño no válido para {entry.get('name')!r}")
        if entry.get("object") != object_relpath(sha):
            raise RestoreError(
                f"{package.name}: ruta de objeto no canónica para {entry.get('name')!r}")
        if entry.get("id") in seen_ids:
            raise RestoreError(f"{package.name}: id duplicado en manifiesto: {entry.get('id')!r}")
        seen_ids.add(entry.get("id"))
    # Derivatives are optional: packages created before server 1.6.0 have
    # no "derivatives" key and restore with thumb/preview nulled.
    derivatives = manifest.get("derivatives", [])
    if not isinstance(derivatives, list):
        raise RestoreError(f"{package.name}: manifiesto con derivatives no válido")
    seen_derivatives = set()
    for entry in derivatives:
        if not isinstance(entry, dict) or not _is_derivative_arcname(str(entry.get("path", ""))):
            raise RestoreError(
                f"{package.name}: derivado con ruta no canónica en manifiesto: "
                f"{entry.get('path') if isinstance(entry, dict) else entry!r}")
        if not _SHA_RE.match(str(entry.get("sha256", ""))):
            raise RestoreError(
                f"{package.name}: sha256 de derivado no válido: {entry.get('path')!r}")
        if not isinstance(entry.get("size"), int) or entry["size"] < 0:
            raise RestoreError(
                f"{package.name}: tamaño de derivado no válido: {entry.get('path')!r}")
        if entry["path"] in seen_derivatives:
            raise RestoreError(
                f"{package.name}: derivado duplicado en manifiesto: {entry['path']!r}")
        seen_derivatives.add(entry["path"])
    for entry in files:
        for key in ("thumbnail", "preview"):
            ref = entry.get(key)
            if ref is not None and ref not in seen_derivatives:
                raise RestoreError(
                    f"{package.name}: {key} de {entry.get('name')!r} referencia un "
                    f"derivado no listado en el manifiesto: {ref!r}")
        # taken_at/taken_source son opcionales (paquetes <1.10.0/1.10.1
        # no los traen); si vienen deben ser epoch entero o null y una
        # fuente conocida o null. El catálogo manda al restaurar.
        taken_at = entry.get("taken_at")
        if taken_at is not None and (
                isinstance(taken_at, bool) or not isinstance(taken_at, int)):
            raise RestoreError(
                f"{package.name}: taken_at no válido para {entry.get('name')!r}")
        taken_source = entry.get("taken_source")
        if taken_source is not None and taken_source not in (
                "exif", "mediastore", "container", "pdf",
                "date_modified", "filename"):
            raise RestoreError(
                f"{package.name}: taken_source no válido para "
                f"{entry.get('name')!r}")
    # Álbumes opcionales en el manifest (1.10.0; tema en 1.13.0):
    # informativos, el catálogo snapshot es la fuente autoritativa
    # al restaurar. Las claves de tema son opcionales (paquetes
    # antiguos), pero si vienen deben ser valores seguros: el acento
    # es una paleta Aurora validada, nunca un color libre.
    albums = manifest.get("albums", [])
    if not isinstance(albums, list):
        raise RestoreError(f"{package.name}: manifiesto con albums no válido")
    seen_albums = set()
    for entry in albums:
        if not isinstance(entry, dict) \
                or not isinstance(entry.get("id"), str) or not entry["id"] \
                or not isinstance(entry.get("name"), str) \
                or not isinstance(entry.get("file_ids"), list) \
                or not all(isinstance(fid, str) for fid in entry["file_ids"]):
            raise RestoreError(
                f"{package.name}: entrada de álbum no válida en manifiesto")
        for key, allowed in (
                ("template", ("viaje", "familia", "trabajo", "minimal")),
                ("accent", ("default", "oceano", "bosque", "atardecer")),
                ("cover_mode", ("auto", "chosen")),
                ("sort_order", ("chronological", "reverse_chronological",
                                "name", "manual"))):
            if key in entry and entry[key] not in allowed:
                raise RestoreError(
                    f"{package.name}: {key} de álbum no válido en "
                    f"manifiesto: {entry[key]!r}")
        description = entry.get("description", "")
        if not isinstance(description, str) or len(description) > 500:
            raise RestoreError(
                f"{package.name}: descripción de álbum no válida en "
                "manifiesto")
        chosen = entry.get("chosen_cover_file_id")
        if chosen is not None and (not isinstance(chosen, str)
                                   or not chosen or len(chosen) > 128):
            raise RestoreError(
                f"{package.name}: chosen_cover_file_id no válido en "
                "manifiesto")
        if entry["id"] in seen_albums:
            raise RestoreError(
                f"{package.name}: álbum duplicado en manifiesto: {entry['id']!r}")
        seen_albums.add(entry["id"])
    # Versiones/etiquetas (1.15.0) opcionales en paquetes antiguos.
    versions = manifest.get("versions", [])
    if not isinstance(versions, list):
        raise RestoreError(f"{package.name}: manifiesto con versions no válido")
    seen_versions = set()
    for entry in versions:
        if not isinstance(entry, dict) \
                or not isinstance(entry.get("id"), str) or not entry["id"] \
                or not isinstance(entry.get("file_id"), str) \
                or not isinstance(entry.get("version_no"), int) \
                or entry["version_no"] < 1:
            raise RestoreError(
                f"{package.name}: entrada de versión no válida en manifiesto")
        sha = entry.get("sha256", "")
        if not _SHA_RE.match(str(sha)) \
                or entry.get("object") != object_relpath(sha) \
                or not isinstance(entry.get("size"), int) \
                or entry["size"] < 0:
            raise RestoreError(
                f"{package.name}: versión con objeto no canónico en manifiesto")
        if entry["id"] in seen_versions:
            raise RestoreError(
                f"{package.name}: versión duplicada en manifiesto")
        seen_versions.add(entry["id"])
        for key in ("thumbnail", "preview"):
            ref = entry.get(key)
            if ref is not None and ref not in seen_derivatives:
                raise RestoreError(
                    f"{package.name}: {key} de versión referencia un "
                    f"derivado no listado: {ref!r}")
    tags = manifest.get("tags", [])
    if not isinstance(tags, list) or not all(
            isinstance(t, dict) and isinstance(t.get("id"), str)
            and isinstance(t.get("name"), str) and len(t["name"]) <= 40
            for t in tags):
        raise RestoreError(f"{package.name}: manifiesto con tags no válido")
    return manifest


def verify_package(path: Path, tmp_dir: Path) -> PackageInfo:
    """Verify one package fully (streaming); extract only its catalog to tmp."""
    _verify_sidecar(path)
    info = PackageInfo(path=path, manifest={})
    manifest = None
    seen_names: set[str] = set()
    with _open_package(path) as tar:
        for member in tar:
            name = _safe_member_name(member, path)
            kind = _classify(name, path)
            if member.isdir():
                continue
            if name in seen_names:
                raise RestoreError(f"{path.name}: entrada duplicada en el paquete: {name!r}")
            seen_names.add(name)
            handle = tar.extractfile(member)
            if handle is None:
                raise RestoreError(f"{path.name}: no se puede leer {name!r}")
            if kind == "object":
                sha = name.rsplit("/", 1)[1]
                actual_sha, actual_size = sha256_stream(handle)
                if actual_sha != sha:
                    raise RestoreError(
                        f"{path.name}: objeto corrupto {name} "
                        f"(SHA-256 real {actual_sha})")
                info.objects[sha] = actual_size
            elif kind == "derivative":
                info.derivatives[name] = sha256_stream(handle)
            elif kind == "manifest":
                try:
                    manifest = json.loads(handle.read().decode("utf-8"))
                except Exception as exc:
                    raise RestoreError(f"{path.name}: manifest.json ilegible ({exc})") from exc
            elif kind == "catalog":
                catalog_tmp = tmp_dir / f"catalog-{len(seen_names)}-{path.name}.sqlite3"
                with catalog_tmp.open("wb") as out:
                    shutil.copyfileobj(handle, out, _CHUNK)
                info.catalog_path = catalog_tmp
            # README.txt: nothing to verify.
    if manifest is None:
        raise RestoreError(f"{path.name}: falta manifest.json")
    if info.catalog_path is None:
        raise RestoreError(f"{path.name}: falta catalog.sqlite3")
    info.manifest = _validate_manifest(manifest, path)
    for entry in info.manifest["files"]:
        sha = entry["sha256"]
        if sha not in info.objects:
            raise RestoreError(
                f"{path.name}: el manifiesto referencia un objeto ausente "
                f"del paquete: {entry.get('name')!r} ({sha})")
        if info.objects[sha] != entry["size"]:
            raise RestoreError(
                f"{path.name}: tamaño de objeto no coincide con el manifiesto "
                f"para {entry.get('name')!r} ({info.objects[sha]} != {entry['size']})")
    for entry in info.manifest.get("versions", []):
        sha = entry["sha256"]
        if sha not in info.objects or info.objects[sha] != entry["size"]:
            raise RestoreError(
                f"{path.name}: el manifiesto referencia un objeto de "
                f"versión ausente o con tamaño distinto ({sha})")
    manifest_derivatives = {
        entry["path"]: (entry["sha256"], entry["size"])
        for entry in info.manifest.get("derivatives", [])
    }
    if set(info.derivatives) != set(manifest_derivatives):
        missing = sorted(set(manifest_derivatives) - set(info.derivatives))
        extra = sorted(set(info.derivatives) - set(manifest_derivatives))
        raise RestoreError(
            f"{path.name}: derivados del paquete no coinciden con el manifiesto "
            f"(ausentes: {missing}, no listados: {extra})")
    for arcname, expected in manifest_derivatives.items():
        if info.derivatives[arcname] != expected:
            raise RestoreError(
                f"{path.name}: derivado corrupto {arcname} "
                f"(SHA-256/tamaño reales {info.derivatives[arcname]}, "
                f"esperados {expected})")
    _check_catalog(info.catalog_path, path)
    conn = sqlite3.connect(f"file:{info.catalog_path}?mode=ro", uri=True)
    try:
        info.catalog_backup_ids = {r[0] for r in conn.execute("SELECT id FROM backups")}
    finally:
        conn.close()
    return info


def _check_catalog(catalog_path: Path, package: Path) -> None:
    try:
        conn = sqlite3.connect(f"file:{catalog_path}?mode=ro", uri=True)
        try:
            result = conn.execute("PRAGMA integrity_check").fetchone()[0]
            if result != "ok":
                raise RestoreError(
                    f"{package.name}: catalog.sqlite3 no pasa integrity_check: {result}")
            tables = {r[0] for r in conn.execute(
                "SELECT name FROM sqlite_master WHERE type='table'")}
        finally:
            conn.close()
    except sqlite3.Error as exc:
        raise RestoreError(f"{package.name}: catalog.sqlite3 ilegible ({exc})") from exc
    missing = {"files", "uploads", "backups", "backup_items"} - tables
    if missing:
        raise RestoreError(
            f"{package.name}: catalog.sqlite3 sin tablas esperadas: {sorted(missing)}")
    # Álbumes (1.10.0): ambas tablas o ninguna; un snapshot parcial es
    # ajeno/corrupto y la migración del servidor no debe adivinar.
    if ("tags" in tables) != ("taggings" in tables):
        raise RestoreError(
            f"{package.name}: catalog.sqlite3 con etiquetas incompletas "
            "(tags/taggings)")
    if ("albums" in tables) != ("album_files" in tables):
        raise RestoreError(
            f"{package.name}: catalog.sqlite3 con álbumes incompletos "
            "(albums/album_files)")


def _catalog_albums_count(catalog_path: Path) -> int:
    conn = sqlite3.connect(f"file:{catalog_path}?mode=ro", uri=True)
    try:
        tables = {r[0] for r in conn.execute(
            "SELECT name FROM sqlite_master WHERE type='table'")}
        if "albums" not in tables:
            return 0
        return conn.execute("SELECT COUNT(*) FROM albums").fetchone()[0]
    finally:
        conn.close()


def _catalog_files(catalog_path: Path) -> list[dict]:
    conn = sqlite3.connect(f"file:{catalog_path}?mode=ro", uri=True)
    conn.row_factory = sqlite3.Row
    try:
        return [dict(r) for r in conn.execute(
            "SELECT id, name, size, sha256, deleted_at FROM files")]
    finally:
        conn.close()


# --------------------------------------------------------------------------
# Restore
# --------------------------------------------------------------------------
def _extract_objects(info: PackageInfo, dest: Path) -> tuple[int, int]:
    return _extract_members(info, dest, "object")


def _extract_derivatives(info: PackageInfo, dest: Path) -> tuple[int, int]:
    return _extract_members(info, dest, "derivative")


def _extract_members(info: PackageInfo, dest: Path, kind: str) -> tuple[int, int]:
    """Extract objects/derivatives of one package, re-verifying hashes."""
    extracted = 0
    extracted_bytes = 0
    with _open_package(info.path) as tar:
        for member in tar:
            name = _safe_member_name(member, info.path)
            if member.isdir() or _classify(name, info.path) != kind:
                continue
            if kind == "object":
                sha, expected_size = name.rsplit("/", 1)[1], info.objects.get(
                    name.rsplit("/", 1)[1])
            else:
                sha, expected_size = info.derivatives[name]
            target = dest / name
            target.parent.mkdir(parents=True, exist_ok=True)
            handle = tar.extractfile(member)
            if handle is None:
                raise RestoreError(f"{info.path.name}: no se puede leer {name!r}")
            tmp = target.with_name(target.name + ".restore-tmp")
            digest = hashlib.sha256()
            size = 0
            with tmp.open("wb") as out:
                for chunk in iter(lambda: handle.read(_CHUNK), b""):
                    digest.update(chunk)
                    size += len(chunk)
                    out.write(chunk)
            if digest.hexdigest() != sha or size != expected_size:
                tmp.unlink(missing_ok=True)
                raise RestoreError(f"{info.path.name}: entrada corrupta al extraer {name}")
            if target.is_file() and sha256_file(target)[0] == sha:
                tmp.unlink()  # already restored from an earlier package
            else:
                os.replace(tmp, target)
                extracted += 1
                extracted_bytes += size
    return extracted, extracted_bytes


def _columns(conn: sqlite3.Connection, table: str) -> set[str]:
    return {r[1] for r in conn.execute(f"PRAGMA table_info({table})")}


def _restored_derivative_path(dest: Path, stored_path) -> str | None:
    """Map a catalog thumb/preview path onto the restored layout.

    Client derivatives live under derivatives/client/, server ones
    directly under derivatives/. Returns None when the derivative was
    not restored (old package, or referenced only by a trashed row):
    the catalog then nulls it and the API falls back gracefully.
    """
    if not stored_path:
        return None
    stored = Path(stored_path)
    if stored.parent.name == "client":
        candidate = dest / "derivatives" / "client" / stored.name
    else:
        candidate = dest / "derivatives" / stored.name
    return str(candidate) if candidate.is_file() else None


def _sanitize_restored_album_themes(conn) -> None:
    """Tema de álbum seguro tras restaurar (1.13.0).

    Catálogos pre-v7 sin columnas: nada que hacer, la migración del
    servidor añade defectos al arrancar. Con columnas, valores
    ajenos caen a defectos y una portada elegida que no es miembro
    miembro se olvida (modo automático); si solo está en papelera
    se conserva y la API cae a la automática hasta que vuelva."""
    album_cols = _columns(conn, "albums")
    if "template" not in album_cols:
        return
    conn.execute(
        """UPDATE albums SET template='minimal'
           WHERE template IS NULL OR template NOT IN
             ('viaje','familia','trabajo','minimal')""")
    conn.execute(
        "UPDATE albums SET description='' WHERE description IS NULL")
    conn.execute(
        "UPDATE albums SET description=substr(description,1,500) "
        "WHERE length(description)>500")
    conn.execute(
        """UPDATE albums SET accent='default'
           WHERE accent IS NULL OR accent NOT IN
             ('default','oceano','bosque','atardecer')""")
    conn.execute(
        """UPDATE albums SET sort_order='reverse_chronological'
           WHERE sort_order IS NULL OR sort_order NOT IN
             ('chronological','reverse_chronological','name','manual')""")
    conn.execute(
        """UPDATE albums SET cover_mode='auto',
               chosen_cover_file_id=NULL
           WHERE cover_mode IS NULL OR cover_mode NOT IN ('auto','chosen')
              OR (cover_mode='chosen' AND NOT EXISTS (
                    SELECT 1 FROM album_files af
                      JOIN files f ON f.id = af.file_id
                     WHERE af.album_id = albums.id
                       AND af.file_id = albums.chosen_cover_file_id))""")


def _rewrite_catalog(dest: Path, packages: list[PackageInfo],
                     copy_packages: bool) -> dict:
    stats = {"derivatives_nulled": 0, "uploads_cleaned": 0,
             "devices_removed": 0, "audit_rows_removed": 0,
             "shares_removed": 0, "activity_rows_removed": 0,
             "albums_restored": 0, "album_relations_pruned": 0,
             "versions_restored": 0, "tags_restored": 0,
             "comments_restored": 0, "annotations_pruned": 0}
    conn = sqlite3.connect(dest / "catalog.sqlite3", timeout=30)
    conn.row_factory = sqlite3.Row
    try:
        conn.execute("PRAGMA foreign_keys=ON")
        # Never resurrect paired/revoked devices or import token hashes
        # from a package: drop devices/audit_log if the snapshot has
        # them (new packages do not). VACUUM below purges the pages.
        tables = {r[0] for r in conn.execute(
            "SELECT name FROM sqlite_master WHERE type='table'")}
        for table, key in (("devices", "devices_removed"),
                           ("audit_log", "audit_rows_removed"),
                           ("shares", "shares_removed"),
                           ("activity_log", "activity_rows_removed"),
                           ("file_locations", "activity_rows_removed"),
                           ("location_settings", "activity_rows_removed"),
                           ("guests", "activity_rows_removed"),
                           ("sync_pins", "activity_rows_removed"),
                           ("invitations", "activity_rows_removed"),
                           ("remote_access_settings",
                            "activity_rows_removed")):
            if table in tables:
                stats[key] = conn.execute(
                    f"SELECT COUNT(*) FROM {table}").fetchone()[0]
                conn.execute(f"DROP TABLE {table}")
        # Álbumes/taken_at/taken_source se conservan del snapshot;
        # solo se podan relaciones colgantes de un catálogo ajeno sin
        # FKs. Paquetes antiguos sin tablas: albums_restored=0 y la
        # migración del servidor las crea vacías al arrancar.
        if "albums" in tables and "album_files" in tables:
            stats["albums_restored"] = conn.execute(
                "SELECT COUNT(*) FROM albums").fetchone()[0]
            cursor = conn.execute(
                """DELETE FROM album_files
                   WHERE album_id NOT IN (SELECT id FROM albums)
                      OR file_id NOT IN (SELECT id FROM files)""")
            stats["album_relations_pruned"] = cursor.rowcount
            _sanitize_restored_album_themes(conn)
        # Versiones/etiquetas/comentarios del snapshot (1.15.0):
        # podar colgantes y reescribir rutas de versión al destino.
        if "file_versions" in tables:
            cursor = conn.execute(
                "DELETE FROM file_versions WHERE file_id NOT IN "
                "(SELECT id FROM files)")
            stats["annotations_pruned"] += cursor.rowcount
            for row in conn.execute(
                    "SELECT id, sha256, thumb_path, preview_path "
                    "FROM file_versions").fetchall():
                conn.execute(
                    "UPDATE file_versions SET object_path=?, "
                    "thumb_path=?, preview_path=? WHERE id=?",
                    (str(dest / object_relpath(row["sha256"])),
                     _restored_derivative_path(dest, row["thumb_path"]),
                     _restored_derivative_path(dest, row["preview_path"]),
                     row["id"]))
            stats["versions_restored"] = conn.execute(
                "SELECT COUNT(*) FROM file_versions").fetchone()[0]
        if "taggings" in tables:
            cursor = conn.execute(
                """DELETE FROM taggings
                    WHERE tag_id NOT IN (SELECT id FROM tags)
                       OR (target_type='file' AND target_id NOT IN
                           (SELECT id FROM files))
                       OR (target_type='album' AND target_id NOT IN
                           (SELECT id FROM albums))
                       OR target_type NOT IN ('file','album')"""
                if "albums" in tables else
                """DELETE FROM taggings
                    WHERE tag_id NOT IN (SELECT id FROM tags)
                       OR target_type<>'file'
                       OR target_id NOT IN (SELECT id FROM files)""")
            stats["annotations_pruned"] += cursor.rowcount
            conn.execute(
                "DELETE FROM tags WHERE id NOT IN "
                "(SELECT tag_id FROM taggings)")
            stats["tags_restored"] = conn.execute(
                "SELECT COUNT(*) FROM tags").fetchone()[0]
        if "comments" in tables:
            cursor = conn.execute(
                """DELETE FROM comments
                    WHERE (target_type='file' AND target_id NOT IN
                           (SELECT id FROM files))
                       OR (target_type='album' AND target_id NOT IN
                           (SELECT id FROM albums))
                       OR target_type NOT IN ('file','album')"""
                if "albums" in tables else
                """DELETE FROM comments
                    WHERE target_type<>'file'
                       OR target_id NOT IN (SELECT id FROM files)""")
            stats["annotations_pruned"] += cursor.rowcount
            stats["comments_restored"] = conn.execute(
                "SELECT COUNT(*) FROM comments").fetchone()[0]
        file_cols = _columns(conn, "files")
        for row in conn.execute(
                "SELECT id, sha256, thumb_path, preview_path, status FROM files").fetchall():
            thumb = _restored_derivative_path(dest, row["thumb_path"])
            preview = _restored_derivative_path(dest, row["preview_path"])
            if (row["thumb_path"] and not thumb) or (row["preview_path"] and not preview):
                stats["derivatives_nulled"] += 1
            status = row["status"]
            if status == "processed" and not (thumb and preview):
                status = "stored"  # API falls back to the original
            conn.execute(
                "UPDATE files SET object_path=?, thumb_path=?, preview_path=?, status=? "
                "WHERE id=?",
                (str(dest / object_relpath(row["sha256"])), thumb, preview, status, row["id"]),
            )
        # Incomplete uploads: their temp files are not in any package.
        cursor = conn.execute("DELETE FROM uploads WHERE status='uploading'")
        stats["uploads_cleaned"] = cursor.rowcount
        for row in conn.execute("SELECT id, temp_path FROM uploads").fetchall():
            if row["temp_path"]:
                conn.execute(
                    "UPDATE uploads SET temp_path=? WHERE id=?",
                    (str(dest / "uploads" / Path(row["temp_path"]).name), row["id"]),
                )
        # Existing backup rows point at the restored backups/ directory.
        for row in conn.execute("SELECT id, filename FROM backups").fetchall():
            conn.execute(
                "UPDATE backups SET package_path=? WHERE id=?",
                (str(dest / "backups" / Path(row["filename"]).name), row["id"]),
            )
        # Packages supplied to restore are external copies: register them as
        # confirmed and mark their files backed up. The last package's own
        # row is not in its catalog snapshot, so this also creates it.
        for info in packages:
            package_sha, package_size = sha256_file(info.path)
            filename = info.path.name
            conn.execute(
                """INSERT INTO backups(id,filename,package_path,package_sha256,size,
                                       file_count,created_at,confirmed_at)
                   VALUES(?,?,?,?,?,?,?,?)
                   ON CONFLICT(id) DO UPDATE SET
                       filename=excluded.filename,
                       package_path=excluded.package_path,
                       package_sha256=excluded.package_sha256,
                       size=excluded.size,
                       file_count=excluded.file_count,
                       confirmed_at=COALESCE(backups.confirmed_at, excluded.confirmed_at)""",
                (info.backup_id, filename, str(dest / "backups" / filename),
                 package_sha, package_size, len(info.manifest["files"]),
                 info.created_at, info.created_at),
            )
            for entry in info.manifest["files"]:
                conn.execute(
                    """INSERT OR IGNORE INTO backup_items(backup_id,file_id)
                       SELECT ?, id FROM files WHERE id=?""",
                    (info.backup_id, entry["id"]),
                )
                conn.execute(
                    "UPDATE files SET backed_up_at=COALESCE(backed_up_at, ?) WHERE id=?",
                    (info.created_at, entry["id"]),
                )
            if copy_packages:
                shutil.copyfile(info.path, dest / "backups" / filename)
        conn.commit()
        conn.execute("PRAGMA journal_mode=DELETE")
        # Rebuild so pages that held device token hashes are gone.
        conn.execute("VACUUM")
        conn.commit()
    finally:
        conn.close()
    _ = file_cols  # columns checked implicitly; base schema is required
    return stats



# -- Paquetes cifrados RDBK1 (C3) ---------------------------------------
# Misma construcción que redmi_drive/backup_crypto.py, duplicada a
# propósito: esta herramienta debe funcionar sola, sin el paquete
# del servidor, en un PC de rescate. La frase se pide por getpass o
# REDMI_BACKUP_PASSPHRASE; nunca por argv (quedaría en el historial).
def _decrypt_rdbk(src_path: Path, dst_path: Path, passphrase: str) -> None:
    with open(src_path, "rb") as src:
        header_line = src.readline(4097)
        try:
            header = json.loads(header_line)
            assert header["magic"] == "RDBK1" and header["version"] == 1
            salt = base64.b64decode(header["salt"], validate=True)
            nonce = base64.b64decode(header["nonce"], validate=True)
            iterations = int(header["iterations"])
            chunk_size = int(header["chunk_size"])
        except Exception:
            raise RestoreError(f"Cabecera RDBK1 no válida: {src_path.name}")
        material = hashlib.pbkdf2_hmac(
            "sha256", passphrase.encode(), salt, iterations, dklen=64)
        enc_key, mac_key = material[:32], material[32:]
        header_hash = hashlib.sha256(header_line).digest()
        index = block = 0
        with open(dst_path, "wb") as dst:
            while True:
                raw = src.read(4)
                if len(raw) < 4:
                    raise RestoreError("Paquete cifrado truncado")
                (length,) = struct.unpack(">I", raw)
                if length > chunk_size:
                    raise RestoreError("Chunk RDBK1 demasiado grande")
                mac = src.read(32)
                ciphertext = src.read(length) if length else b""
                if len(mac) < 32 or len(ciphertext) < length:
                    raise RestoreError("Paquete cifrado truncado")
                expected = hmac.new(
                    mac_key,
                    header_hash + struct.pack(">QI", index, length)
                    + ciphertext, hashlib.sha256).digest()
                if not hmac.compare_digest(mac, expected):
                    dst_path.unlink(missing_ok=True)
                    raise RestoreError(
                        "Frase incorrecta o paquete cifrado alterado; "
                        "no se ha restaurado nada")
                if length == 0:
                    break
                stream = bytearray()
                b = block
                while len(stream) < length:
                    stream += hmac.new(
                        enc_key, nonce + struct.pack(">Q", b),
                        hashlib.sha256).digest()
                    b += 1
                block += (length + 31) // 32
                plain = (int.from_bytes(ciphertext, "little")
                         ^ int.from_bytes(bytes(stream[:length]),
                                          "little")
                         ).to_bytes(length, "little")
                dst.write(plain)
                index += 1


def restore_packages(package_paths, dest=None, *, force=False,
                     allow_incomplete=False, verify_only=False,
                     copy_packages=False) -> dict:
    """Verify and (unless verify_only) restore packages in the given order."""
    paths = [Path(p).expanduser() for p in package_paths]
    if not paths:
        raise RestoreError("Hay que indicar al menos un paquete")
    dest_path = Path(dest).expanduser().resolve() if dest else None
    if not verify_only and dest_path is None:
        raise RestoreError("Falta --dest (o usa --verify-only)")

    with tempfile.TemporaryDirectory(prefix="redmi-restore-") as tmp:
        tmp_dir = Path(tmp)
        plain_paths = []
        for p in paths:
            if p.suffix == ".rdbk":
                passphrase = os.environ.get("REDMI_BACKUP_PASSPHRASE") \
                    or getpass.getpass(
                        f"Frase de backup para {p.name}: ")
                plain = tmp_dir / (p.stem + ".tar.gz")
                _decrypt_rdbk(p, plain, passphrase)
                plain_paths.append(plain)
            else:
                plain_paths.append(p)
        packages = [verify_package(p, tmp_dir) for p in plain_paths]
        seen_ids = set()
        for info in packages:
            if info.backup_id in seen_ids:
                raise RestoreError(f"Paquete duplicado: {info.path.name} ({info.backup_id})")
            seen_ids.add(info.backup_id)
        for previous, current in zip(packages, packages[1:]):
            if current.created_at < previous.created_at:
                raise RestoreError(
                    "Los paquetes deben pasarse en orden, del más antiguo al más "
                    f"nuevo: {current.path.name} es anterior a {previous.path.name}")
        # created_at has second resolution, so also use the catalogs: a
        # package snapshot contains every backup created before it. If an
        # earlier-listed package already knows a later-listed one, the
        # order is wrong.
        for index, info in enumerate(packages):
            later_ids = {p.backup_id for p in packages[index + 1:]}
            known_later = info.catalog_backup_ids & later_ids
            if known_later:
                raise RestoreError(
                    "Los paquetes deben pasarse en orden, del más antiguo al más "
                    f"nuevo: {info.path.name} ya contiene en su catálogo un "
                    "paquete que va después en la lista")

        available: dict[str, int] = {}
        for info in packages:
            available.update(info.objects)
        catalog = packages[-1].catalog_path
        files = _catalog_files(catalog)
        live = [f for f in files if f["deleted_at"] is None]
        trashed = [f for f in files if f["deleted_at"] is not None]

        def object_available(entry) -> bool:
            sha = entry["sha256"]
            if available.get(sha) == entry["size"]:
                return True
            if dest_path is not None and force:
                candidate = dest_path / object_relpath(sha)
                if candidate.is_file():
                    actual_sha, actual_size = sha256_file(candidate)
                    return actual_sha == sha and actual_size == entry["size"]
            return False

        missing_live = [f for f in live if not object_available(f)]
        missing_trashed = [f for f in trashed if not object_available(f)]
        summary = {
            "packages": [str(p) for p in paths],
            "backup_ids": [i.backup_id for i in packages],
            "verify_only": verify_only,
            "dest": str(dest_path) if dest_path else None,
            "catalog_files_live": len(live),
            "catalog_files_trashed": len(trashed),
            "albums_in_catalog": _catalog_albums_count(catalog),
            "objects_in_packages": len(available),
            "derivatives_in_packages": len(
                {arc for info in packages for arc in info.derivatives}),
            "missing_live_files": [
                {"id": f["id"], "name": f["name"], "sha256": f["sha256"]}
                for f in missing_live[:50]
            ],
            "missing_live_count": len(missing_live),
            "missing_trashed_count": len(missing_trashed),
            "warnings": [],
        }
        if missing_trashed:
            summary["warnings"].append(
                f"{len(missing_trashed)} archivo(s) en papelera sin objeto en los "
                "paquetes; quedan en el catálogo pero no se podrán descargar")
        if missing_live and not allow_incomplete and not verify_only:
            names = ", ".join(f["name"] for f in missing_live[:5])
            raise RestoreError(
                f"Faltan objetos de {len(missing_live)} archivo(s) vivo(s) del "
                f"catálogo ({names}); probablemente falta un paquete incremental "
                "anterior. Pasa todos los paquetes confirmados en orden o usa "
                "--allow-incomplete para restaurar igualmente")
        if verify_only:
            summary["ok"] = not missing_live
            return summary

        assert dest_path is not None
        if dest_path.exists() and any(dest_path.iterdir()) and not force:
            raise RestoreError(
                f"El destino {dest_path} no está vacío; usa un directorio nuevo "
                "o --force si sabes que quieres restaurar sobre él")
        for name in _LAYOUT_DIRS:
            (dest_path / name).mkdir(parents=True, exist_ok=True)

        extracted = extracted_bytes = 0
        derivatives_extracted = 0
        for info in packages:
            count, size = _extract_objects(info, dest_path)
            extracted += count
            extracted_bytes += size
            count, _size = _extract_derivatives(info, dest_path)
            derivatives_extracted += count

        # Install the last package's catalog snapshot atomically. Stale WAL
        # files from a previous catalog in dest would corrupt the new one.
        for suffix in ("-wal", "-shm", "-journal"):
            (dest_path / f"catalog.sqlite3{suffix}").unlink(missing_ok=True)
        catalog_tmp = dest_path / ".catalog.restore-tmp"
        shutil.copyfile(catalog, catalog_tmp)
        os.replace(catalog_tmp, dest_path / "catalog.sqlite3")

        stats = _rewrite_catalog(dest_path, packages, copy_packages)
        summary.update({
            "ok": True,
            "objects_extracted": extracted,
            "derivatives_extracted": derivatives_extracted,
            "bytes_extracted": extracted_bytes,
            "derivatives_nulled": stats["derivatives_nulled"],
            "uploads_cleaned": stats["uploads_cleaned"],
            "devices_removed": stats["devices_removed"],
            "audit_rows_removed": stats["audit_rows_removed"],
            "shares_removed": stats["shares_removed"],
            "albums_restored": stats["albums_restored"],
            "album_relations_pruned": stats["album_relations_pruned"],
            "versions_restored": stats["versions_restored"],
            "tags_restored": stats["tags_restored"],
            "comments_restored": stats["comments_restored"],
            "annotations_pruned": stats["annotations_pruned"],
            "packages_copied": copy_packages,
        })
        if missing_live:
            summary["warnings"].append(
                f"Restauración incompleta aceptada con --allow-incomplete: "
                f"{len(missing_live)} archivo(s) vivo(s) sin objeto")
        return summary


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="Verifica/restaura paquetes incrementales de Redmi Drive en orden.")
    parser.add_argument("packages", nargs="+", type=Path,
                        help="Paquetes .tar.gz o .rdbk (cifrados) del más antiguo al más nuevo")
    parser.add_argument("--dest", type=Path, default=None,
                        help="Directorio de datos destino (layout objects/.../catalog.sqlite3)")
    parser.add_argument("--verify-only", "--dry-run", action="store_true",
                        dest="verify_only",
                        help="Dry-run guiado: verificar paquetes (.tar.gz o "
                             ".rdbk cifrados) y completitud; no escribir nada")
    parser.add_argument("--force", action="store_true",
                        help="Permitir restaurar sobre un destino no vacío")
    parser.add_argument("--allow-incomplete", action="store_true",
                        help="Restaurar aunque falten objetos de paquetes anteriores")
    parser.add_argument("--copy-packages", action="store_true",
                        help="Copiar los .tar.gz a destino/backups/ (duplica espacio)")
    args = parser.parse_args(argv)
    try:
        summary = restore_packages(
            args.packages, args.dest, force=args.force,
            allow_incomplete=args.allow_incomplete,
            verify_only=args.verify_only, copy_packages=args.copy_packages)
    except RestoreError as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    if summary["verify_only"]:
        print("Verificación OK: paquetes íntegros y completos." if summary["ok"]
              else "Verificación: faltan objetos (ver missing_live_files).",
              file=sys.stderr)
        return 0 if summary["ok"] else 1
    print(f"Restaurado en {summary['dest']}: {summary['catalog_files_live']} "
          f"archivo(s) vivo(s), {summary['objects_extracted']} objeto(s). "
          "La frase de paso y el server_id no van en el backup: se crean al "
          "arrancar el servidor sobre este directorio (o se conservan los "
          "existentes si restauraste con --force sobre ellos).",
          file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
