#!/usr/bin/env python3
"""Publica una APK como actualización activa del servidor NestStore.

Uso local o en Termux:
  python3 tools/publish_update.py app.apk --data-dir ~/neststore-data \
      --notes "Galería y correcciones"

Si hay `aapt2` disponible lee package/versionCode/versionName del APK;
en el móvil servidor (sin Android SDK) pásalos explícitamente:
  --package es.redmidrive.app --version-code 4 --version-name 1.3.0
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from redmi_drive.config import Config  # noqa: E402
from redmi_drive.services.updates import AppUpdateService  # noqa: E402


def read_badging(apk: Path) -> dict:
    candidates = [
        os.environ.get("AAPT2", ""),
        shutil.which("aapt2") or "",
        str(Path.home() / "workspace/tools/android-sdk/build-tools/35.0.0/aapt2"),
    ]
    for candidate in candidates:
        if candidate and Path(candidate).is_file():
            out = subprocess.run(
                [candidate, "dump", "badging", str(apk)],
                capture_output=True, text=True, timeout=30,
            )
            match = re.search(
                r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'",
                out.stdout,
            )
            if match:
                return {
                    "package": match.group(1),
                    "version_code": int(match.group(2)),
                    "version_name": match.group(3),
                }
    return {}


EXPECTED_SIGNER_SHA256 = os.environ.get(
    "EXPECTED_SIGNER_SHA256",
    "82641535e5a6de874ee69d346be5b09ad608403311bc19d7c795406ab551510f",
)


def signer_sha256(apk: Path) -> str:
    candidates = [
        os.environ.get("APKSIGNER", ""),
        shutil.which("apksigner") or "",
        str(Path.home() / "workspace/tools/android-sdk/build-tools/35.0.0/apksigner"),
    ]
    env = dict(os.environ)
    java_home = Path.home() / "workspace/tools/jdk"
    if java_home.is_dir():
        env["JAVA_HOME"] = str(java_home)
        env["PATH"] = f"{java_home / 'bin'}:{env.get('PATH', '')}"
    for candidate in candidates:
        if candidate and Path(candidate).is_file():
            out = subprocess.run(
                [candidate, "verify", "--print-certs", str(apk)],
                capture_output=True, text=True, timeout=60, env=env,
            )
            match = re.search(r"certificate SHA-256 digest: ([0-9a-f]+)", out.stdout)
            if match:
                return match.group(1)
    return ""


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--data-dir", type=Path, default=None,
                        help="Directorio de datos (por defecto DRIVE_DATA_DIR o ./data)")
    parser.add_argument("--updates-dir", type=Path, default=None)
    parser.add_argument("--package", default="")
    parser.add_argument("--version-code", type=int, default=0)
    parser.add_argument("--version-name", default="")
    parser.add_argument("--notes", default="")
    parser.add_argument("--min-server-version", default="")
    parser.add_argument("--filename", default="")
    parser.add_argument("--reference-apk", type=Path, default=None,
                        help="APK anterior conocida; el firmante debe coincidir")
    parser.add_argument("--allow-unknown-signer", action="store_true",
                        help="Solo para entornos sin apksigner; no usar en releases")
    args = parser.parse_args()

    actual_signer = signer_sha256(args.apk)
    if not actual_signer and not args.allow_unknown_signer:
        parser.error("No se pudo verificar el firmante con apksigner; publicación bloqueada")
    if actual_signer and actual_signer != EXPECTED_SIGNER_SHA256:
        parser.error(
            f"Firmante {actual_signer} != esperado {EXPECTED_SIGNER_SHA256}; "
            "publicación bloqueada para no romper la actualización in-app"
        )
    if args.reference_apk:
        reference_signer = signer_sha256(args.reference_apk)
        if not reference_signer or actual_signer != reference_signer:
            parser.error("El firmante difiere de la APK anterior conocida; publicación bloqueada")
    badging = read_badging(args.apk)
    package = args.package or badging.get("package", "")
    version_code = args.version_code or badging.get("version_code", 0)
    version_name = args.version_name or badging.get("version_name", "")
    if not package or not version_code or not version_name:
        parser.error(
            "No se pudo leer package/versionCode/versionName con aapt2; "
            "pásalos con --package/--version-code/--version-name"
        )
    if args.updates_dir:
        os.environ["DRIVE_UPDATES_DIR"] = str(args.updates_dir.expanduser())
    root = Path(__file__).resolve().parent.parent
    data_dir = (args.data_dir.expanduser().resolve() if args.data_dir
                else Path(os.environ.get("DRIVE_DATA_DIR", root / "data")).expanduser().resolve())
    config = Config(root=root, data_dir=data_dir)
    config.updates_dir.mkdir(parents=True, exist_ok=True)
    manifest = AppUpdateService(config).publish(
        args.apk,
        package=package,
        version_code=version_code,
        version_name=version_name,
        notes=args.notes,
        min_server_version=args.min_server_version,
        filename=args.filename or None,
    )
    print(json.dumps({"published": manifest, "updates_dir": str(config.updates_dir)},
                     ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
