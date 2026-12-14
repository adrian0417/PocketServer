"""1.17.0 pipeline: keep-alive, hash incremental, derivados sin lock."""
from __future__ import annotations

import hashlib
import http.client
import io
import json
import sys
import threading
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_server import TempDrive  # noqa: E402


def jpeg_bytes(w=1600, h=1200, color=(40, 120, 200)):
    from PIL import Image
    img = Image.new("RGB", (w, h), color)
    buf = io.BytesIO()
    img.save(buf, "JPEG", quality=88)
    return buf.getvalue()


class PipelinePerfTests(unittest.TestCase):
    def test_health_version_and_keepalive_same_connection(self):
        with TempDrive() as d:
            conn = http.client.HTTPConnection("127.0.0.1", d.port, timeout=5)
            try:
                conn.request("GET", "/health")
                resp = conn.getresponse()
                body = json.loads(resp.read())
                self.assertEqual(resp.status, 200)
                self.assertEqual(body["version"], "1.34.0")
                self.assertEqual(resp.version, 11)  # HTTP/1.1
                self.assertFalse(resp.will_close)
                # Segunda petición por la MISMA conexión (keep-alive).
                conn.request(
                    "GET", "/api/stats",
                    headers={"Authorization": "Bearer test-token"})
                resp2 = conn.getresponse()
                stats = json.loads(resp2.read())
                self.assertEqual(resp2.status, 200, stats)
                self.assertFalse(resp2.will_close)
                # Sin credencial: 401 y la conexión sigue usable.
                conn.request("GET", "/api/stats")
                resp3 = conn.getresponse()
                resp3.read()
                self.assertEqual(resp3.status, 401)
            finally:
                conn.close()

    def test_incremental_hash_complete_and_fallback_after_restart_state(self):
        with TempDrive() as d:
            content = b"a" * 300_000 + b"b" * 200_000
            sha = hashlib.sha256(content).hexdigest()
            status, init = d.request("POST", "/api/uploads", {
                "name": "grande.bin", "folder": "X",
                "mime": "application/octet-stream",
                "size": len(content), "sha256": sha})
            self.assertEqual(status, 201, init)
            uid = init["upload_id"]
            off = 0
            for chunk in (content[:200_000], content[200_000:]):
                status, patched = d.request(
                    "PATCH", f"/api/uploads/{uid}", raw=chunk,
                    headers={"Upload-Offset": str(off)})
                self.assertEqual(status, 200, patched)
                off = patched["offset"]
            uploads = d.server.drive_app.uploads
            # Hash incremental cubre todo: complete no rehashea.
            self.assertEqual(
                uploads._incremental_sha(uid, len(content)), sha)
            status, done = d.request(
                "POST", f"/api/uploads/{uid}/complete", raw=b"")
            self.assertEqual(status, 201, done)
            self.assertEqual(done["file"]["sha256"], sha)
            self.assertIsNone(uploads._incremental_sha(uid, len(content)))

            # Subida en curso sin estado incremental (reinicio del
            # servidor): complete cae al rehash de disco y funciona.
            content2 = b"c" * 123_456
            sha2 = hashlib.sha256(content2).hexdigest()
            status, init2 = d.request("POST", "/api/uploads", {
                "name": "otra.bin", "folder": "X",
                "mime": "application/octet-stream",
                "size": len(content2), "sha256": sha2})
            uid2 = init2["upload_id"]
            d.request("PATCH", f"/api/uploads/{uid2}", raw=content2,
                      headers={"Upload-Offset": "0"})
            uploads._forget_hash(uid2)  # simula reinicio
            status, done2 = d.request(
                "POST", f"/api/uploads/{uid2}/complete", raw=b"")
            self.assertEqual(status, 201, done2)
            self.assertEqual(done2["file"]["sha256"], sha2)

            # Hash incorrecto sigue rechazándose (422) con incremental.
            bad = b"d" * 1000
            status, init3 = d.request("POST", "/api/uploads", {
                "name": "mala.bin", "folder": "X",
                "mime": "application/octet-stream",
                "size": len(bad), "sha256": "0" * 64})
            uid3 = init3["upload_id"]
            d.request("PATCH", f"/api/uploads/{uid3}", raw=bad,
                      headers={"Upload-Offset": "0"})
            status, err = d.request(
                "POST", f"/api/uploads/{uid3}/complete", raw=b"")
            self.assertEqual(status, 422, err)

    def test_derivatives_outside_mutation_lock_and_queue_stats(self):
        with TempDrive() as d:
            storage = d.server.drive_app.stats.storage
            content = jpeg_bytes()
            record, _ = d.upload(
                name="foto.jpg", content=content, mime="image/jpeg")
            # La cola acotada procesa y marca derivados sin que el
            # init siguiente espere: encolar varias veces coalesce.
            for _ in range(5):
                storage.process_derivatives_async(record["id"])
            deadline = time.time() + 30
            thumb = None
            while time.time() < deadline:
                status, listing = d.request("GET", "/api/files?limit=10")
                items = listing.get("files") or listing.get("items") or []
                if items and items[0].get("has_thumbnail") and \
                        items[0].get("has_preview"):
                    thumb = items[0]
                    break
                time.sleep(0.2)
            self.assertIsNotNone(thumb, "derivados no generados")
            stats = storage.derivative_queue_stats()
            self.assertEqual(stats["workers"], 1)
            self.assertGreaterEqual(stats["processed"], 1)
            self.assertEqual(stats["pending"], 0)

            # Con mutation_lock retenido por otro hilo, generar el
            # derivado de OTRO archivo no debe bloquearse en el
            # trabajo Pillow: solo la publicación espera. Se verifica
            # que process_derivatives avanza hasta publicar (el hilo
            # sigue vivo esperando el lock, no muerto ni terminado
            # con error) y al soltar el lock completa.
            content2 = jpeg_bytes(color=(200, 40, 40))
            record2, _ = d.upload(
                name="foto2.jpg", content=content2, mime="image/jpeg")
            # Borrar derivados generados para forzar regeneración.
            with d.server.drive_app.db.connect() as conn:
                conn.execute(
                    "UPDATE files SET thumb_path=NULL, preview_path=NULL "
                    "WHERE id=?", (record2["id"],))
            thumb_path, preview_path = storage.derivative_paths(
                record2["sha256"])
            thumb_path.unlink(missing_ok=True)
            preview_path.unlink(missing_ok=True)
            storage.mutation_lock.acquire()
            worker = threading.Thread(
                target=storage.process_derivatives,
                args=(record2["id"],), daemon=True)
            try:
                worker.start()
                worker.join(timeout=10)
                # Sigue esperando solo la publicación bajo lock.
                self.assertTrue(worker.is_alive())
            finally:
                storage.mutation_lock.release()
            worker.join(timeout=30)
            self.assertFalse(worker.is_alive())
            self.assertTrue(thumb_path.exists())
            self.assertTrue(preview_path.exists())

    def test_diagnostics_pipeline_and_request_bytes(self):
        with TempDrive() as d:
            self.assertEqual(
                d.request("GET", "/api/diagnostics", auth=False)[0], 401)
            d.upload()
            status, diag = d.request("GET", "/api/diagnostics")
            self.assertEqual(status, 200, diag)
            self.assertEqual(diag["server_version"], "1.34.0")
            pipeline = diag["pipeline"]
            self.assertTrue(pipeline["http_keep_alive"])
            self.assertIn("derivatives", pipeline)
            self.assertIn("incremental_hash_uploads", pipeline)
            self.assertEqual(pipeline["max_chunk_bytes"], 8 * 1024 * 1024)
            self.assertGreater(diag["metrics"]["request_bytes"], 0)
            blob = str(diag)
            self.assertNotIn("test-token", blob)

    def test_parallel_uploads_two_files(self):
        with TempDrive() as d:
            results = {}

            def work(i):
                content = (f"contenido-{i}-".encode()) * 20_000
                record, dedup = d.upload(
                    name=f"par-{i}.bin", content=content,
                    mime="application/octet-stream")
                results[i] = (record["sha256"], dedup)

            threads = [threading.Thread(target=work, args=(i,))
                       for i in range(2)]
            for t in threads:
                t.start()
            for t in threads:
                t.join(timeout=30)
            self.assertEqual(len(results), 2)
            for i, (sha, dedup) in results.items():
                expected = hashlib.sha256(
                    (f"contenido-{i}-".encode()) * 20_000).hexdigest()
                self.assertEqual(sha, expected)
                self.assertFalse(dedup)


if __name__ == "__main__":
    unittest.main()
