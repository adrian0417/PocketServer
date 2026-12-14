#!/usr/bin/env python3
"""Integración familia/permisos con 2 procesos reales (1.31.0).

Levanta dos NestStore temporales, une B a A por QR de clúster,
crea una familiar con invitación QR en A, comprueba que su token
funciona en B tras sincronizar (usuario/dispositivo replicados),
que las rutas legacy le dan 403 en ambos, que sube al álbum
compartido, y que revocar sus dispositivos en A la deja fuera
también en B. No toca datos reales.

Uso: python3 tools/family_integration_test.py
"""
from __future__ import annotations

import json
import os
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def free_port() -> int:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class ProcNode:
    def __init__(self, name: str, base: Path):
        self.name = name
        self.port = free_port()
        self.url = f"http://127.0.0.1:{self.port}"
        env = dict(os.environ)
        env.update({
            "DRIVE_DATA_DIR": str(base / name),
            "DRIVE_HOST": "127.0.0.1",
            "DRIVE_PORT": str(self.port),
            "DRIVE_TOKEN": f"master-{name}",
            "DRIVE_NODE_NAME": name,
            "DRIVE_CLUSTER_SYNC_SECONDS": "2",
            "DRIVE_COMPUTE_POLL_SECONDS": "0",
            "DRIVE_DISCOVERY_UDP_PORT": "0",
            "PYTHONPATH": str(ROOT),
        })
        self.proc = subprocess.Popen(
            [sys.executable, str(ROOT / "server.py")], env=env,
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.wait_health()

    def wait_health(self):
        deadline = time.time() + 20
        while time.time() < deadline:
            try:
                status, _ = self.request("GET", "/health", token=None)
                if status == 200:
                    return
            except Exception:
                pass
            time.sleep(0.2)
        raise RuntimeError(f"{self.name} no arrancó")

    def stop(self):
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=8)
            except subprocess.TimeoutExpired:
                self.proc.kill()

    def request(self, method, path, payload=None, *, token="master",
                raw=None, headers=None):
        if token == "master":
            token = f"master-{self.name}"
        data = raw
        hdrs = dict(headers or {})
        if payload is not None:
            data = json.dumps(payload).encode()
            hdrs["Content-Type"] = "application/json"
        if token:
            hdrs["Authorization"] = f"Bearer {token}"
        req = urllib.request.Request(
            f"{self.url}{path}", data=data, method=method,
            headers=hdrs)
        try:
            with urllib.request.urlopen(req, timeout=15) as resp:
                body = resp.read()
                if body and resp.headers.get_content_type() == \
                        "application/json":
                    return resp.status, json.loads(body)
                return resp.status, body
        except urllib.error.HTTPError as exc:
            body = exc.read()
            try:
                return exc.code, json.loads(body)
            except Exception:
                return exc.code, body


def check(condition, message):
    if not condition:
        raise AssertionError(message)
    print(f"  ok: {message}")


def sync_both(a: ProcNode, b: ProcNode):
    a.request("POST", "/api/cluster/sync-now", {})
    b.request("POST", "/api/cluster/sync-now", {})
    a.request("POST", "/api/cluster/sync-now", {})


def main() -> int:
    with tempfile.TemporaryDirectory() as tmp:
        base = Path(tmp)
        a = ProcNode("a", base)
        b = ProcNode("b", base)
        try:
            print("Uniendo B al clúster de A por QR…")
            status, join = b.request("POST", "/api/cluster/join-code",
                                     {})
            check(status == 200, "código de unión de B")
            status, added = a.request(
                "POST", "/api/cluster/nodes/add",
                {"qr_text": join["qr_text"]})
            check(status == 200, f"B unido ({added})")
            sync_both(a, b)

            print("Creando familiar e invitación en A…")
            status, created = a.request(
                "POST", "/api/family/users",
                {"name": "Lucía", "quota_bytes": 10_000_000})
            check(status == 201, "usuario creado")
            user_id = created["user"]["id"]
            status, album = a.request(
                "POST", "/api/family/shared-album",
                {"name": "Familia", "user_ids": [user_id],
                 "permission": "edit"})
            check(status == 201, "álbum compartido creado")
            status, invite = a.request(
                "POST", "/api/family/invitations",
                {"user_id": user_id})
            check(status == 201 and
                  invite["qr_text"].startswith("neststore://invite?"),
                  "invitación QR emitida")
            status, accepted = a.request(
                "POST", "/api/family/invite/accept",
                {"qr_text": invite["qr_text"],
                 "device_name": "Móvil Lucía"}, token=None)
            check(status == 201, "invitación aceptada sin frase maestra")
            member = accepted["token"]
            status, _ = a.request(
                "POST", "/api/family/invite/accept",
                {"code": invite["code"]}, token=None)
            check(status == 401, "invitación de un solo uso")

            print("Gate de miembro en A y subida al álbum…")
            status, _ = a.request("GET", "/api/files", token=member)
            check(status == 403, "legacy /api/files denegado en A")
            status, uploaded = a.request(
                "POST",
                f"/api/family/upload?name=foto.txt"
                f"&album_id={album['album_id']}&space_id=space-family",
                raw=b"foto-familiar", token=member,
                headers={"Content-Type": "text/plain"})
            check(status == 201, "subida familiar al álbum")

            print("Sincronizando y probando el token en B…")
            sync_both(a, b)
            status, me = b.request("GET", "/api/family/me",
                                   token=member)
            check(status == 200 and me["user"]["name"] == "Lucía",
                  "token de miembro válido en B (replicado)")
            status, _ = b.request("GET", "/api/files", token=member)
            check(status == 403, "legacy /api/files denegado en B")
            status, files = b.request(
                "GET",
                f"/api/family/files?album_id={album['album_id']}",
                token=member)
            check(status == 200 and files["count"] == 1,
                  "álbum compartido visible en B")

            print("Revocando en A; B debe dejarla fuera…")
            status, revoked = a.request(
                "POST", f"/api/family/users/{user_id}/revoke-devices",
                {})
            check(revoked["revoked_devices"] == 1, "dispositivo revocado")
            sync_both(a, b)
            status, _ = b.request("GET", "/api/family/me",
                                  token=member)
            check(status == 401, "revocación efectiva también en B")
            status, overview = a.request("GET", "/api/family")
            check(overview["principal"]["name"] == "Adrian",
                  "Adrian sigue admin")
            print("INTEGRACIÓN FAMILIA OK")
            return 0
        finally:
            a.stop()
            b.stop()


if __name__ == "__main__":
    raise SystemExit(main())
