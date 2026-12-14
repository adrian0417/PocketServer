#!/usr/bin/env python3
"""Integración cómputo distribuido con 3 procesos reales (1.30.0).

Levanta tres NestStore temporales con worker activo, une B y C a
A por QR, sube foto+vídeo y comprueba: auto-encolado replicado,
ejecución en segundo plano, etiquetas por comando externo, OCR
bloqueado sin tesseract (o hecho si está), integridad,
transcodificación 720p servida desde otro nodo, migración del
servicio Notas y failover al matar el proceso que lo hospeda.
No toca datos reales.

Uso: python3 tools/compute_integration_test.py
"""
from __future__ import annotations

import hashlib
import io
import json
import os
import shutil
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
    def __init__(self, name: str, base: Path, labels_script: Path):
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
            "DRIVE_CLUSTER_SYNC_SECONDS": "2",
            "DRIVE_COMPUTE_POLL_SECONDS": "1",
            "DRIVE_DISCOVERY_UDP_PORT": "0",
            "DRIVE_LABELS_CMD": json.dumps(
                [sys.executable, str(labels_script)]),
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

    def stop(self):
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=8)
            except subprocess.TimeoutExpired:
                self.proc.kill()

    def request(self, method, path, payload=None, *, auth=True,
                raw=None, headers=None):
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
            with urllib.request.urlopen(req, timeout=20) as resp:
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
            "name": name, "folder": "Pictures/Camera", "mime": mime,
            "size": len(content), "sha256": sha})
        assert status == 201, init
        upload_id = init["upload_id"]
        self.request("PATCH", f"/api/uploads/{upload_id}", raw=content,
                     headers={"Upload-Offset": "0"})
        status, done = self.request(
            "POST", f"/api/uploads/{upload_id}/complete", raw=b"")
        assert status == 201, done
        return done["file"]


def wait_jobs(node, kinds_done, timeout=60):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        status, payload = node.request("GET", "/api/cluster/jobs?limit=100")
        assert status == 200, payload
        last = payload
        done = {j["kind"] for j in payload["jobs"]
                if j["status"] == "done"}
        if set(kinds_done) <= done:
            return payload
        time.sleep(0.5)
    raise AssertionError(f"trabajos no terminaron: {last}")


def main() -> int:
    steps = []
    with tempfile.TemporaryDirectory() as tmp:
        base = Path(tmp)
        labels_script = base / "labeler.py"
        labels_script.write_text(
            "import json,sys; print(json.dumps("
            "[{'label':'integracion','confidence':0.95}]))")
        from PIL import Image
        buffer = io.BytesIO()
        Image.new("RGB", (320, 240), (30, 120, 200)).save(
            buffer, "JPEG")
        photo = buffer.getvalue()
        video_path = base / "clip.mp4"
        if shutil.which("ffmpeg"):
            subprocess.run(
                ["ffmpeg", "-nostdin", "-y", "-f", "lavfi", "-i",
                 "testsrc=duration=2:size=640x360:rate=10",
                 "-c:v", "libx264", "-pix_fmt", "yuv420p",
                 str(video_path)], capture_output=True, timeout=60,
                check=True)
        a = ProcNode("nodo-a", base, labels_script)
        b = ProcNode("nodo-b", base, labels_script)
        c = ProcNode("nodo-c", base, labels_script)
        try:
            for node in (b, c):
                status, join = node.request(
                    "POST", "/api/cluster/join-code", {})
                assert status == 200, join
                status, payload = a.request(
                    "POST", "/api/cluster/nodes/add",
                    {"qr_text": join["qr_text"]})
                assert status == 200 and payload["added"], payload
            steps.append("B y C unidos por QR")
            photo_file = a.upload("foto.jpg", photo, "image/jpeg")
            # Auto-encolado + worker en segundo plano en algún nodo.
            wait_jobs(a, {"thumbnail", "duplicates"})
            steps.append("miniatura/duplicados auto-encolados y hechos")
            for kind in ("labels", "integrity", "ocr"):
                status, payload = a.request(
                    "POST", "/api/cluster/jobs",
                    {"kind": kind, "file_id": photo_file["id"]})
                assert status == 200, payload
            wait_jobs(a, {"labels", "integrity"})
            status, payload = a.request(
                "GET", "/api/cluster/jobs?kind=ocr")
            ocr_job = payload["jobs"][0]
            if shutil.which("tesseract"):
                wait_jobs(a, {"ocr"})
                steps.append("OCR hecho con tesseract")
            else:
                assert ocr_job["status"] == "queued", ocr_job
                steps.append("OCR en cola visible sin tesseract "
                             "(capacidad ausente, no fingida)")
            steps.append("objetos (comando externo) e integridad hechos")
            if video_path.is_file():
                video_file = a.upload("clip.mp4",
                                      video_path.read_bytes(),
                                      "video/mp4")
                a.request("POST", "/api/cluster/jobs", {
                    "kind": "transcode", "file_id": video_file["id"]})
                wait_jobs(a, {"transcode"}, timeout=120)
                # Servido desde C tras converger catálogo/artefacto:
                # artefacto traído verificado del nodo que lo generó.
                deadline = time.time() + 30
                status, body = 0, b""
                while time.time() < deadline:
                    status, body = c.request(
                        "GET",
                        f"/api/files/{video_file['id']}/transcoded")
                    if status == 200:
                        break
                    time.sleep(0.5)
                assert status == 200 and len(body) > 1000, (status, repr(body)[:200])
                steps.append(
                    f"transcodificado 720p ({len(body)} B) servido "
                    "desde C")
            # Servicio Notas: instalar en A, migrar a B, failover.
            status, _ = a.request("POST", "/api/services/notas/install",
                                  {})
            assert status == 200
            status, _ = a.request("POST", "/svc/notas/notes",
                                  {"text": "nota distribuida"})
            assert status in (200, 201), status
            status, cluster = a.request("GET", "/api/cluster")
            node_b = [n for n in cluster["nodes"]
                      if n["name"] == "nodo-b"][0]
            status, placed = a.request(
                "POST", "/api/cluster/services/notas/place",
                {"node_id": node_b["node_id"]})
            assert status == 200, placed
            status, notes = a.request("GET", "/svc/notas/notes")
            assert status == 200, notes
            assert any(n.get("text") == "nota distribuida"
                       for n in notes["notes"]), notes
            steps.append("Notas migrado a B con datos, invocado vía A")
            status, _ = a.request("POST", "/svc/notas/notes",
                                  {"text": "tras migrar"})
            assert status in (200, 201), status
            time.sleep(3)  # standby en segundo plano
            b.stop()  # proceso B muerto de verdad
            status, notes = a.request("GET", "/svc/notas/notes")
            assert status == 200, notes
            texts = [n.get("text") for n in notes["notes"]]
            assert "tras migrar" in texts, texts
            steps.append("B caído: failover de Notas con standby")
            status, compute = a.request("GET", "/api/cluster/compute")
            assert status == 200
            steps.append(f"estado cómputo: {compute['counts']}")
        finally:
            for node in (a, b, c):
                node.stop()
    for step in steps:
        print(f"OK {step}")
    print("compute_integration_test: OK (3 procesos reales)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
