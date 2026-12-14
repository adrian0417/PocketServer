#!/usr/bin/env python3
"""Bootstrap idempotente de plataforma (1.18.0, bloque A).

Sirve igual en un móvil antiguo con Termux y en un Linux cualquiera:
detecta capacidades, elige perfil low/medium/high, crea directorios,
escribe config declarativa sin secretos y el manifiesto del servicio
de ejemplo, y deja identidad/frase solo si no existían (nunca las
imprime ni las sobrescribe). Repetirlo no rompe ni duplica nada.

  python3 tools/bootstrap.py --data-dir ~/drive-data
  python3 tools/bootstrap.py --data-dir ~/drive-data --check
  python3 tools/bootstrap.py --data-dir ~/drive-data --dry-run
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from redmi_drive import __version__  # noqa: E402
from redmi_drive.config import Config  # noqa: E402
from redmi_drive.portable import (choose_profile, compatibility_report,  # noqa: E402
                                  detect_capabilities, pairing_payload,
                                  recommended_quota, validate_declarative)


def bootstrap(root: Path, data_dir: Path, *, profile_override="auto",
              host="0.0.0.0", port=8080, dry_run=False) -> dict:
    caps = detect_capabilities(data_dir)
    profile = choose_profile(caps, profile_override)
    config = Config(root=root, data_dir=data_dir, host=host, port=port,
                    profile=profile_override)
    created, kept = [], []
    if not dry_run:
        existed_token = config.token_path.exists()
        existed_id = config.server_id_path.exists()
        config.ensure_layout()
        (created if not existed_token else kept).append("frase maestra")
        (created if not existed_id else kept).append("server_id")
        platform_path = config.platform_config_path
        if platform_path.exists():
            kept.append("platform.json")
            declarative = validate_declarative(json.loads(
                platform_path.read_text(encoding="utf-8")))
        else:
            declarative = validate_declarative(
                {"profile": profile_override})
            platform_path.write_text(
                json.dumps(declarative, ensure_ascii=False, indent=2)
                + "\n", encoding="utf-8")
            created.append("platform.json")
        manifest_dir = config.services_dir / "notas"
        manifest_path = manifest_dir / "service.json"
        if manifest_path.exists():
            kept.append("manifiesto notas")
        else:
            manifest_dir.mkdir(parents=True, exist_ok=True)
            manifest_path.write_text(json.dumps({
                "id": "notas-ejemplo", "name": "Notas (copia editable)",
                "description": "Copia del ejemplo para editar; el "
                               "builtin notas sigue disponible.",
                "command": ["{python}", "{root}/examples/notes_service.py"],
                "on_demand": True, "idle_stop_seconds": 300,
            }, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
            created.append("manifiesto notas-ejemplo")
    else:
        declarative = validate_declarative({"profile": profile_override})
    return {
        "version": __version__,
        "adapter": caps.adapter,
        "profile": profile.name,
        "profile_detail": profile.as_dict(),
        "capabilities": caps.as_dict(),
        "recommended_quota_bytes": recommended_quota(profile, caps),
        "data_dir": str(data_dir),
        "created": created, "kept": kept, "dry_run": dry_run,
        "declarative": declarative,
        "compatibility": compatibility_report(caps, profile),
        "pairing": pairing_payload(
            server_id=config.server_id or "(se genera al arrancar)",
            base_url=f"http://<IP-LAN>:{port}",
            version=__version__, profile=profile.name),
        "next_steps": [
            "Arranca: DRIVE_DATA_DIR=<data> python3 server.py "
            "(o ./install.sh --start)",
            "Abre la app en la misma Wi-Fi: descubrimiento LAN "
            "(mDNS/UDP/escaneo) o QR/URL de emparejamiento",
            "Introduce la frase maestra una vez (está en "
            "data/token.txt, no se imprime aquí) y queda un token "
            "de dispositivo revocable",
            "Sin abrir el router: todo queda en la LAN; los servicios "
            "escuchan en loopback tras el proxy autenticado",
        ],
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path,
                        default=Path(__file__).resolve().parent.parent)
    parser.add_argument("--data-dir", type=Path, required=True)
    parser.add_argument("--profile", default="auto",
                        choices=["auto", "low", "medium", "high"])
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=8080)
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--check", action="store_true",
                        help="solo diagnóstico de compatibilidad")
    args = parser.parse_args()
    result = bootstrap(args.root.resolve(),
                       args.data_dir.expanduser().resolve(),
                       profile_override=args.profile, host=args.host,
                       port=args.port,
                       dry_run=args.dry_run or args.check)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0 if result["compatibility"]["compatible"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
