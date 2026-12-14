#!/usr/bin/env python3
"""Integración temporal de álbumes tematizados (servidor 1.13.0).

Servidor real sobre directorio temporal: crea un álbum Viaje con
descripción/acento, sube archivos sintéticos, elige portada, ordena
a mano, comprueba fallback al papelera, comparte el álbum (ZIP en
orden guardado), crea backup y restaura verificando el tema sin
enlaces. No toca datos reales ni token.txt.

Uso: python3 tools/album_themes_integration_test.py  (exit 0 si pasa)
"""
from __future__ import annotations

import hashlib
import io
import json
import sqlite3
import sys
import tempfile
import threading
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
sys.path.insert(0, str(Path(__file__).resolve().parent))

from redmi_drive.app import create_server  # noqa: E402
from redmi_drive.config import Config  # noqa: E402
from restore_backup import restore_packages  # noqa: E402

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

    def upload(self, name, content):
        sha = hashlib.sha256(content).hexdigest()
        status, init = self.json("POST", "/api/uploads", payload={
            "name": name, "folder": "Viaje", "mime": "text/plain",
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
    with tempfile.TemporaryDirectory(prefix="redmi-album-themes-it-") as tmp:
        root = Path(tmp)
        config = Config(root=root, data_dir=root / "data", host="127.0.0.1",
                        port=0, token=TOKEN, discovery_udp_port=0)
        server = create_server(config)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            client = Client(server.server_address[1])
            status, health = client.json("GET", "/health", auth=False)
            check("health 1.13.0",
                  status == 200 and health["version"] == "1.13.0")
            status, _ = client.json("GET", "/api/albums", auth=False)
            check("álbumes sin auth 401", status == 401)

            a = client.upload("a.txt", b"aaa")
            b = client.upload("b.txt", b"bbb!")
            c = client.upload("c.txt", b"cc")
            status, payload = client.json("POST", "/api/albums", payload={
                "name": "Ruta", "template": "viaje",
                "description": "Verano", "accent": "atardecer"})
            album = payload["album"]
            check("crear tematizado", status == 201
                  and album["template"] == "viaje"
                  and album["accent"] == "atardecer"
                  and album["sort_order"] == "chronological")
            status, err = client.json("POST", "/api/albums", payload={
                "name": "Malo", "accent": "#FF0000"})
            check("acento libre rechazado",
                  status == 400 and err["code"] == "invalid_album_accent")

            client.json("POST", f"/api/albums/{album['id']}/files",
                        payload={"file_ids": [b["id"], a["id"], c["id"]]})
            status, err = client.json(
                "PATCH", f"/api/albums/{album['id']}",
                payload={"chosen_cover_file_id": "no-existe"})
            check("portada inválida 400",
                  status == 400 and err["code"] == "invalid_cover")
            status, payload = client.json(
                "PATCH", f"/api/albums/{album['id']}", payload={
                    "chosen_cover_file_id": a["id"],
                    "manual_order": [c["id"], a["id"], b["id"]]})
            check("portada elegida + orden manual", status == 200
                  and payload["album"]["cover_file_id"] == a["id"]
                  and payload["album"]["sort_order"] == "manual")
            status, page = client.json(
                "GET", f"/api/albums/{album['id']}/files")
            check("listado en orden manual",
                  [f["name"] for f in page["files"]]
                  == ["c.txt", "a.txt", "b.txt"])

            client.json("DELETE", f"/api/files/{a['id']}")
            status, payload = client.json(
                "GET", f"/api/albums/{album['id']}")
            check("fallback de portada en papelera",
                  payload["album"]["cover_file_id"] != a["id"]
                  and payload["album"]["chosen_cover_file_id"] == a["id"])
            client.json("POST", f"/api/files/{a['id']}/restore", raw=b"")

            status, payload = client.json("POST", "/api/shares", payload={
                "target_type": "album", "target_id": album["id"],
                "expires_in_seconds": 3600})
            share = payload["share"]
            status, _h, body = client.request(
                "GET", share["download_path"], auth=False)
            with zipfile.ZipFile(io.BytesIO(body)) as archive:
                zip_names = archive.namelist()
            check("ZIP compartido en orden guardado",
                  status == 200 and zip_names == ["c.txt", "a.txt", "b.txt"],
                  str(zip_names))

            status, backup = client.json("POST", "/api/backups", raw=b"")
            check("backup creado", status == 201, str(backup)[:120])
            conn = sqlite3.connect(config.db_path)
            package_path = Path(conn.execute(
                "SELECT package_path FROM backups WHERE id=?",
                (backup["id"],)).fetchone()[0])
            conn.close()
            dest = root / "restored"
            report = restore_packages([package_path], dest)
            conn = sqlite3.connect(dest / "catalog.sqlite3")
            row = conn.execute(
                "SELECT template,accent,cover_mode,sort_order FROM albums"
            ).fetchone()
            tables = {r[0] for r in conn.execute(
                "SELECT name FROM sqlite_master WHERE type='table'")}
            conn.close()
            check("restore conserva tema sin enlaces",
                  report["ok"] and row == ("viaje", "atardecer",
                                           "chosen", "manual")
                  and "shares" not in tables and "devices" not in tables)
            print("Integración álbumes tematizados: OK")
            return 0
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    raise SystemExit(main())
