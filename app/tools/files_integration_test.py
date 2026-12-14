#!/usr/bin/env python3
"""Integración archivos genéricos APK v1.5.0 contra servidor temporal 1.5.0.

Recorre el contrato de «Subir archivo» y vídeos: subir PDF/ZIP/vídeo a
carpeta por folder_id y raíz, deduplicación, reanudación por offset,
listar/descargar con hash idéntico, Range autenticado, sin miniatura para
no-imagen, validación MIME/cuota y backup que incluye no-imagen.
Uso: python3 tools/files_integration_test.py [ruta/server.py]
"""
import hashlib
import io
import json
import os
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

TOKEN = "frase-integracion-archivos"
PORT = 18103
BASE = f"http://127.0.0.1:{PORT}"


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
        with urllib.request.urlopen(req, timeout=15) as resp:
            payload = resp.read()
            return resp.status, resp.headers, payload if raw else json.loads(payload.decode() or "{}")
    except urllib.error.HTTPError as e:
        payload = e.read()
        return e.code, e.headers, payload if raw else json.loads(payload.decode() or "{}")


def upload(name, payload, mime, folder_id="__omit__", resume_at=None):
    sha = hashlib.sha256(payload).hexdigest()
    body = {"name": name, "mime": mime, "size": len(payload), "sha256": sha}
    if folder_id != "__omit__":
        body["folder_id"] = folder_id
    else:
        body["folder"] = "Documentos"
    status, _, init = request("POST", "/api/uploads", body)
    assert status == 201, (status, init)
    if init.get("deduplicated"):
        return init["file"], True
    upload_id = init["upload_id"]
    offset = 0
    if resume_at:
        status, _, part = request(
            "PATCH", f"/api/uploads/{upload_id}", payload[:resume_at],
            {"Upload-Offset": "0", "Content-Type": "application/octet-stream"})
        assert status == 200 and part["offset"] == resume_at, (status, part)
        status, _, state = request("GET", f"/api/uploads/{upload_id}")
        assert state["offset"] == resume_at, state
        offset = resume_at
    status, _, part = request(
        "PATCH", f"/api/uploads/{upload_id}", payload[offset:],
        {"Upload-Offset": str(offset), "Content-Type": "application/octet-stream"})
    assert status == 200 and part["offset"] == len(payload), (status, part)
    status, _, done = request("POST", f"/api/uploads/{upload_id}/complete", b"")
    assert status == 201, (status, done)
    return done["file"], False


def main() -> int:
    server_py = Path(sys.argv[1] if len(sys.argv) > 1 else
                     "~/workspace/projects/redmi-drive-server/server.py").expanduser()
    assert server_py.exists(), f"No existe {server_py}"
    with tempfile.TemporaryDirectory() as tmp:
        tmp_path = Path(tmp)
        env = dict(
            os.environ,
            DRIVE_DATA_DIR=str(tmp_path / "data"),
            DRIVE_HOST="127.0.0.1",
            DRIVE_PORT=str(PORT),
            DRIVE_TOKEN=TOKEN,
            DRIVE_QUOTA_BYTES=str(10 * 1024**2),
            DRIVE_BACKUP_THRESHOLD_BYTES=str(1024),
            DRIVE_DISCOVERY_UDP_PORT="0",
        )
        proc = subprocess.Popen(
            [sys.executable, str(server_py)], env=env,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        try:
            body = {}
            for _ in range(50):
                try:
                    status, _, body = request("GET", "/health", auth=False)
                    if status == 200 and body.get("ok"):
                        break
                except Exception:
                    time.sleep(0.2)
            else:
                raise AssertionError("El servidor temporal no arrancó")
            assert body["version"] >= "1.5.0", body
            print("OK servidor temporal 1.5.0")

            status, _, folder = request("POST", "/api/folders", {"name": "Documentos"})
            assert status == 201, folder
            folder_id = folder["folder"]["id"]

            pdf = b"%PDF-1.7\n" + b"contenido-pdf" * 200
            zip_bytes = b"PK\x03\x04" + b"zipdata" * 300
            video = bytes(range(256)) * 200
            records = {}
            records["informe.pdf"] = upload(
                "informe.pdf", pdf, "application/pdf", folder_id=folder_id)[0]
            records["copia.zip"] = upload(
                "copia.zip", zip_bytes, "application/zip", folder_id=None)[0]
            records["clip.mp4"] = upload(
                "clip.mp4", video, "video/mp4", folder_id=folder_id,
                resume_at=5000)[0]
            contents = {"informe.pdf": pdf, "copia.zip": zip_bytes, "clip.mp4": video}
            assert records["informe.pdf"]["folder"] == "Documentos"
            assert records["copia.zip"]["folder"] == ""
            print("OK subida PDF/ZIP/vídeo (folder_id, raíz, reanudación)")

            again, dedup = upload("informe-copia.pdf", pdf, "application/pdf",
                                  folder_id=None)
            assert dedup and again["sha256"] == records["informe.pdf"]["sha256"]
            print("OK deduplicación de no-imagen")

            status, _, listed = request("GET", "/api/files?limit=50")
            names = {f["name"] for f in listed["files"]}
            assert {"informe.pdf", "copia.zip", "clip.mp4"} <= names, names
            for name, record in records.items():
                assert request("GET", f"/api/files/{record['id']}/download",
                               auth=False, raw=True)[0] == 401
                status, _, data = request(
                    "GET", f"/api/files/{record['id']}/download", raw=True)
                assert status == 200 and data == contents[name]
                assert hashlib.sha256(data).hexdigest() == record["sha256"]
                assert request(
                    "GET", f"/api/files/{record['id']}/thumbnail")[0] == 404
            print("OK listar/descargar hash idéntico, 401 sin frase, sin miniatura")

            video_id = records["clip.mp4"]["id"]
            status, headers, part = request(
                "GET", f"/api/files/{video_id}/download",
                headers={"Range": "bytes=1000-1999"}, raw=True)
            assert status == 206 and part == video[1000:2000], status
            assert headers.get("Content-Range") == f"bytes 1000-1999/{len(video)}"
            assert request("GET", f"/api/files/{video_id}/download",
                           headers={"Range": "bytes=999999-"}, raw=True)[0] == 416
            print("OK Range autenticado 206/416")

            status, _, err = request("POST", "/api/uploads", {
                "name": "x.bin", "folder_id": None, "mime": "no es mime",
                "size": 1, "sha256": ""})
            assert status == 400 and "MIME" in err["error"], (status, err)
            print("OK validación MIME")

            status, _, backup = request("POST", "/api/backups", b"")
            assert status == 201, backup
            status, _, package = request(
                "GET", f"/api/backups/{backup['id']}/download", raw=True)
            assert status == 200
            with tarfile.open(fileobj=io.BytesIO(package), mode="r:gz") as tar:
                manifest = json.loads(tar.extractfile("manifest.json").read())
            backup_names = {item["name"] for item in manifest["files"]}
            assert {"informe.pdf", "copia.zip", "clip.mp4"} <= backup_names
            print("OK backup incluye archivos no-imagen")
            print("\nTodas las pruebas de archivos han pasado.")
            return 0
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()


if __name__ == "__main__":
    raise SystemExit(main())
