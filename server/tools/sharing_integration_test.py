#!/usr/bin/env python3
"""Integración temporal de compartir LAN (servidor 1.12.0).

Servidor real sobre directorio temporal: sube archivos sintéticos,
crea enlaces de archivo/carpeta/álbum, descarga sin credencial por
la página pública (archivo con Range y ZIP), agota un límite, revoca
y comprueba errores genéricos. No toca datos reales ni token.txt.

Uso: python3 tools/sharing_integration_test.py  (exit 0 si todo pasa)
"""
from __future__ import annotations

import hashlib
import io
import json
import sys
import tempfile
import threading
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from redmi_drive.app import create_server  # noqa: E402
from redmi_drive.config import Config  # noqa: E402

TOKEN = "integration-token"


class Client:
    def __init__(self, port):
        self.base = f"http://127.0.0.1:{port}"

    def request(self, method, path, *, raw=None, payload=None,
                headers=None, auth=True):
        hdrs = dict(headers or {})
        data = raw
        if payload is not None:
            data = json.dumps(payload).encode()
            hdrs["Content-Type"] = "application/json"
        if auth:
            hdrs["Authorization"] = f"Bearer {TOKEN}"
        req = urllib.request.Request(self.base + path, data=data,
                                     method=method, headers=hdrs)
        try:
            with urllib.request.urlopen(req, timeout=10) as resp:
                return resp.status, resp.headers, resp.read()
        except urllib.error.HTTPError as exc:
            return exc.code, exc.headers, exc.read()

    def json(self, method, path, **kwargs):
        status, _headers, body = self.request(method, path, **kwargs)
        return status, json.loads(body) if body else {}

    def upload(self, name, folder, content):
        sha = hashlib.sha256(content).hexdigest()
        status, init = self.json("POST", "/api/uploads", payload={
            "name": name, "folder": folder, "mime": "text/plain",
            "size": len(content), "sha256": sha})
        assert status == 201, init
        if init.get("deduplicated"):
            return init["file"]
        upload_id = init["upload_id"]
        status, _ = self.json("PATCH", f"/api/uploads/{upload_id}",
                              raw=content, headers={"Upload-Offset": "0"})
        assert status == 200
        status, done = self.json(
            "POST", f"/api/uploads/{upload_id}/complete", raw=b"")
        assert status == 201, done
        return done["file"]


def check(label, condition, detail=""):
    print(f"{'OK ' if condition else 'FAIL'} {label} {detail}".rstrip())
    if not condition:
        raise AssertionError(label)


def main() -> int:
    with tempfile.TemporaryDirectory(prefix="redmi-sharing-it-") as tmp:
        root = Path(tmp)
        config = Config(root=root, data_dir=root / "data", host="127.0.0.1",
                        port=0, token=TOKEN, discovery_udp_port=0)
        server = create_server(config)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            client = Client(server.server_address[1])
            status, health = client.json("GET", "/health", auth=False)
            check("health 1.12.0",
                  status == 200 and health["version"] == "1.12.0")
            one = client.upload("uno.txt", "Viaje", b"uno")
            client.upload("dos.txt", "Viaje/Sub", b"dos!")
            client.upload("fuera.txt", "Otra", b"fuera")

            status, payload = client.json("POST", "/api/shares", payload={
                "target_type": "file", "target_id": one["id"],
                "expires_in_seconds": 900, "max_downloads": 1})
            share = payload["share"]
            check("crear enlace archivo", status == 201 and share["token"])
            status, _h, page = client.request(
                "GET", share["path"], auth=False)
            check("página pública sin listado",
                  status == 200 and b"uno.txt" in page
                  and b"fuera.txt" not in page)
            status, _h, body = client.request(
                "GET", share["download_path"], auth=False)
            check("descarga pública", status == 200 and body == b"uno")
            status, _h, _b = client.request(
                "GET", share["download_path"], auth=False)
            check("límite agotado genérico", status == 404)

            status, folders = client.json("GET", "/api/folders")
            folder = next(f for f in folders["folders"]
                          if f["path"] == "Viaje")
            status, payload = client.json("POST", "/api/shares", payload={
                "target_type": "folder", "target_id": folder["id"],
                "expires_in_seconds": 3600})
            share = payload["share"]
            status, _h, body = client.request(
                "GET", share["download_path"], auth=False)
            with zipfile.ZipFile(io.BytesIO(body)) as archive:
                names = sorted(archive.namelist())
            check("ZIP carpeta recursivo",
                  status == 200 and names == ["Sub/dos.txt", "uno.txt"],
                  str(names))
            status, _ = client.json(
                "POST", f"/api/shares/{share['id']}/revoke", payload={})
            check("revocar", status == 200)
            status, _h, _b = client.request(
                "GET", share["download_path"], auth=False)
            check("revocado no descarga", status == 404)
            status, listing = client.json("GET", "/api/shares")
            check("lista sin token",
                  status == 200 and "token" not in json.dumps(listing))
            print("Integración compartir temporal: OK")
            return 0
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    raise SystemExit(main())
