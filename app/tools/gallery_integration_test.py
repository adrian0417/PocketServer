#!/usr/bin/env python3
"""Integración galería APK v1.2.0 contra servidor temporal 1.2.0.

Verifica el contrato CRUD que consume la galería: listar/paginar por cursor,
buscar, favorito, renombrar, carpetas (crear/renombrar/mover/borrar vacía),
papelera/restaurar/purga y thumbnail/preview/download autenticados.
Uso: python3 tools/gallery_integration_test.py [ruta/al/server.py]
"""
import hashlib
import json
import os
import struct
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import zlib
from pathlib import Path

TOKEN = "frase-temporal-galeria"
PORT = 18101
BASE = f"http://127.0.0.1:{PORT}"


def png_bytes(red, green, blue, size=64):
    def chunk(kind, data):
        body = kind + data
        return struct.pack(">I", len(data)) + body + struct.pack(">I", zlib.crc32(body))

    raw = b"".join(b"\x00" + bytes([red, green, blue]) * size for _ in range(size))
    return (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", struct.pack(">IIBBBBB", size, size, 8, 2, 0, 0, 0))
        + chunk(b"IDAT", zlib.compress(raw))
        + chunk(b"IEND", b"")
    )


def request(method, path, body=None, headers=None, auth=True, raw=False):
    data = body
    hdrs = dict(headers or {})
    if auth:
        hdrs["Authorization"] = f"Bearer {TOKEN}"
    if isinstance(body, dict):
        data = json.dumps(body).encode()
        hdrs["Content-Type"] = "application/json"
    req = urllib.request.Request(BASE + path, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            payload = resp.read()
            return resp.status, payload if raw else json.loads(payload.decode() or "{}")
    except urllib.error.HTTPError as e:
        payload = e.read()
        return e.code, payload if raw else json.loads(payload.decode() or "{}")


def upload(name, payload, folder=""):
    sha = hashlib.sha256(payload).hexdigest()
    status, init = request("POST", "/api/uploads", {
        "name": name, "folder": folder, "mime": "image/png",
        "size": len(payload), "sha256": sha,
    })
    assert status == 201 and not init["deduplicated"], (status, init)
    upload_id = init["upload_id"]
    status, part = request(
        "PATCH", f"/api/uploads/{upload_id}", payload,
        {"Upload-Offset": "0", "Content-Type": "application/octet-stream"},
    )
    assert status == 200 and part["offset"] == len(payload), (status, part)
    status, done = request("POST", f"/api/uploads/{upload_id}/complete", b"")
    assert status == 201, (status, done)
    return done["file"]


def main() -> int:
    server_py = Path(sys.argv[1] if len(sys.argv) > 1 else
                     "~/workspace/projects/redmi-drive-server/server.py").expanduser()
    assert server_py.exists(), f"No existe {server_py}"

    with tempfile.TemporaryDirectory() as tmp:
        env = dict(
            os.environ,
            DRIVE_DATA_DIR=str(Path(tmp) / "data"),
            DRIVE_HOST="127.0.0.1",
            DRIVE_PORT=str(PORT),
            DRIVE_TOKEN=TOKEN,
            DRIVE_QUOTA_BYTES=str(100 * 1024**2),
            DRIVE_BACKUP_THRESHOLD_BYTES=str(1024),
        )
        proc = subprocess.Popen(
            [sys.executable, str(server_py)], env=env,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        )
        try:
            for _ in range(50):
                try:
                    status, body = request("GET", "/health", auth=False)
                    if status == 200 and body.get("ok"):
                        break
                except Exception:
                    time.sleep(0.2)
            else:
                raise AssertionError("El servidor temporal no arrancó")
            assert body["version"] >= "1.2.0", body
            print("OK servidor temporal")

            files = [
                upload("playa.png", png_bytes(255, 0, 0)),
                upload("montana.png", png_bytes(0, 255, 0)),
                upload("ciudad.png", png_bytes(0, 0, 255)),
            ]

            # Paginación por cursor (limit=2 -> 2 + 1, sin solapes).
            status, page1 = request("GET", "/api/files?limit=2&trashed=false")
            assert status == 200 and len(page1["files"]) == 2, (status, page1)
            assert page1["next_cursor"], page1
            cursor = urllib.parse.quote(page1["next_cursor"])
            status, page2 = request("GET", f"/api/files?limit=2&cursor={cursor}")
            assert status == 200 and len(page2["files"]) == 1, (status, page2)
            ids = [f["id"] for f in page1["files"] + page2["files"]]
            assert len(set(ids)) == 3, ids
            print("OK paginación por cursor")

            # Búsqueda + favorito + renombrar.
            target = files[0]
            status, found = request("GET", "/api/files?q=playa")
            assert [f["id"] for f in found["files"]] == [target["id"]], found
            status, patched = request("PATCH", f"/api/files/{target['id']}",
                                      {"favorite": True, "name": "playa-favorita.png"})
            assert status == 200 and patched["file"]["favorite"], (status, patched)
            assert patched["file"]["name"] == "playa-favorita.png"
            status, favorites = request("GET", "/api/files?favorite=true")
            assert [f["id"] for f in favorites["files"]] == [target["id"]], favorites
            print("OK búsqueda, favorito y renombrar")

            # Carpetas: crear, mover, filtrar, renombrar, borrar vacía.
            status, created = request("POST", "/api/folders", {"name": "Viajes"})
            assert status == 201, (status, created)
            folder = created["folder"]
            status, moved = request("PATCH", f"/api/files/{target['id']}",
                                    {"folder_id": folder["id"]})
            assert moved["file"]["folder_id"] == folder["id"], moved
            status, in_folder = request(
                "GET", f"/api/files?folder_id={folder['id']}")
            assert [f["id"] for f in in_folder["files"]] == [target["id"]], in_folder
            status, renamed = request("PATCH", f"/api/folders/{folder['id']}",
                                      {"name": "Viajes 2026"})
            assert renamed["folder"]["path"] == "Viajes 2026", renamed
            status, empty = request("POST", "/api/folders", {"name": "Vacia"})
            status, _ = request("DELETE", f"/api/folders/{empty['folder']['id']}")
            assert status == 200, status
            status, folders = request("GET", "/api/folders")
            assert any(f["path"] == "Viajes 2026" for f in folders["folders"]), folders
            print("OK carpetas crear/mover/filtrar/renombrar/borrar vacía")

            # Binarios autenticados: sin frase 401, con frase 200.
            for action in ("thumbnail", "preview", "download"):
                status, _ = request(
                    "GET", f"/api/files/{target['id']}/{action}", auth=False, raw=True)
                assert status == 401, (action, status)
                status, payload = request(
                    "GET", f"/api/files/{target['id']}/{action}", raw=True)
                assert status == 200 and len(payload) > 0, (action, status)
            print("OK thumbnail/preview/download autenticados (401 sin frase)")

            # Papelera -> restaurar -> papelera -> purga.
            status, _ = request("DELETE", f"/api/files/{target['id']}")
            assert status == 200, status
            status, trash = request("GET", "/api/files?trashed=true")
            assert [f["id"] for f in trash["files"]] == [target["id"]], trash
            status, restored = request(
                "POST", f"/api/files/{target['id']}/restore", b"")
            assert status == 200 and not restored["file"]["trashed"], restored
            request("DELETE", f"/api/files/{target['id']}")
            status, purged = request("DELETE", f"/api/files/{target['id']}/purge")
            assert status == 200 and purged["purged"], (status, purged)
            status, _ = request("GET", f"/api/files/{target['id']}")
            assert status == 404, status
            print("OK papelera, restaurar y purga")

            print("\nTodas las pruebas de galería han pasado.")
            return 0
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()


if __name__ == "__main__":
    raise SystemExit(main())
