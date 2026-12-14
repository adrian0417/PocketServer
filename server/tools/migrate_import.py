#!/usr/bin/env python3
"""Migración/importación segura (1.18.0; fiabilidad 1.25.0):
dry-run por defecto.

  python3 tools/migrate_import.py --source ~/drive-viejo --dest ~/drive-nuevo
  python3 tools/migrate_import.py --source paquete.tar.gz --dest ~/drive-nuevo --apply

Nunca sobrescribe un destino no vacío y nunca copia secretos
(token.txt, server-id.txt, tokens de servicio): el destino genera
identidad/frase nuevas y los dispositivos se re-emparejan. Para
paquetes de backup usa el restaurador existente como motor.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sqlite3
import shutil
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from redmi_drive.portable import migration_plan  # noqa: E402

_SKIP_NAMES = {"token.txt", "server-id.txt", "service-token.txt"}

_SECRET_TABLES = ("devices", "audit_log", "shares", "guests",
                  "device_profiles", "backup_schedule",
                  "reliability_settings", "integrity_runs",
                  "file_locations", "location_settings",
                  "sync_pins", "people_settings", "activity_log")


def _sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify_source(source: Path, manifest: dict | None = None,
                  *, hash_objects: bool = False) -> dict:
    """Verifica origen (directorio de datos) y, si se pasa, el
    manifiesto de migración exportado. Solo lectura."""
    catalog = source / "catalog.sqlite3"
    if not catalog.is_file():
        return {"verified": False, "reason": "sin catalog.sqlite3"}
    conn = sqlite3.connect(f"file:{catalog}?mode=ro", uri=True)
    try:
        integrity = [r[0] for r in conn.execute(
            "PRAGMA integrity_check")]
        rows = conn.execute(
            """SELECT sha256, MAX(size), MIN(object_path) FROM (
                 SELECT sha256, size, object_path FROM files
                 UNION ALL
                 SELECT sha256, size, object_path FROM file_versions
               ) GROUP BY sha256 ORDER BY sha256""").fetchall()
    finally:
        conn.close()
    missing, corrupt = [], []
    digest = hashlib.sha256()
    for sha, size, object_path in rows:
        digest.update(f"{sha}:{size}\n".encode())
        candidates = [Path(object_path),
                      source / "objects" / sha[:2] / sha[2:4] / sha]
        found = next((c for c in candidates if c.is_file()), None)
        if found is None:
            missing.append(sha)
        elif found.stat().st_size != size or (
                hash_objects and _sha256_file(found) != sha):
            corrupt.append(sha)
    result = {
        "verified": integrity == ["ok"] and not missing
        and not corrupt,
        "catalog_integrity_ok": integrity == ["ok"],
        "objects": len(rows),
        "objects_digest": digest.hexdigest(),
        "missing_objects": missing[:50],
        "corrupt_objects": corrupt[:50],
        "hashes_verified": bool(hash_objects),
    }
    if manifest is not None:
        if manifest.get("format") != "neststore-migration-v1":
            result.update(verified=False,
                          reason="manifiesto no válido")
        else:
            expected = set(manifest.get("object_hashes") or [])
            present = {r[0] for r in rows}
            result["manifest_digest_match"] =                 manifest.get("objects_digest") == digest.hexdigest()
            result["manifest_missing_count"] = len(expected - present)
            result["verified"] = bool(
                result["verified"]
                and result["manifest_digest_match"]
                and not (expected - present))
    return result


def scrub_catalog(dest: Path) -> None:
    """El catálogo copiado no debe resucitar dispositivos/enlaces ni
    importar hashes de tokens: se eliminan como en los backups."""
    catalog = dest / "catalog.sqlite3"
    if not catalog.is_file():
        return
    with open(catalog, "rb") as handle:
        if handle.read(16) != b"SQLite format 3\x00":
            return  # verify_source ya lo rechaza antes de aplicar
    conn = sqlite3.connect(catalog)
    try:
        for table in _SECRET_TABLES:
            conn.execute(f"DROP TABLE IF EXISTS {table}")
        cols = {r[1] for r in conn.execute("PRAGMA table_info(files)")}
        if "device_id" in cols:
            conn.execute("UPDATE files SET device_id=NULL")
        conn.commit()
        conn.execute("PRAGMA journal_mode=DELETE")
        conn.execute("VACUUM")
        conn.commit()
    finally:
        conn.close()
    for suffix in ("-wal", "-shm", "-journal"):
        Path(str(catalog) + suffix).unlink(missing_ok=True)


def apply_import(source: Path, dest: Path, plan: dict) -> dict:
    if not plan["ready"]:
        raise SystemExit(f"importación no lista: {plan}")
    dest.mkdir(parents=True, exist_ok=True)
    copied = 0
    if plan["kind"] == "backup_package":
        restore = Path(__file__).resolve().parent / "restore_backup.py"
        subprocess.run([sys.executable, str(restore), str(source),
                        "--dest", str(dest)], check=True)
        copied = 1
    else:
        for path in sorted(source.rglob("*")):
            if path.is_dir() or path.name in _SKIP_NAMES:
                continue
            if "private" in path.parts:  # tokens de servicio
                continue
            target = dest / path.relative_to(source)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(path, target)
            copied += 1
        scrub_catalog(dest)
    return {"applied": True, "copied_files": copied,
            "next_steps": [
                "Arranca con DRIVE_DATA_DIR=<dest> y comprueba /health",
                "Verifica conteo de catálogo y una descarga de muestra",
                "Re-empareja dispositivos con la frase nueva del destino",
                "Retira el origen solo tras esa verificación"]}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--dest", type=Path, required=True)
    parser.add_argument("--apply", action="store_true")
    parser.add_argument("--manifest", type=Path, default=None,
                        help="Manifiesto neststore-migration-v1 "
                             "exportado del origen")
    parser.add_argument("--verify-hashes", action="store_true",
                        help="SHA-256 completo de cada objeto "
                             "(lento con muchos GB)")
    args = parser.parse_args()
    source = args.source.expanduser().resolve()
    dest = args.dest.expanduser().resolve()
    plan = migration_plan(source, dest)
    result = {"plan": plan}
    if plan["kind"] == "data_dir":
        manifest = None
        if args.manifest:
            manifest = json.loads(
                args.manifest.expanduser().read_text(
                    encoding="utf-8"))
        result["verification"] = verify_source(
            source, manifest, hash_objects=args.verify_hashes)
        if args.apply and not result["verification"]["verified"]:
            print(json.dumps(result, ensure_ascii=False, indent=2))
            return 1
    if args.apply:
        result.update(apply_import(source, dest, plan))
    print(json.dumps(result, ensure_ascii=False, indent=2))
    verified = result.get("verification", {}).get("verified", True)
    return 0 if plan["ready"] and verified else 1


if __name__ == "__main__":
    raise SystemExit(main())
