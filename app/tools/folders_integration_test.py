#!/usr/bin/env python3
"""Integración Carpetas visuales v1.12.0 / servidor 1.9.0 temporal.

Padre sin directos con hijo con foto (portada), vacía y solo papelera:
agregados recursivos, cover_file_id con thumbnail autenticado y 401.
Uso: python3 tools/folders_integration_test.py [ruta/al/server.py]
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
import urllib.request
import zlib
from pathlib import Path

TOKEN = "test-token-folders"
PORT = 18112
BASE = f"http://127.0.0.1:{PORT}"


def png_bytes(size=64):
    def chunk(kind, data):
        body = kind + data
        return struct.pack(">I", len(data)) + body + struct.pack(
            ">I", zlib.crc32(body))

    raw = b"".join(b"\x00" + bytes([200, 40, 40]) * size
                   for _ in range(size))
    return (b"\x89PNG\r\n\x1a\n"
            + chunk(b"IHDR", struct.pack(">IIBBBBB", size, size, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b""))


def request(method, path, body=None, headers=None, auth=True, raw=False):
    data = body
    hdrs = dict(headers or {})
    if auth:
        hdrs["Authorization"] = f"Bearer {TOKEN}"
    if isinstance(body, dict):
        data = json.dumps(body).encode()
        hdrs["Content-Type"] = "application/json"
    req = urllib.request.Request(BASE + path, data=data, headers=hdrs,
                                 method=method)
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            payload = resp.read()
            return resp.status, payload if raw else json.loads(
                payload.decode() or "{}")
    except urllib.error.HTTPError as e:
        payload = e.read()
        return e.code, payload if raw else json.loads(payload.decode() or "{}")


def upload(name, payload, folder, mime):
    sha = hashlib.sha256(payload).hexdigest()
    status, init = request("POST", "/api/uploads", {
        "name": name, "folder": folder, "mime": mime,
        "size": len(payload), "sha256": sha})
    assert status == 201, init
    if init.get("deduplicated"):
        return init["file"]
    uid = init["upload_id"]
    status, _ = request("PATCH", f"/api/uploads/{uid}", payload,
                        {"Upload-Offset": "0"})
    assert status == 200
    status, done = request("POST", f"/api/uploads/{uid}/complete", b"")
    assert status == 201, done
    return done["file"]


def main():
    server_py = Path(sys.argv[1]) if len(sys.argv) > 1 else (
        Path.home() / "workspace/projects/redmi-drive-server/server.py")
    with tempfile.TemporaryDirectory() as tmp:
        env = dict(os.environ, DRIVE_TOKEN=TOKEN,
                   DRIVE_PORT=str(PORT), DRIVE_HOST="127.0.0.1",
                   DRIVE_DATA_DIR=str(Path(tmp) / "data"),
                   DRIVE_DISCOVERY_UDP_PORT="0")
        proc = subprocess.Popen(
            [sys.executable, str(server_py)], env=env,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        try:
            for _ in range(50):
                try:
                    status, health = request("GET", "/health", auth=False)
                    if status == 200:
                        break
                except Exception:
                    time.sleep(0.2)
            assert health["version"] == "1.9.0", health
            photo = upload("foto.png", png_bytes(), "Pictures/Camera",
                           "image/png")
            gone = upload("gone.txt", b"xyz", "SoloPapelera", "text/plain")
            request("POST", "/api/folders", {"path": "Vacia/Sub"})
            status, _ = request("DELETE", f"/api/files/{gone['id']}")
            assert status == 200
            status, listed = request("GET", "/api/folders")
            assert status == 200, listed
            by_path = {f["path"]: f for f in listed["folders"]}
            pictures = by_path["Pictures"]
            assert pictures["file_count"] == 0
            assert pictures["recursive_file_count"] == 1, pictures
            assert pictures["nonempty_child_folder_count"] == 1
            assert pictures["cover_file_id"] == photo["id"], pictures
            assert by_path["Vacia"]["recursive_file_count"] == 0
            assert by_path["SoloPapelera"]["recursive_file_count"] == 0
            assert by_path["SoloPapelera"]["recursive_trashed_count"] == 1
            # Portada: thumbnail autenticado del cover_file_id.
            status, thumb = request(
                "GET", f"/api/files/{pictures['cover_file_id']}/thumbnail",
                raw=True)
            assert status == 200 and len(thumb) > 0
            status, _ = request("GET", "/api/folders", auth=False)
            assert status == 401
            print("folders integration OK: recursivos, portada, "
                  "vacía/solo-papelera, 401")
        finally:
            proc.terminate()
            proc.wait(timeout=10)


if __name__ == "__main__":
    main()
