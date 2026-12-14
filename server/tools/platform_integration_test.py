#!/usr/bin/env python3
"""Integración temporal bloque A+B: servidor real en puerto efímero,
datos sintéticos. Plataforma v1, catálogo, proxy bajo demanda,
401 sin credencial, parada y health. No toca datos reales."""
from __future__ import annotations

import json
import sys
import tempfile
import threading
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from redmi_drive.app import create_server
from redmi_drive.config import Config

ROOT = Path(__file__).resolve().parent.parent


def call(base, method, path, token=None, body=None):
    request = urllib.request.Request(
        base + path, method=method,
        data=json.dumps(body).encode() if body is not None else None,
        headers={**({"Authorization": f"Bearer {token}"} if token else {}),
                 "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            return response.status, json.loads(response.read() or b"{}")
    except urllib.error.HTTPError as exc:
        return exc.code, json.loads(exc.read() or b"{}")


def main() -> int:
    with tempfile.TemporaryDirectory() as tmp:
        config = Config(root=ROOT, data_dir=Path(tmp), host="127.0.0.1",
                        port=0, token="frase-integracion", profile="low")
        server = create_server(config)
        port = server.server_address[1]
        base = f"http://127.0.0.1:{port}"
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            status, health = call(base, "GET", "/health")
            assert status == 200 and health["version"] == "1.18.0", health
            assert health["api_version"] == "v1"
            assert health["profile"] == "low"
            for path in ("/api/v1/platform", "/api/v1/services",
                         "/svc/notas/notes"):
                status, _ = call(base, "GET", path)
                assert status == 401, (path, status)
            status, platform = call(base, "GET", "/api/v1/platform",
                                    "frase-integracion")
            assert status == 200 and platform["profile"]["name"] == "low"
            status, catalog = call(base, "GET", "/api/v1/services",
                                   "frase-integracion")
            ids = {s["id"]: s["status"] for s in catalog["services"]}
            assert ids == {"drive": "running", "notas": "stopped"}, ids
            # Arranque bajo demanda vía proxy autenticado.
            status, created = call(base, "POST", "/svc/notas/notes",
                                   "frase-integracion",
                                   {"text": "nota de integración"})
            assert status == 201, created
            status, listed = call(base, "GET", "/svc/notas/notes",
                                  "frase-integracion")
            assert status == 200 and listed["notes"], listed
            status, catalog = call(base, "GET", "/api/v1/services",
                                   "frase-integracion")
            ids = {s["id"]: s["status"] for s in catalog["services"]}
            assert ids["notas"] == "running", ids
            status, stopped = call(
                base, "POST", "/api/v1/services/notas/stop",
                "frase-integracion", {})
            assert status == 200 and stopped["status"] == "stopped"
            status, pairing = call(base, "GET", "/api/v1/pairing",
                                   "frase-integracion")
            assert status == 200 and not pairing["contains_secret"]
            print(json.dumps({
                "ok": True, "health": health["version"],
                "profile": platform["profile"]["name"],
                "services": ids, "proxy_created": created["note"]["id"],
                "unauthenticated": 401,
            }, ensure_ascii=False))
            return 0
        finally:
            if server.drive_app.runtime:
                server.drive_app.runtime.shutdown()
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    raise SystemExit(main())
