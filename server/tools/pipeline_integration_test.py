#!/usr/bin/env python3
"""Integración temporal v1.22.0/1.17.0: pipeline + álbum destino cliente.

Contra servidor temporal con datos propios: keep-alive HTTP/1.1 en una
conexión, 2 subidas en paralelo con chunk 8 MiB, hash incremental,
dedup, añadir a álbum tras upload/dedup (idempotente), álbum borrado
404 terminal y diagnóstico pipeline sin secretos.
Uso: python3 tools/pipeline_integration_test.py [ruta/server.py]
"""
import hashlib
import http.client
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

TOKEN = "token-temporal-integracion"
PORT = 18237


class Client:
    def __init__(self):
        self.conn = http.client.HTTPConnection("127.0.0.1", PORT, timeout=30)

    def request(self, method, path, body=None, headers=None, auth=True):
        hdrs = dict(headers or {})
        if auth:
            hdrs["Authorization"] = f"Bearer {TOKEN}"
        if isinstance(body, dict):
            body = json.dumps(body).encode()
            hdrs["Content-Type"] = "application/json"
        self.conn.request(method, path, body=body, headers=hdrs)
        resp = self.conn.getresponse()
        data = resp.read()
        return resp.status, resp, json.loads(data or b"{}")

    def upload(self, name, payload, folder="Pictures/Camera"):
        sha = hashlib.sha256(payload).hexdigest()
        status, _, init = self.request("POST", "/api/uploads", {
            "name": name, "folder": folder, "mime": "image/jpeg",
            "size": len(payload), "sha256": sha})
        assert status == 201, (status, init)
        if init.get("deduplicated"):
            return init["file"], True
        uid = init["upload_id"]
        off = 0
        while off < len(payload):
            part = payload[off:off + 8 * 1024 * 1024]
            status, _, patched = self.request(
                "PATCH", f"/api/uploads/{uid}", part,
                {"Upload-Offset": str(off),
                 "Content-Type": "application/octet-stream"})
            assert status == 200, (status, patched)
            off = patched["offset"]
        status, _, done = self.request(
            "POST", f"/api/uploads/{uid}/complete", b"")
        assert status == 201, (status, done)
        return done["file"], False


def main() -> int:
    server_py = Path(sys.argv[1] if len(sys.argv) > 1 else
                     "~/workspace/projects/redmi-drive-server/server.py"
                     ).expanduser()
    assert server_py.exists(), server_py
    with tempfile.TemporaryDirectory() as tmp:
        env = dict(os.environ,
                   DRIVE_DATA_DIR=str(Path(tmp) / "data"),
                   DRIVE_HOST="127.0.0.1", DRIVE_PORT=str(PORT),
                   DRIVE_TOKEN=TOKEN, DRIVE_DISCOVERY_UDP_PORT="0",
                   DRIVE_QUOTA_BYTES=str(1024 ** 3))
        proc = subprocess.Popen(
            [sys.executable, str(server_py)], env=env,
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            client = Client()
            health = {}
            for _ in range(100):
                try:
                    status, resp, health = client.request(
                        "GET", "/health", auth=False)
                    if status == 200:
                        break
                except Exception:
                    client = Client()
                    time.sleep(0.1)
            assert health["version"] == "1.17.0", health
            assert resp.version == 11 and not resp.will_close
            print("OK health 1.17.0 HTTP/1.1 keep-alive")

            # Álbum destino (solo cliente): crear, subir, añadir.
            status, _, created = client.request(
                "POST", "/api/albums", {"name": "Viaje prueba"})
            assert status in (200, 201), (status, created)
            album = created.get("album") or created
            album_id = album["id"]

            payload = b"\xff\xd8\xff" + b"foto-viaje" * 5000
            record, dedup = client.upload("viaje.jpg", payload)
            assert not dedup
            for _ in range(2):  # idempotente
                status, _, added = client.request(
                    "POST", f"/api/albums/{album_id}/files",
                    {"file_ids": [record["id"]]})
                assert status == 200, (status, added)
            status, _, listing = client.request(
                "GET", f"/api/albums/{album_id}/files")
            items = listing.get("files") or listing.get("items") or []
            assert [i["id"] for i in items] == [record["id"]], listing
            print("OK subir + añadir a álbum idempotente")

            # Dedup: mismo contenido a otra carpeta, añadir también.
            record2, dedup2 = client.upload(
                "viaje-copia.jpg", payload, folder="Otra")
            assert dedup2
            status, _, _ = client.request(
                "POST", f"/api/albums/{album_id}/files",
                {"file_ids": [record2["id"]]})
            assert status == 200
            print("OK dedup + añadir a álbum")

            # 2 subidas en paralelo, conexiones keep-alive propias.
            results = {}

            def work(i):
                c = Client()
                data = (f"paralelo-{i}-".encode()) * 30000
                rec, _ = c.upload(f"par-{i}.jpg", data)
                results[i] = rec["sha256"]
                c.conn.close()

            threads = [threading.Thread(target=work, args=(i,))
                       for i in range(2)]
            for t in threads:
                t.start()
            for t in threads:
                t.join(timeout=60)
            assert len(results) == 2, results
            print("OK 2 subidas en paralelo")

            # Álbum borrado: añadir da 404 (cliente: DONE con aviso).
            status, _, _ = client.request(
                "DELETE", f"/api/albums/{album_id}")
            assert status == 200, status
            status, _, err = client.request(
                "POST", f"/api/albums/{album_id}/files",
                {"file_ids": [record["id"]]})
            assert status == 404, (status, err)
            print("OK álbum borrado -> 404 terminal")

            status, _, diag = client.request("GET", "/api/diagnostics")
            assert status == 200, diag
            assert diag["pipeline"]["http_keep_alive"] is True
            assert TOKEN not in json.dumps(diag)
            status, _, _ = client.request(
                "GET", "/api/diagnostics", auth=False)
            assert status == 401
            print("OK diagnóstico pipeline sin secretos, 401 sin auth")
            client.conn.close()
            print("\nIntegración pipeline/álbum OK.")
            return 0
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()


if __name__ == "__main__":
    raise SystemExit(main())
