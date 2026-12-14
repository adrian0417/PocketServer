#!/usr/bin/env python3
"""Integración bloque E (1.33.0): fiabilidad/publicación local.

Temporal, sin datos reales: 2 nodos clúster, copia externa guiada
(crear→descargar verificado→confirmar con evidencia), ensayo de
restauración, restauración real a destino temporal con
restore_backup.py, arranque sobre lo restaurado, migración un
nodo verificada y estado de publicación (sin remoto, licencia
pendiente). Uso: python3 tools/block_e_integration_test.py
"""
from __future__ import annotations

import hashlib
import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from cluster_integration_test import ProcNode, free_port  # noqa: E402

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
from redmi_drive import __version__ as SERVER_VERSION  # noqa: E402


def main() -> int:
    steps = []
    with tempfile.TemporaryDirectory() as tmp:
        base = Path(tmp)
        a = ProcNode("nodo-a", base)
        b = ProcNode("nodo-b", base)
        restored = None
        try:
            content = b"bloque E temporal " * 100
            uploaded = a.upload(content)
            status, join = b.request("POST", "/api/cluster/join-code", {})
            assert status == 200, join
            status, payload = a.request(
                "POST", "/api/cluster/nodes/add",
                {"qr_text": join["qr_text"]})
            assert status == 200 and payload["added"], payload
            a.request("POST", "/api/cluster/settings",
                      {"replica_factor": 2})
            a.request("POST", "/api/cluster/sync-now", {})
            a.request("POST", "/api/cluster/repair", {})
            status, body = b.request(
                "GET", f"/api/files/{uploaded['id']}/download")
            assert body == content
            steps.append("clúster 2 nodos: lectura replicada en B")

            # Publicación local + 401.
            assert a.request("GET", "/api/reliability",
                             auth=False)[0] == 401
            status, rel = a.request("GET", "/api/reliability")
            assert status == 200, rel
            pub = rel["publication"]
            assert pub["remote"] is None
            assert pub["license"]["recommended"] == "Apache-2.0"
            assert pub["license"]["imposed"] is True
            assert pub["license"]["spdx"] == "Apache-2.0"
            assert pub["release_signing"]["secret_in_repo"] is False
            steps.append("publicación local: sin remoto, licencia "
                         "pendiente, firma sin secretos")

            # Copia externa guiada sin forzar.
            status, pkg = a.request("POST", "/api/backups", {})
            assert status == 201, pkg
            pkg = pkg.get("backup", pkg)
            status, raw = a.request(
                "GET", f"/api/backups/{pkg['id']}/download")
            assert status == 200 and isinstance(raw, bytes)
            assert hashlib.sha256(raw).hexdigest() == pkg["sha256"]
            assert len(raw) == pkg["size"]
            package = base / "externo.tar.gz"
            package.write_bytes(raw)
            status, rehearsal = a.request(
                "POST", f"/api/backups/{pkg['id']}/restore-rehearsal",
                {})
            assert status == 200 and rehearsal["verified"], rehearsal
            steps.append("ensayo de restauración temporal verificado")
            status, confirmed = a.request(
                "POST", f"/api/backups/{pkg['id']}/confirm",
                {"evidence": {
                    "type": "verified_download",
                    "sha256": pkg["sha256"], "size": pkg["size"],
                    "external_copy_ack": True,
                    "destination_label": "temporal bloque E"}})
            assert status == 200, confirmed
            steps.append("copia externa confirmada con evidencia")

            # Migración un nodo verificada (sin secretos).
            status, manifest = a.request(
                "GET", "/api/reliability/migration/export")
            assert status == 200, manifest
            status, verified = a.request(
                "POST", "/api/reliability/migration/import/verify",
                manifest)
            assert status == 200 and (
                verified.get("verified") or verified.get("ok")
                or verified.get("valid")), verified
            steps.append("migración un nodo: manifiesto verificado")

            # Restauración real a destino temporal + arranque.
            dest = base / "restaurado"
            out = subprocess.run(
                [sys.executable, str(ROOT / "tools/restore_backup.py"),
                 str(package), "--verify-only"],
                capture_output=True, text=True, timeout=120)
            assert out.returncode == 0, out.stderr
            out = subprocess.run(
                [sys.executable, str(ROOT / "tools/restore_backup.py"),
                 str(package), "--dest", str(dest)],
                capture_output=True, text=True, timeout=120)
            assert out.returncode == 0, out.stderr
            port = free_port()
            env = dict(os.environ)
            env.update({
                "DRIVE_DATA_DIR": str(dest), "DRIVE_HOST": "127.0.0.1",
                "DRIVE_PORT": str(port), "DRIVE_TOKEN": "master-r",
                "DRIVE_DISCOVERY_UDP_PORT": "0",
                "PYTHONPATH": str(ROOT)})
            restored = subprocess.Popen(
                [sys.executable, str(ROOT / "server.py")], env=env,
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            deadline = time.time() + 20
            health = None
            while time.time() < deadline:
                try:
                    with urllib.request.urlopen(
                            f"http://127.0.0.1:{port}/health",
                            timeout=5) as resp:
                        health = json.loads(resp.read())
                    break
                except Exception:
                    time.sleep(0.2)
            assert health and health["version"] == SERVER_VERSION, health
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}/api/stats",
                headers={"Authorization": "Bearer master-r"})
            with urllib.request.urlopen(req, timeout=10) as resp:
                stats = json.loads(resp.read())
            assert stats["files"] >= 1, stats
            steps.append("restauración un nodo: arranca y catálogo "
                         f"con {stats['files']} archivo(s)")
        finally:
            if restored and restored.poll() is None:
                restored.terminate()
            a.stop()
            b.stop()
    for step in steps:
        print(f"OK {step}")
    print("block_e_integration_test: OK (temporal, 2 nodos + "
          "restaurado)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
