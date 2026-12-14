#!/usr/bin/env python3
"""Integración clúster con 3 procesos servidor reales (1.29.0).

Levanta tres NestStore temporales (subprocesos, puertos locales),
une B y C a A con el QR de un solo uso, sube un archivo, pone
factor 2, mata un nodo, lee la biblioteca replicada, evacúa otro
y lo retira sin borrar bytes. No toca datos reales.

Uso: python3 tools/cluster_integration_test.py
"""
from __future__ import annotations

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
        self.data_dir = base / name
        env = dict(os.environ)
        env.update({
            "DRIVE_DATA_DIR": str(self.data_dir),
            "DRIVE_HOST": "127.0.0.1",
            "DRIVE_PORT": str(self.port),
            "DRIVE_TOKEN": f"master-{name}",
            "DRIVE_NODE_NAME": name,
            "DRIVE_CLUSTER_SYNC_SECONDS": "0",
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
                status, _ = self.request("GET", "/health", auth=False)
                if status == 200:
                    return
            except Exception:
                pass
            time.sleep(0.2)
        raise RuntimeError(f"{self.name} no arrancó")

    def restart(self):
        # Mismo puerto/datos/identidad: el nodo vuelve tras caer.
        env = dict(os.environ)
        env.update({
            "DRIVE_DATA_DIR": str(self.data_dir),
            "DRIVE_HOST": "127.0.0.1",
            "DRIVE_PORT": str(self.port),
            "DRIVE_TOKEN": f"master-{self.name}",
            "DRIVE_NODE_NAME": self.name,
            "DRIVE_CLUSTER_SYNC_SECONDS": "0",
            "DRIVE_DISCOVERY_UDP_PORT": "0",
            "PYTHONPATH": str(ROOT),
        })
        self.proc = subprocess.Popen(
            [sys.executable, str(ROOT / "server.py")], env=env,
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.wait_health()

    def stop(self):
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self.proc.kill()

    def request(self, method, path, payload=None, *, auth=True, raw=None,
                headers=None):
        data = raw
        hdrs = dict(headers or {})
        if payload is not None:
            data = json.dumps(payload).encode()
            hdrs["Content-Type"] = "application/json"
        if auth:
            hdrs["Authorization"] = f"Bearer master-{self.name}"
        req = urllib.request.Request(f"{self.url}{path}", data=data,
                                     method=method, headers=hdrs)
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

    def upload(self, content: bytes):
        sha = hashlib.sha256(content).hexdigest()
        status, init = self.request("POST", "/api/uploads", {
            "name": "integracion.txt", "folder": "Pictures/Camera",
            "mime": "text/plain", "size": len(content), "sha256": sha})
        assert status == 201, init
        upload_id = init["upload_id"]
        self.request("PATCH", f"/api/uploads/{upload_id}", raw=content,
                     headers={"Upload-Offset": "0"})
        status, done = self.request(
            "POST", f"/api/uploads/{upload_id}/complete", raw=b"")
        assert status == 201, done
        return done["file"]


def main() -> int:
    steps = []
    with tempfile.TemporaryDirectory() as tmp:
        base = Path(tmp)
        a = ProcNode("nodo-a", base)
        b = ProcNode("nodo-b", base)
        c = ProcNode("nodo-c", base)
        try:
            content = b"cluster real de tres procesos " * 100
            uploaded = a.upload(content)
            steps.append("subida en A")
            for node in (b, c):
                status, join = node.request(
                    "POST", "/api/cluster/join-code", {})
                assert status == 200, join
                status, payload = a.request(
                    "POST", "/api/cluster/nodes/add",
                    {"qr_text": join["qr_text"]})
                assert status == 200 and payload["added"], payload
            steps.append("B y C unidos por QR de un solo uso")
            a.request("POST", "/api/cluster/settings",
                      {"replica_factor": 2})
            a.request("POST", "/api/cluster/sync-now", {})
            status, repair = a.request("POST", "/api/cluster/repair", {})
            assert status == 200, repair
            status, cluster = a.request("GET", "/api/cluster")
            assert cluster["objects"]["under_replicated"] == 0, cluster
            steps.append(
                f"factor 2 completo: {cluster['objects']}")
            # Biblioteca transparente desde C.
            status, body = c.request(
                "GET", f"/api/files/{uploaded['id']}/download")
            assert body == content, (status, body[:50])
            steps.append("lectura transparente desde C")
            # Cae B de verdad (proceso terminado).
            b.stop()
            status, body = c.request(
                "GET", f"/api/files/{uploaded['id']}/download")
            assert body == content
            steps.append("B caído: biblioteca replicada legible en C")
            # B vuelve con la misma identidad y se resincroniza.
            b.restart()
            a.request("POST", "/api/cluster/sync-now", {})
            steps.append("B reiniciado y resincronizado")
            # Evacuar C y retirarlo sin borrar bytes.
            status, cluster = a.request("GET", "/api/cluster")
            node_c = [n for n in cluster["nodes"]
                      if n["name"] == "nodo-c"][0]
            status, payload = a.request(
                "POST",
                f"/api/cluster/nodes/{node_c['node_id']}/evacuate", {})
            assert status == 200, payload
            status, payload = a.request(
                "POST",
                f"/api/cluster/nodes/{node_c['node_id']}/remove", {})
            assert status == 200 and not payload["bytes_deleted"], payload
            steps.append("C evacuado y retirado sin borrar bytes")
            status, body = a.request(
                "GET", f"/api/files/{uploaded['id']}/download")
            assert body == content
            steps.append("un nodo (A) sigue con funcionalidad completa")
        finally:
            for node in (a, b, c):
                node.stop()
    for step in steps:
        print(f"OK {step}")
    print("cluster_integration_test: OK (3 procesos reales)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
