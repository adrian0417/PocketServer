#!/usr/bin/env python3
"""Integración temporal del sprint multimedia (servidor 1.6.0).

Arranca un servidor real sobre un directorio temporal, sube un vídeo y un
PDF sintéticos, les sube miniatura/preview como haría el cliente Android
(PUT /api/files/{id}/derivatives/{kind}), verifica has_thumbnail en el
listado, descarga el derivado y hace un Range seek sobre el original.

Uso: python3 tools/media_integration_test.py   (exit 0 si todo pasa)
Solo biblioteca estándar; no toca datos reales ni token.txt.
"""
from __future__ import annotations

import binascii
import hashlib
import json
import struct
import sys
import tempfile
import threading
import urllib.error
import urllib.request
import zlib
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from redmi_drive.app import create_server  # noqa: E402
from redmi_drive.config import Config  # noqa: E402

TOKEN = "media-integration-token"


def make_png(width=320, height=180, rgb=(40, 90, 160)) -> bytes:
    """PNG real con stdlib: válido para el parseo de cabeceras y Pillow."""
    def chunk(kind, payload):
        return (struct.pack(">I", len(payload)) + kind + payload
                + struct.pack(">I", binascii.crc32(kind + payload) & 0xFFFFFFFF))
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    raw = b"".join(b"\x00" + bytes(rgb) * width for _ in range(height))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr)
            + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b""))


class Client:
    def __init__(self, port):
        self.base = f"http://127.0.0.1:{port}"

    def request(self, method, path, *, raw=None, payload=None, headers=None,
                auth=True):
        hdrs = dict(headers or {})
        data = raw
        if payload is not None:
            data = json.dumps(payload).encode()
            hdrs["Content-Type"] = "application/json"
        if auth:
            hdrs["Authorization"] = f"Bearer {TOKEN}"
        req = urllib.request.Request(self.base + path, data=data,
                                     method=method, headers=hdrs)
        try:
            with urllib.request.urlopen(req, timeout=10) as resp:
                return resp.status, resp.headers, resp.read()
        except urllib.error.HTTPError as exc:
            return exc.code, exc.headers, exc.read()

    def json(self, method, path, **kwargs):
        status, _headers, body = self.request(method, path, **kwargs)
        return status, json.loads(body) if body else {}

    def upload(self, name, content, mime):
        sha = hashlib.sha256(content).hexdigest()
        status, init = self.json("POST", "/api/uploads", payload={
            "name": name, "folder": "", "mime": mime,
            "size": len(content), "sha256": sha})
        assert status == 201, init
        if init.get("deduplicated"):
            return init["file"]
        upload_id = init["upload_id"]
        status, _ = self.json("PATCH", f"/api/uploads/{upload_id}",
                              raw=content, headers={"Upload-Offset": "0"})
        assert status == 200
        status, done = self.json("POST", f"/api/uploads/{upload_id}/complete",
                                 raw=b"")
        assert status == 201, done
        return done["file"]


def check(label, condition, detail=""):
    print(f"{'OK ' if condition else 'FAIL'} {label} {detail}".rstrip())
    if not condition:
        raise AssertionError(label)


def main() -> int:
    video = bytes(range(256)) * 200  # 51.200 bytes sintéticos
    pdf = b"%PDF-1.7\n" + b"pagina-sintetica" * 100
    thumb = make_png(320, 180)
    preview = make_png(1280, 720, (160, 90, 40))

    with tempfile.TemporaryDirectory(prefix="redmi-media-it-") as tmp:
        root = Path(tmp)
        config = Config(root=root, data_dir=root / "data", host="127.0.0.1",
                        port=0, token=TOKEN, discovery_udp_port=0)
        server = create_server(config)
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            client = Client(port)
            status, health = client.json("GET", "/health", auth=False)
            check("health 1.8.0", status == 200 and health["version"] == "1.8.0",
                  f"version={health.get('version')}")

            record = client.upload("clip.mp4", video, "video/mp4")
            check("vídeo subido sin miniatura", not record["has_thumbnail"])
            status, _, _ = client.request(
                "GET", f"/api/files/{record['id']}/thumbnail")
            check("thumbnail vídeo sin derivado -> 404", status == 404)

            status, _ = client.json(
                "PUT", f"/api/files/{record['id']}/derivatives/thumbnail",
                raw=thumb, headers={"Content-Type": "image/png"}, auth=False)
            check("PUT derivado sin frase -> 401", status == 401)

            status, payload = client.json(
                "PUT", f"/api/files/{record['id']}/derivatives/thumbnail",
                raw=thumb,
                headers={"Content-Type": "image/png",
                         "X-Derivative-Sha256":
                             hashlib.sha256(thumb).hexdigest()})
            check("PUT thumbnail vídeo", status == 200
                  and payload["file"]["has_thumbnail"], f"status={status}")
            status, payload = client.json(
                "PUT", f"/api/files/{record['id']}/derivatives/preview",
                raw=preview, headers={"Content-Type": "image/png"})
            check("PUT preview vídeo", status == 200
                  and payload["file"]["has_preview"], f"status={status}")

            status, listed = client.json("GET", "/api/files")
            listed_file = next(f for f in listed["files"]
                               if f["id"] == record["id"])
            check("listado has_thumbnail/has_preview",
                  listed_file["has_thumbnail"] and listed_file["has_preview"])

            status, headers, body = client.request(
                "GET", f"/api/files/{record['id']}/thumbnail")
            check("GET thumbnail = bytes subidos",
                  status == 200 and body == thumb
                  and headers.get_content_type() == "image/png")
            status, _headers, body = client.request(
                "GET", f"/api/files/{record['id']}/preview")
            check("GET preview = bytes subidos",
                  status == 200 and body == preview)

            # Range seek sobre el original (reproductor de vídeo)
            status, headers, body = client.request(
                "GET", f"/api/files/{record['id']}/download",
                headers={"Range": "bytes=10000-10999"})
            check("Range seek vídeo 206",
                  status == 206 and body == video[10000:11000]
                  and headers["Content-Range"]
                  == f"bytes 10000-10999/{len(video)}",
                  f"status={status} range={headers.get('Content-Range')}")

            pdf_record = client.upload("informe.pdf", pdf, "application/pdf")
            status, payload = client.json(
                "PUT", f"/api/files/{pdf_record['id']}/derivatives/thumbnail",
                raw=make_png(200, 280), headers={"Content-Type": "image/png"})
            check("PUT thumbnail PDF", status == 200
                  and payload["file"]["has_thumbnail"], f"status={status}")
            status, _headers, body = client.request(
                "GET", f"/api/files/{pdf_record['id']}/thumbnail")
            check("GET thumbnail PDF", status == 200
                  and body == make_png(200, 280))
        finally:
            server.shutdown()
            server.server_close()
    print("OK: integración multimedia (vídeo/PDF, derivados, Range) verificada")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
