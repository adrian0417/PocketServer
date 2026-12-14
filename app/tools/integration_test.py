#!/usr/bin/env python3
"""Prueba de integración del protocolo que usa la app Android.

Levanta una instancia temporal del server.py v4 con token y datos temporales
y verifica: /health, init, PATCH parcial, 409 con offset real, GET para
reanudar, complete idempotente, deduplicación por SHA-256 y /api/stats.

Uso: python3 tools/integration_test.py [ruta/al/server.py]
"""
import hashlib
import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.error
import socket
import urllib.request
from pathlib import Path

TOKEN = "token-temporal-de-prueba"
PORT = 18099
BASE = f"http://127.0.0.1:{PORT}"


def request(method, path, body=None, headers=None, auth=True):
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
            return resp.status, json.loads(resp.read().decode() or "{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode() or "{}")


def main() -> int:
    server_py = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(
        "~/workspace/proactivity/redmi-drive-v5-discovery/"
        "redmi-drive-prototype/server.py"
    ).expanduser()
    assert server_py.exists(), f"No existe {server_py}"

    payload = (b"foto-de-prueba-" * 100_000)[: 1_500_000]  # ~1,5 MB
    sha = hashlib.sha256(payload).hexdigest()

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
            [sys.executable, str(server_py)],
            env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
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
            assert body.get("service") == "redmi-drive", body
            assert body.get("server_id"), body
            assert body.get("version") == "1.1.0", body
            print("OK /health sin autenticación con identidad", body["server_id"])

            # Fallback broadcast/unicast UDP: identidad sin enviar la frase.
            try:
                with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
                    sock.settimeout(3)
                    sock.sendto(json.dumps(
                        {"service": "redmi-drive", "nonce": "test-nonce"}
                    ).encode(), ("127.0.0.1", 45847))
                    data, _ = sock.recvfrom(2048)
                discovery = json.loads(data.decode())
                assert discovery["server_id"] == body["server_id"], discovery
                assert discovery["port"] == PORT and discovery["nonce"] == "test-nonce"
                print("OK descubrimiento UDP con la misma identidad")
            except PermissionError:
                print("OMITIDO UDP en esta VM (sin permiso); payload verificado en discovery_test.py")

            status, _ = request("GET", "/api/stats", auth=False)
            assert status == 401, status
            print("OK /api/stats exige autenticación (401)")

            status, init = request("POST", "/api/uploads", {
                "name": "prueba.jpg", "folder": "DCIM/Camera",
                "mime": "image/jpeg", "size": len(payload), "sha256": sha,
            })
            assert status == 201 and not init["deduplicated"], (status, init)
            upload_id = init["upload_id"]
            assert init["offset"] == 0
            print("OK init de subida")

            # PATCH parcial (primeros 600 KB) y corte simulado.
            status, part = request(
                "PATCH", f"/api/uploads/{upload_id}", payload[:600_000],
                {"Upload-Offset": "0", "Content-Type": "application/octet-stream"},
            )
            assert status == 200 and part["offset"] == 600_000, (status, part)
            print("OK PATCH parcial")

            # Offset incorrecto -> 409 con el offset real.
            status, conflict = request(
                "PATCH", f"/api/uploads/{upload_id}", payload[:10],
                {"Upload-Offset": "0", "Content-Type": "application/octet-stream"},
            )
            assert status == 409 and conflict["offset"] == 600_000, (status, conflict)
            print("OK 409 con offset real")

            # GET para recuperar el offset y reanudar.
            status, state = request("GET", f"/api/uploads/{upload_id}")
            assert status == 200 and state["offset"] == 600_000, (status, state)
            print("OK GET offset para reanudar")

            status, part = request(
                "PATCH", f"/api/uploads/{upload_id}", payload[600_000:],
                {"Upload-Offset": "600000",
                 "Content-Type": "application/octet-stream"},
            )
            assert status == 200 and part["offset"] == len(payload), (status, part)
            print("OK PATCH de reanudación")

            status, done = request("POST", f"/api/uploads/{upload_id}/complete", b"")
            assert status == 201 and done["file"]["sha256"] == sha, (status, done)
            print("OK complete")

            status, again = request("POST", f"/api/uploads/{upload_id}/complete", b"")
            assert status == 200 and again.get("already_complete"), (status, again)
            print("OK complete idempotente")

            # Mismo contenido otra vez: deduplicado sin transferir bytes.
            status, dedup = request("POST", "/api/uploads", {
                "name": "prueba-copia.jpg", "folder": "DCIM/Camera",
                "mime": "image/jpeg", "size": len(payload), "sha256": sha,
            })
            assert status == 201 and dedup["deduplicated"], (status, dedup)
            print("OK deduplicación por SHA-256")

            status, stats = request("GET", "/api/stats")
            assert status == 200, (status, stats)
            assert stats["files"] >= 1 and stats["physical_bytes"] == len(payload), stats
            assert stats["backup_recommended"] is True, stats
            print("OK /api/stats con aviso de backup")

            print("\nTodas las pruebas de integración han pasado.")
            return 0
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()


if __name__ == "__main__":
    raise SystemExit(main())
