#!/usr/bin/env python3
import hashlib
import io
import json
import os
import socket
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
TOKEN = "test-token"


def free_port() -> int:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def request(base, path, method="GET", body=None, headers=None, raw=False):
    data = body
    final_headers = {"Authorization": f"Bearer {TOKEN}", **(headers or {})}
    if isinstance(body, dict):
        data = json.dumps(body).encode()
        final_headers["Content-Type"] = "application/json"
    req = urllib.request.Request(base + path, data=data, headers=final_headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=10) as response:
            payload = response.read()
            return response.status, payload if raw else json.loads(payload or b"{}")
    except urllib.error.HTTPError as exc:
        payload = exc.read()
        return exc.code, payload if raw else json.loads(payload or b"{}")


def main() -> int:
    port = free_port()
    base = f"http://127.0.0.1:{port}"
    with tempfile.TemporaryDirectory() as tmp:
        env = {
            **os.environ,
            "DRIVE_DATA_DIR": tmp,
            "DRIVE_HOST": "127.0.0.1",
            "DRIVE_PORT": str(port),
            "DRIVE_TOKEN": TOKEN,
            "DRIVE_QUOTA_BYTES": str(10 * 1024 * 1024),
            "DRIVE_BACKUP_THRESHOLD_BYTES": "1",
        }
        proc = subprocess.Popen(
            [sys.executable, str(ROOT / "server.py")],
            env=env,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
        )
        try:
            for _ in range(50):
                try:
                    status, payload = request(base, "/health")
                    if status == 200 and payload["ok"]:
                        break
                except Exception:
                    time.sleep(0.1)
            else:
                raise AssertionError("El servidor no arrancó")

            # HEAD debe ser un health-check válido (200 sin cuerpo),
            # no el 501 que confundía el diagnóstico de arranque.
            for head_path in ("/", "/health"):
                status, payload = request(base, head_path, method="HEAD", raw=True)
                assert status == 200 and payload == b"", (head_path, status, payload)

            image = Image.new("RGB", (1200, 800), (30, 100, 180))
            buffer = io.BytesIO()
            image.save(buffer, "JPEG", quality=92)
            content = buffer.getvalue()
            digest = hashlib.sha256(content).hexdigest()

            status, init = request(
                base,
                "/api/uploads",
                "POST",
                {"name": "foto.jpg", "folder": "Pruebas", "mime": "image/jpeg", "size": len(content), "sha256": digest},
            )
            assert status == 201, init
            upload_id = init["upload_id"]
            split = len(content) // 2

            status, payload = request(
                base,
                f"/api/uploads/{upload_id}",
                "PATCH",
                content[:split],
                {"Upload-Offset": "0", "Content-Type": "application/octet-stream"},
            )
            assert status == 200 and payload["offset"] == split, payload

            status, payload = request(
                base,
                f"/api/uploads/{upload_id}",
                "PATCH",
                content[split:],
                {"Upload-Offset": "0", "Content-Type": "application/octet-stream"},
            )
            assert status == 409 and payload["offset"] == split, payload

            status, payload = request(base, f"/api/uploads/{upload_id}")
            assert status == 200 and payload["offset"] == split, payload

            status, payload = request(
                base,
                f"/api/uploads/{upload_id}",
                "PATCH",
                content[split:],
                {"Upload-Offset": str(split), "Content-Type": "application/octet-stream"},
            )
            assert status == 200 and payload["offset"] == len(content), payload

            status, completed = request(base, f"/api/uploads/{upload_id}/complete", "POST", b"")
            assert status == 201, completed
            file_id = completed["file"]["id"]

            status, duplicate = request(
                base,
                "/api/uploads",
                "POST",
                {"name": "copia.jpg", "folder": "Pruebas", "mime": "image/jpeg", "size": len(content), "sha256": digest},
            )
            assert status == 201 and duplicate["deduplicated"] is True, duplicate

            deadline = time.time() + 10
            while time.time() < deadline:
                status, listing = request(base, "/api/files")
                assert status == 200
                original = next(item for item in listing["files"] if item["id"] == file_id)
                if original["has_thumbnail"] and original["has_preview"]:
                    break
                time.sleep(0.1)
            else:
                raise AssertionError("No se generaron derivados")

            status, downloaded = request(base, f"/api/files/{file_id}/download", raw=True)
            assert status == 200 and hashlib.sha256(downloaded).hexdigest() == digest

            status, stats = request(base, "/api/stats")
            assert status == 200, stats
            assert stats["files"] == 2
            assert stats["physical_bytes"] == len(content)
            assert stats["unbacked_bytes"] == len(content)
            assert stats["backup_recommended"] is True

            status, backup = request(base, "/api/backups", "POST", b"")
            assert status == 201, backup
            assert backup["file_count"] == 2
            status, package = request(base, f"/api/backups/{backup['id']}/download", raw=True)
            assert status == 200
            assert hashlib.sha256(package).hexdigest() == backup["sha256"]
            with tarfile.open(fileobj=io.BytesIO(package), mode="r:gz") as tar:
                names = set(tar.getnames())
                assert "manifest.json" in names
                assert "catalog.sqlite3" in names
                manifest = json.loads(tar.extractfile("manifest.json").read())
                assert len(manifest["files"]) == 2
                assert {item["sha256"] for item in manifest["files"]} == {digest}

            status, confirmed = request(base, f"/api/backups/{backup['id']}/confirm", "POST", {"evidence": {"type": "verified_download", "sha256": backup["sha256"], "size": backup["size"], "external_copy_ack": True}})
            assert status == 200 and confirmed["confirmed"] is True
            status, stats = request(base, "/api/stats")
            assert stats["unbacked_bytes"] == 0

            print("OK: subida reanudable, deduplicación, derivados, estadísticas y backup verificados")
            return 0
        finally:
            proc.terminate()
            try:
                output, _ = proc.communicate(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                output, _ = proc.communicate(timeout=5)
            if proc.returncode not in (0, -15):
                print(output)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
