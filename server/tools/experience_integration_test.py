#!/usr/bin/env python3
"""Integración bloque D con 2 procesos reales (1.32.0).

Dos NestStore temporales unidos por QR de clúster: álbum
inteligente y playlist creados en A se replican a B; personas
(opt-in solo local) NO se replica; el mapa de nodos de B ve ambos;
una miembro sin servicio de música recibe 403 también en B.
No toca datos reales.

Uso: python3 tools/experience_integration_test.py
"""
from __future__ import annotations

import hashlib
import json
import os
import socket
import struct
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
BASE = "/api/family/experience"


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

    def upload(self, name, content, mime):
        sha = hashlib.sha256(content).hexdigest()
        status, init = self.request("POST", "/api/uploads", {
            "name": name, "mime": mime, "size": len(content),
            "sha256": sha})
        assert status == 201, init
        if init.get("deduplicated"):
            return init["file"]
        uid = init["upload_id"]
        self.request("PATCH", f"/api/uploads/{uid}", raw=content,
                     headers={"Upload-Offset": "0"})
        status, done = self.request(
            "POST", f"/api/uploads/{uid}/complete", {})
        assert status in (200, 201), done
        return done["file"]


def check(condition, message):
    if not condition:
        raise AssertionError(message)
    print(f"  ok: {message}")


def sync_both(a, b):
    for node in (a, b, a, b):
        node.request("POST", "/api/cluster/sync-now", {})


def id3_mp3():
    def frame(fid, payload):
        return fid + struct.pack(">I", len(payload)) + b"\x00\x00" \
            + payload
    frames = frame(b"TIT2", b"\x03Tema") \
        + frame(b"TPE1", b"\x03Artista")
    size = len(frames)
    sync = bytes([(size >> 21) & 0x7F, (size >> 14) & 0x7F,
                  (size >> 7) & 0x7F, size & 0x7F])
    return b"ID3\x03\x00\x00" + sync + frames + b"\xff\xfb" \
        + b"\x00" * 1000


def main() -> int:
    with tempfile.TemporaryDirectory() as tmp:
        base = Path(tmp)
        a = ProcNode("a", base)
        b = ProcNode("b", base)
        try:
            print("Uniendo B al clúster de A…")
            _, join = b.request("POST", "/api/cluster/join-code", {})
            status, _ = a.request("POST", "/api/cluster/nodes/add",
                                  {"qr_text": join["qr_text"]})
            check(status == 200, "B unido")
            sync_both(a, b)

            print("Bloque D en A: smart album, playlist, personas…")
            song = a.upload("tema.mp3", id3_mp3(), "audio/mpeg")
            status, out = a.request("POST", f"{BASE}/smart-albums", {
                "name": "Música", "rule": {"kind": "media_type",
                                           "media_type": "audio"}})
            check(status == 201, "álbum inteligente creado en A")
            status, out = a.request("POST", f"{BASE}/music/playlists",
                                    {"name": "Viaje"})
            playlist_id = out["playlist"]["id"]
            a.request("POST",
                      f"{BASE}/music/playlists/{playlist_id}/items",
                      {"file_ids": [song["id"]]})
            a.request("POST", f"{BASE}/people/enable",
                      {"consent": True, "local_only": True})
            status, out = a.request("POST", f"{BASE}/people",
                                    {"name": "Lucía"})
            check(status == 201, "persona local creada en A")

            print("Miembro sin música…")
            _, created = a.request("POST", "/api/family/users",
                                   {"name": "Lucía"})
            _, invite = a.request(
                "POST", "/api/family/invitations",
                {"user_id": created["user"]["id"]})
            _, accepted = a.request(
                "POST", "/api/family/invite/accept",
                {"qr_text": invite["qr_text"],
                 "device_name": "móvil"}, token=None)
            member = accepted["token"]

            sync_both(a, b)
            print("Comprobando B…")
            status, out = b.request("GET", f"{BASE}/smart-albums")
            names = [x["name"] for x in out["smart_albums"]]
            check("Música" in names,
                  "álbum inteligente replicado a B")
            status, out = b.request("GET", f"{BASE}/music/playlists")
            names = [x["name"] for x in out["playlists"]]
            check("Viaje" in names, "playlist replicada a B")
            status, out = b.request("GET", f"{BASE}/people/status")
            check(not out["enabled"]
                  and out["people_count"] == 0,
                  "personas NO se replica (solo local en A)")
            status, out = b.request("GET", f"{BASE}/node-map")
            check(out["summary"]["nodes_total"] == 2,
                  "mapa de nodos ve ambos nodos")
            status, _ = b.request("GET", f"{BASE}/music",
                                  token=member)
            check(status == 403,
                  "miembro sin servicio música: 403 en B")
            status, _ = b.request("GET", f"{BASE}/music", token=None)
            check(status == 401, "sin auth: 401")
            print("INTEGRACIÓN BLOQUE D OK")
            return 0
        finally:
            a.stop()
            b.stop()


if __name__ == "__main__":
    raise SystemExit(main())
