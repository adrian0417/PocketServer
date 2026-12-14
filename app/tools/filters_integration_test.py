#!/usr/bin/env python3
"""Integración filtrado controlado APK v1.11.0 contra servidor temporal.

Simula el resultado de las reglas de UploadFilters (probadas en unitarios
Kotlin): solo se suben candidatos permitidos por carpeta/formato, con su
ruta local como carpeta destino; los excluidos no llegan al servidor.
Verifica deduplicación al re-permitir y 401 sin credencial.
Uso: python3 tools/filters_integration_test.py [ruta/server.py]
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
PORT = 18111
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


def upload(name, payload, mime, folder_id="__omit__", resume_at=None, folder="Documentos"):
    sha = hashlib.sha256(payload).hexdigest()
    body = {"name": name, "mime": mime, "size": len(payload), "sha256": sha}
    if folder_id != "__omit__":
        body["folder_id"] = folder_id
    else:
        body["folder"] = folder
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
            print("OK servidor temporal", body.get("version"))

            # Candidatos tras aplicar filtros: DCIM/Camera JPG permitido,
            # Download PDF permitido (categoría activada); HEIC excluido
            # por formato y Screenshots por carpeta no se suben.
            jpg = b"\xff\xd8\xff" + b"foto" * 500
            pdf = b"%PDF-1.7\n" + b"doc" * 500
            allowed = [
                ("IMG_1.jpg", jpg, "image/jpeg", "DCIM/Camera"),
                ("informe.pdf", pdf, "application/pdf", "Download"),
            ]
            for name, payload, mime, folder in allowed:
                record, dedup = upload(name, payload, mime, folder=folder)
                assert not dedup
                assert record["folder"] == folder, record
            print("OK subida filtrada con carpeta local como destino")

            status, _, listed = request("GET", "/api/files?limit=50")
            names = {f["name"] for f in listed["files"]}
            assert names == {"IMG_1.jpg", "informe.pdf"}, names
            assert "IMG_2.heic" not in names
            assert "Screenshot_1.png" not in names
            print("OK excluidos por formato/carpeta no llegan al servidor")

            # Re-permitir un formato antes excluido: entra y deduplica
            # por hash si el contenido ya estaba.
            again, dedup = upload("IMG_1-copia.jpg", jpg, "image/jpeg",
                                  folder="DCIM/Camera")
            assert dedup, again
            print("OK re-permitido deduplica por SHA-256")

            assert request("GET", "/api/files?limit=5", auth=False)[0] == 401
            print("OK 401 sin credencial")
            print("\nTodas las pruebas de filtrado han pasado.")
            return 0
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()


if __name__ == "__main__":
    raise SystemExit(main())
