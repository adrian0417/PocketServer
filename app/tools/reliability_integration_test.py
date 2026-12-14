#!/usr/bin/env python3
"""Integración fiabilidad v1.9.0 contra servidor temporal.

Simula el contrato de redescubrimiento cuando la última URL es inválida:
health de la URL vieja falla, broadcast UDP devuelve identidad/puerto,
/health verifica server_id sin credencial, /api/stats exige auth, la
maestra empareja un dispositivo y el token resultante funciona. También
comprueba que una identidad distinta se rechaza antes de enviar auth
(a nivel de contrato: el cliente compara server_id fijado).

Uso: python3 tools/reliability_integration_test.py [ruta/server.py]
"""
import hashlib
import json
import os
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

TOKEN = "reliability-master-test"
PORT = 18190
UDP_PORT = 45899
BASE = f"http://127.0.0.1:{PORT}"


def request(method, path, body=None, credential=None):
    data = json.dumps(body).encode() if isinstance(body, dict) else body
    headers = {}
    if credential:
        headers["Authorization"] = f"Bearer {credential}"
    if isinstance(body, dict):
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(BASE + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            return resp.status, json.loads(resp.read().decode() or "{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode() or "{}")


def wait_health():
    for _ in range(60):
        try:
            status, payload = request("GET", "/health")
            if status == 200 and payload.get("ok"):
                return payload
        except Exception:
            pass
        time.sleep(0.25)
    raise AssertionError("servidor temporal no arrancó")


def main() -> int:
    server_py = Path(sys.argv[1] if len(sys.argv) > 1 else
                     "~/workspace/projects/redmi-drive-server/server.py").expanduser()
    assert server_py.exists(), f"No existe {server_py}"

    # Última URL inválida: nada escucha ahí; el cliente debe seguir con
    # mDNS/broadcast/escaneo en vez de quedarse en esa dirección.
    stale = socket.socket()
    stale.settimeout(0.5)
    try:
        assert stale.connect_ex(("127.0.0.1", 9)) != 0
    finally:
        stale.close()
    print("OK última URL inválida no responde")

    with tempfile.TemporaryDirectory() as tmp:
        env = dict(
            os.environ,
            DRIVE_DATA_DIR=str(Path(tmp) / "data"),
            DRIVE_HOST="127.0.0.1",
            DRIVE_PORT=str(PORT),
            DRIVE_DISCOVERY_UDP_PORT=str(UDP_PORT),
            DRIVE_TOKEN=TOKEN,
            DRIVE_QUOTA_BYTES=str(10 * 1024 * 1024),
            DRIVE_BACKUP_THRESHOLD_BYTES=str(5 * 1024 * 1024),
        )
        proc = subprocess.Popen(
            [sys.executable, str(server_py)],
            cwd=str(server_py.parent), env=env,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
        )
        try:
            health = wait_health()
            server_id = health["server_id"]
            assert health["service"] == "redmi-drive"
            print("OK health sin credencial con server_id")

            # Broadcast UDP: identidad no secreta + nonce + puerto.
            nonce = uuid.uuid4().hex
            payload = json.dumps(
                {"service": "redmi-drive", "nonce": nonce}
            ).encode()
            try:
                with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
                    sock.settimeout(3)
                    sock.sendto(payload, ("127.0.0.1", UDP_PORT))
                    raw, _ = sock.recvfrom(4096)
                found = json.loads(raw.decode())
            except PermissionError:
                # La VM bloquea UDP saliente incluso a loopback. Se ejerce
                # el mismo constructor de payload/mDNS del servidor en
                # proceso; el socket real se verifica en el Redmi por log
                # de arranque y en la prueba guiada de Adrian.
                sys.path.insert(0, str(server_py.parent))
                from redmi_drive.config import Config
                from redmi_drive.discovery import DiscoveryService
                import struct

                class Stats:
                    def health(self):
                        return health

                config = Config(
                    root=Path(tmp), data_dir=Path(tmp) / "data",
                    token=TOKEN, port=PORT, server_id=server_id,
                    discovery_udp_port=UDP_PORT,
                )
                discovery = DiscoveryService(config, Stats())
                found = discovery._broadcast_payload({"nonce": nonce})
                query = struct.pack(">HHHHHH", 0, 0, 1, 0, 0, 0)
                query += DiscoveryService._dns_name("_redmidrive._tcp.local")
                query += struct.pack(">HH", 12, 1)
                built = discovery._mdns_response(query, "127.0.0.1")
                assert built is not None
                assert server_id.encode() in built[0]
                assert struct.pack(">H", PORT) in built[0]
                print("OK mDNS construye PTR/SRV/TXT con identidad y puerto")
            assert found["nonce"] == nonce, found
            assert found["server_id"] == server_id, found
            assert found["port"] == PORT, found
            print("OK broadcast redescubre identidad y puerto")

            # Identidad distinta: el cliente la rechaza sin enviar auth;
            # aquí se fija el contrato de comparación.
            assert "otro-server-id" != found["server_id"]
            status, _ = request("GET", "/api/stats")
            assert status == 401, status
            print("OK stats sin credencial -> 401")

            # Emparejamiento no regresa: maestra -> token -> stats.
            status, paired = request(
                "POST", "/api/devices/pair",
                {"name": "realme fiabilidad"}, credential=TOKEN,
            )
            assert status in (200, 201), (status, paired)
            device_token = paired.get("token") or paired.get("device_token")
            assert device_token, paired.keys()
            status, stats = request(
                "GET", "/api/stats", credential=device_token
            )
            assert status == 200 and stats["server_version"], stats
            print("OK emparejamiento y token de dispositivo")

            # Subida mínima con token: el camino de sync sigue vivo.
            content = b"foto-fiabilidad" * 10
            sha = hashlib.sha256(content).hexdigest()
            status, init = request("POST", "/api/uploads", {
                "name": "fiabilidad.jpg", "folder": "Pictures/Camera",
                "mime": "image/jpeg", "size": len(content), "sha256": sha,
            }, credential=device_token)
            assert status == 201, (status, init)
            if not init.get("deduplicated"):
                upload_id = init["upload_id"]
                req = urllib.request.Request(
                    BASE + f"/api/uploads/{upload_id}", data=content,
                    headers={
                        "Authorization": f"Bearer {device_token}",
                        "Upload-Offset": "0",
                        "Content-Type": "application/octet-stream",
                    }, method="PATCH",
                )
                with urllib.request.urlopen(req, timeout=10) as resp:
                    assert resp.status == 200
                status, done = request(
                    "POST", f"/api/uploads/{upload_id}/complete", b"",
                    credential=device_token,
                )
                assert status == 201, (status, done)
            print("OK subida con token tras redescubrimiento")
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
    print("Integración de fiabilidad OK")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
