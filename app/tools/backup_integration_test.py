#!/usr/bin/env python3
"""Integración Copias APK v1.4.0 contra servidor temporal 1.4.0.

Recorre el contrato que consume la pestaña Copias: stats, crear paquete
incremental (sin confirmar), duplicado 409 reutilizable, descarga con
verificación SHA-256/tamaño, confirmación explícita e idempotente,
409 sin pendientes, y restauración del paquete descargado con
tools/restore_backup.py en un directorio temporal comprobando catálogo
y objetos. Uso: python3 tools/backup_integration_test.py [ruta/server.py]
"""
import hashlib
import json
import os
import sqlite3
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

TOKEN = "frase-temporal-integracion"
PORT = 18102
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


def upload(name, payload, folder="Pictures/Camera"):
    sha = hashlib.sha256(payload).hexdigest()
    status, _, init = request("POST", "/api/uploads", {
        "name": name, "folder": folder, "mime": "text/plain",
        "size": len(payload), "sha256": sha,
    })
    assert status == 201 and not init["deduplicated"], (status, init)
    upload_id = init["upload_id"]
    status, _, part = request(
        "PATCH", f"/api/uploads/{upload_id}", payload,
        {"Upload-Offset": "0", "Content-Type": "application/octet-stream"},
    )
    assert status == 200 and part["offset"] == len(payload), (status, part)
    status, _, done = request("POST", f"/api/uploads/{upload_id}/complete", b"")
    assert status == 201, (status, done)
    return done["file"]


def main() -> int:
    server_py = Path(sys.argv[1] if len(sys.argv) > 1 else
                     "~/workspace/projects/redmi-drive-server/server.py").expanduser()
    assert server_py.exists(), f"No existe {server_py}"
    restore_py = server_py.parent / "tools" / "restore_backup.py"
    assert restore_py.exists(), f"No existe {restore_py}"

    with tempfile.TemporaryDirectory() as tmp:
        tmp_path = Path(tmp)
        env = dict(
            os.environ,
            DRIVE_DATA_DIR=str(tmp_path / "data"),
            DRIVE_HOST="127.0.0.1",
            DRIVE_PORT=str(PORT),
            DRIVE_TOKEN=TOKEN,
            DRIVE_QUOTA_BYTES=str(100 * 1024**2),
            DRIVE_BACKUP_THRESHOLD_BYTES=str(1024),
            DRIVE_DISCOVERY_UDP_PORT="0",
        )
        proc = subprocess.Popen(
            [sys.executable, str(server_py)], env=env,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        )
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
            assert body["version"] >= "1.4.0", body
            print(f"OK servidor temporal {body['version']}")

            contents = [b"foto-uno" * 200, b"foto-dos" * 300]
            files = [upload(f"f{i}.txt", content) for i, content in enumerate(contents)]

            status, _, stats = request("GET", "/api/stats")
            assert status == 200, (status, stats)
            assert stats["unbacked_bytes"] == sum(map(len, contents)), stats
            assert stats["last_confirmed_backup_at"] is None, stats
            assert request("GET", "/api/backups", auth=False)[0] == 401
            status, _, listed = request("GET", "/api/backups")
            assert listed["backups"] == [], listed
            print("OK stats sin backup externo y lista vacía (401 sin frase)")

            # Crear NO confirma: sigue sin copia externa.
            status, _, backup = request("POST", "/api/backups", b"")
            assert status == 201, (status, backup)
            assert backup["status"] == "ready" and backup["package_available"], backup
            assert backup["confirmed_at"] is None and backup["file_count"] == 2, backup
            status, _, stats = request("GET", "/api/stats")
            assert stats["unbacked_bytes"] > 0 and stats["last_confirmed_backup_at"] is None, stats
            print("OK crear paquete ready sin marcar backup externo")

            # Duplicado accidental: 409 con el paquete ready reutilizable.
            status, _, dup = request("POST", "/api/backups", b"")
            assert status == 409 and dup["code"] == "backup_already_ready", (status, dup)
            assert dup["backup"]["id"] == backup["id"], dup
            print("OK duplicado 409 backup_already_ready")

            # Descarga como la APK: streaming + SHA-256/tamaño verificados.
            assert request("GET", f"/api/backups/{backup['id']}/download", auth=False, raw=True)[0] == 401
            status, headers, package = request(
                "GET", f"/api/backups/{backup['id']}/download", raw=True)
            assert status == 200, status
            assert headers.get("X-Backup-SHA256") == backup["sha256"], headers
            assert int(headers.get("X-Backup-Size")) == backup["size"] == len(package)
            assert hashlib.sha256(package).hexdigest() == backup["sha256"]
            package_path = tmp_path / backup["filename"]
            package_path.write_bytes(package)
            (tmp_path / f"{backup['filename']}.sha256").write_text(
                f"{backup['sha256']}  {backup['filename']}\n", encoding="utf-8")
            print("OK descarga verificada por tamaño y SHA-256")

            # Restauración realista del paquete descargado a destino temporal.
            dest = tmp_path / "restored"
            result = subprocess.run(
                [sys.executable, str(restore_py), str(package_path), "--dest", str(dest)],
                capture_output=True, text=True, timeout=60)
            assert result.returncode == 0, result.stdout + result.stderr
            conn = sqlite3.connect(dest / "catalog.sqlite3")
            conn.row_factory = sqlite3.Row
            rows = conn.execute(
                "SELECT name, sha256, object_path FROM files WHERE deleted_at IS NULL"
            ).fetchall()
            conn.close()
            assert {r["name"] for r in rows} == {f["name"] for f in files}, rows
            for row in rows:
                obj = Path(row["object_path"])
                assert str(obj).startswith(str(dest)), obj
                assert hashlib.sha256(obj.read_bytes()).hexdigest() == row["sha256"]
            print("OK restauración temporal: catálogo y objetos íntegros")

            # Confirmación explícita e idempotente; solo entonces baja unbacked.
            status, _, confirmed = request("POST", f"/api/backups/{backup['id']}/confirm", b"")
            assert status == 200 and confirmed["confirmed"], (status, confirmed)
            status, _, again = request("POST", f"/api/backups/{backup['id']}/confirm", b"")
            assert again["already_confirmed"], again
            assert again["confirmed_at"] == confirmed["confirmed_at"], (confirmed, again)
            status, _, stats = request("GET", "/api/stats")
            assert stats["unbacked_bytes"] == 0, stats
            assert stats["last_confirmed_backup_at"] == confirmed["confirmed_at"], stats
            status, _, listed = request("GET", "/api/backups")
            assert listed["backups"][0]["status"] == "confirmed", listed
            print("OK confirmación explícita idempotente")

            # Sin pendientes no se crea paquete vacío engañoso.
            status, _, empty = request("POST", "/api/backups", b"")
            assert status == 409 and empty["code"] == "no_unbacked_files", (status, empty)
            print("OK sin pendientes 409 no_unbacked_files")

            print("\nTodas las pruebas de copias han pasado.")
            return 0
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()


if __name__ == "__main__":
    raise SystemExit(main())
