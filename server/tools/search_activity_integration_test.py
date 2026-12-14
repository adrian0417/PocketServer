#!/usr/bin/env python3
"""Integración temporal 1.14.0: búsqueda/actividad/home/detalles.

Levanta un servidor en un directorio temporal con datos propios,
ejercita los endpoints nuevos y verifica que el backup no lleva
actividad. No toca ningún Drive real.
"""
from __future__ import annotations

import hashlib
import json
import sys
import tarfile
import tempfile
import threading
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from redmi_drive.app import create_server  # noqa: E402
from redmi_drive.config import Config  # noqa: E402

TOKEN = "integration-token"


def main() -> int:
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        config = Config(root=root, data_dir=root / "data",
                        host="127.0.0.1", port=0, token=TOKEN,
                        backup_threshold_bytes=10**9,
                        discovery_udp_port=0)
        server = create_server(config)
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever,
                                  daemon=True)
        thread.start()

        def req(method, path, payload=None, raw=None, headers=None,
                auth=True):
            data = raw
            hdrs = dict(headers or {})
            if payload is not None:
                data = json.dumps(payload).encode()
                hdrs["Content-Type"] = "application/json"
            if auth:
                hdrs["Authorization"] = f"Bearer {TOKEN}"
            request = urllib.request.Request(
                f"http://127.0.0.1:{port}{path}", data=data,
                method=method, headers=hdrs)
            try:
                with urllib.request.urlopen(request, timeout=5) as resp:
                    body = resp.read()
                    return resp.status, json.loads(body) if body else {}
            except urllib.error.HTTPError as exc:
                body = exc.read()
                return exc.code, json.loads(body) if body else {}

        def upload(name, folder, content, mime):
            sha = hashlib.sha256(content).hexdigest()
            status, init = req("POST", "/api/uploads", {
                "name": name, "folder": folder, "mime": mime,
                "size": len(content), "sha256": sha})
            assert status == 201, init
            if init.get("deduplicated"):
                return init["file"]
            uid = init["upload_id"]
            assert req("PATCH", f"/api/uploads/{uid}", raw=content,
                       headers={"Upload-Offset": "0"})[0] == 200
            status, done = req(
                "POST", f"/api/uploads/{uid}/complete", raw=b"")
            assert status == 201, done
            return done["file"]

        try:
            health = req("GET", "/health", auth=False)[1]
            assert health["version"] == "1.14.0", health
            for path in ("/api/home", "/api/search", "/api/activity"):
                assert req("GET", path, auth=False)[0] == 401, path
            a = upload("uno.txt", "Docs", b"1" * 10, "text/plain")
            upload("dos.txt", "Docs", b"2" * 20, "text/plain")
            upload("tres.jpg", "Pictures", b"3" * 30, "image/jpeg")
            req("PATCH", f"/api/files/{a['id']}", {"favorite": True})

            page = req("GET", "/api/search?sort=size&direction=asc"
                               "&limit=2")[1]
            assert [f["name"] for f in page["files"]] == [
                "uno.txt", "dos.txt"], page
            assert page["total"] == 3
            page2 = req("GET", "/api/search?sort=size&direction=asc"
                                "&limit=2&cursor="
                        + page["next_cursor"])[1]
            assert [f["name"] for f in page2["files"]] == ["tres.jpg"]
            assert req("GET", "/api/search?type=document")[1][
                "total"] == 2

            home = req("GET", "/api/home")[1]
            assert home["counts"]["live_files"] == 3, home
            assert len(home["starred_files"]) == 1
            assert home["recent_folders"], home

            activity = req("GET", "/api/activity?limit=2")[1]
            assert activity["activity"][0]["event"] == "favorite"
            assert activity["next_cursor"]
            uploads = req(
                "GET", "/api/activity?category=uploads")[1]
            assert len(uploads["activity"]) == 3, uploads

            detail = req("GET", f"/api/files/{a['id']}")[1]["file"]
            assert detail["sha256"] and "location" not in detail

            status, backup = req("POST", "/api/backups", {})
            assert status == 201, backup
            package = Path(config.backups_dir) / backup["filename"]
            with tarfile.open(package) as tar:
                catalog = tar.extractfile("catalog.sqlite3").read()
            assert b"activity_log" not in catalog
            print("search/activity integration OK")
            return 0
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    raise SystemExit(main())
