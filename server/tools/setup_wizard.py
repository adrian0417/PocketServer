#!/usr/bin/env python3
"""Asistente de instalación servidor NestStore (fase 3, bloque 2).

Sirve para cualquier móvil antiguo con Termux y para Linux: detecta
hardware/perfil/almacenamiento/batería/red, diagnostica compatibilidad
y recuperación, y con --apply ejecuta el bootstrap idempotente (que
conserva identidad, frase y catálogo si ya existían). Sin secretos en
la salida; no borra nada; no abre el router.

  python3 tools/setup_wizard.py                 # diagnóstico
  python3 tools/setup_wizard.py --apply         # + bootstrap
  python3 tools/setup_wizard.py --data-dir DIR --json
"""
from __future__ import annotations

import argparse
import json
import socket
import sqlite3
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
sys.path.insert(0, str(Path(__file__).resolve().parent))

from redmi_drive import (DATA_DIR_NAME, LEGACY_DATA_DIR_NAME,  # noqa: E402
                         __version__)
from redmi_drive.portable import (choose_profile, detect_capabilities,  # noqa: E402
                                  pairing_payload, setup_report)


def default_data_dir(home: Path | None = None) -> Path:
    """Instalación nueva: neststore-data. Si existe el directorio
    legacy se reutiliza tal cual: migración de marca sin mover datos,
    sin perder emparejamiento ni server_id."""
    home = home or Path.home()
    legacy = home / LEGACY_DATA_DIR_NAME
    if legacy.is_dir():
        return legacy
    return home / DATA_DIR_NAME


def catalog_check(data_dir: Path) -> dict:
    """Integridad de solo lectura si ya hay catálogo; nunca escribe."""
    db = data_dir / "catalog.sqlite3"
    if not db.exists():
        return {"exists": False, "ok": True,
                "detail": "sin catálogo aún (instalación nueva)"}
    try:
        conn = sqlite3.connect(f"file:{db}?mode=ro", uri=True)
        try:
            result = conn.execute("PRAGMA quick_check").fetchone()[0]
            files = conn.execute(
                "SELECT COUNT(*) FROM files").fetchone()[0]
        finally:
            conn.close()
        return {"exists": True, "ok": result == "ok", "files": files,
                "detail": f"quick_check={result}, {files} archivos"}
    except sqlite3.Error as exc:
        return {"exists": True, "ok": False,
                "detail": f"catálogo ilegible: {exc}; restaura un "
                          "paquete de backup, no borres el directorio"}


def port_check(port: int) -> dict:
    with socket.socket() as sock:
        sock.settimeout(1)
        busy = sock.connect_ex(("127.0.0.1", port)) == 0
    return {"port": port, "listening": busy,
            "detail": (f"algo escucha ya en {port} (¿NestStore en "
                       "marcha? comprueba /health)" if busy else
                       f"puerto {port} libre para arrancar")}


def wizard(data_dir: Path, *, profile_override="auto", port=8080,
           apply=False) -> dict:
    caps = detect_capabilities(data_dir)
    profile = choose_profile(caps, profile_override)
    report = setup_report(caps, profile, version=__version__,
                          port=port, data_dir=str(data_dir))
    report["data_dir"] = str(data_dir)
    report["legacy_data_dir_reused"] = \
        data_dir.name == LEGACY_DATA_DIR_NAME
    report["identity_kept"] = (data_dir / "server-id.txt").exists()
    report["catalog"] = catalog_check(data_dir)
    report["port_check"] = port_check(port)
    report["pairing"] = pairing_payload(
        server_id="(el de /health al arrancar)",
        base_url=f"http://<IP-LAN>:{port}",
        version=__version__, profile=profile.name)
    if apply:
        import bootstrap as bootstrap_tool
        result = bootstrap_tool.bootstrap(
            Path(__file__).resolve().parent.parent, data_dir,
            profile_override=profile_override, port=port)
        report["bootstrap"] = {"created": result["created"],
                               "kept": result["kept"]}
    report["next_steps"] = [
        "Arranca: ./install.sh --start (o el supervisor de "
        "Termux:Boot si ya estaba configurado)",
        "En el móvil nuevo, misma Wi-Fi: abre NestStore y sigue el "
        "asistente, o pega el texto neststore://pair de /setup",
        "Introduce la frase maestra una sola vez en la app; queda "
        "un token de dispositivo revocable",
        "Deja el móvil servidor enchufado, sin restricciones de "
        "batería para Termux y con autoinicio permitido",
    ]
    return report


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data-dir", type=Path, default=None)
    parser.add_argument("--profile", default="auto",
                        choices=["auto", "low", "medium", "high"])
    parser.add_argument("--port", type=int, default=8080)
    parser.add_argument("--apply", action="store_true",
                        help="ejecuta el bootstrap idempotente")
    parser.add_argument("--json", action="store_true")
    args = parser.parse_args()
    data_dir = (args.data_dir.expanduser().resolve()
                if args.data_dir else default_data_dir())
    report = wizard(data_dir, profile_override=args.profile,
                    port=args.port, apply=args.apply)
    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        print(f"NestStore {__version__} · asistente servidor")
        print(f"Datos: {report['data_dir']}"
              + (" (legacy reutilizado, sin mover)" 
                 if report["legacy_data_dir_reused"] else ""))
        for step in report["steps"]:
            print(f" {'✓' if step['ok'] else '!'} {step['title']}: "
                  f"{step['detail']}")
        print(f" Catálogo: {report['catalog']['detail']}")
        print(f" Puerto: {report['port_check']['detail']}")
        print("Siguientes pasos:")
        for i, step in enumerate(report["next_steps"], 1):
            print(f" {i}. {step}")
    return 0 if report["compatible"] and report["catalog"]["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
