from __future__ import annotations

import hashlib
import io
import json
import shutil
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path

from redmi_drive.app import create_server
from redmi_drive.config import Config
from redmi_drive.services.compute import (backoff_seconds, choose_node,
                                         dedupe_key, in_schedule,
                                         policy_reasons)

SETTINGS = {
    "enabled": True, "min_battery_percent": 20,
    "heavy_min_battery_percent": 30, "require_charging": False,
    "heavy_requires_charging": False, "max_temperature_c": 48,
    "wifi_only": False, "schedule_start_hour": 0,
    "schedule_end_hour": 24,
}


def jpeg_bytes(width=64, height=48, color=(200, 80, 40)):
    from PIL import Image
    buffer = io.BytesIO()
    Image.new("RGB", (width, height), color).save(buffer, "JPEG")
    return buffer.getvalue()


class Node:
    """Nodo temporal real con worker manual (poll=0)."""

    def __init__(self, name, labels_command=None):
        self.name = name
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.config = Config(
            root=Path(__file__).resolve().parent.parent,
            data_dir=root / "data", host="127.0.0.1", port=0,
            token=f"master-{name}", quota_bytes=10**9,
            backup_threshold_bytes=10**9, discovery_udp_port=0,
            cluster_sync_seconds=0, cluster_node_name=name,
            compute_poll_seconds=0,
            labels_command=labels_command or [])
        self.server = create_server(self.config)
        self.port = self.server.server_address[1]
        self.url = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(target=self.server.serve_forever,
                                       daemon=True)
        self.thread.start()
        self.running = True

    @property
    def app(self):
        return self.server.drive_app

    def stop(self):
        if self.running:
            self.server.shutdown()
            self.server.server_close()
            self.running = False

    def cleanup(self):
        try:
            self.app.runtime.shutdown()
        except Exception:
            pass
        self.stop()
        self.tmp.cleanup()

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
            "name": name, "folder": "Pictures/Camera", "mime": mime,
            "size": len(content), "sha256": sha})
        assert status == 201, init
        if init.get("deduplicated"):
            return init["file"]
        upload_id = init["upload_id"]
        status, _ = self.request("PATCH", f"/api/uploads/{upload_id}",
                                 raw=content,
                                 headers={"Upload-Offset": "0"})
        assert status == 200
        status, done = self.request(
            "POST", f"/api/uploads/{upload_id}/complete", raw=b"")
        assert status == 201, done
        return done["file"]

    def join_code(self):
        status, payload = self.request("POST", "/api/cluster/join-code", {})
        assert status == 200, payload
        return payload["qr_text"]


class SchedulerLogicTests(unittest.TestCase):
    def test_schedule_windows(self):
        self.assertTrue(in_schedule(3, 0, 24))
        self.assertTrue(in_schedule(23, 22, 7))
        self.assertTrue(in_schedule(6, 22, 7))
        self.assertFalse(in_schedule(12, 22, 7))
        self.assertTrue(in_schedule(9, 9, 17))
        self.assertFalse(in_schedule(17, 9, 17))

    def test_policy_battery_temp_wifi_charging(self):
        node = {"online": True, "capabilities": {"pillow": True},
                "battery_percent": 15, "battery_charging": False,
                "temperature_c": 52, "network_type": "metered"}
        settings = {**SETTINGS, "wifi_only": True,
                    "require_charging": True}
        reasons = policy_reasons(node, settings, "thumbnail", 12)
        self.assertTrue(any("batería" in r for r in reasons))
        self.assertTrue(any("temperatura" in r for r in reasons))
        self.assertTrue(any("Wi-Fi" in r for r in reasons))
        self.assertTrue(any("cargando" in r for r in reasons))
        # Cargando y fresco: la batería baja no bloquea.
        ok = {**node, "battery_charging": True, "temperature_c": 35,
              "network_type": "wifi"}
        self.assertEqual(policy_reasons(ok, settings, "thumbnail", 12),
                         [])
        # Sin dato de batería (null honesto) no se inventa bloqueo.
        unknown = {**ok, "battery_percent": None,
                   "battery_charging": None}
        self.assertEqual(
            policy_reasons(unknown, settings, "thumbnail", 12), [])

    def test_policy_capability_and_heavy(self):
        node = {"online": True, "capabilities": {"pillow": True},
                "battery_percent": 25, "battery_charging": False,
                "temperature_c": 30, "network_type": "wifi"}
        self.assertTrue(any("capacidad" in r for r in policy_reasons(
            node, SETTINGS, "ocr", 12)))
        # Pesado exige 30%: con 25% bloquea aunque ligero pase.
        heavy = {**node, "capabilities": {"ffmpeg": True}}
        self.assertTrue(policy_reasons(heavy, SETTINGS, "transcode", 12))
        self.assertEqual(policy_reasons(
            {**node, "battery_percent": 80}, SETTINGS, "thumbnail", 12),
            [])

    def test_choose_node_affinity_and_capacity(self):
        nodes = [
            {"node_id": "a", "name": "A", "online": True,
             "profile": "low", "load_score": 0.2,
             "free_bytes": 10 * 1024**3,
             "compute": {"capabilities": {"pillow": True},
                         "cpu_count": 4, "running": 0}},
            {"node_id": "b", "name": "B", "online": True,
             "profile": "high", "load_score": 0.1,
             "free_bytes": 50 * 1024**3,
             "compute": {"capabilities": {"pillow": True},
                         "cpu_count": 8, "running": 0}},
        ]
        plan = choose_node({"id": "j", "kind": "thumbnail",
                            "affinity_node_id": None},
                           nodes, SETTINGS, 12)
        self.assertEqual(plan["chosen_node_id"], "b")
        plan = choose_node({"id": "j", "kind": "thumbnail",
                            "affinity_node_id": "a"},
                           nodes, SETTINGS, 12)
        self.assertEqual(plan["chosen_node_id"], "a")

    def test_backoff_and_dedupe(self):
        self.assertLess(backoff_seconds(1, "x"), backoff_seconds(3, "x"))
        self.assertLessEqual(backoff_seconds(20, "x"), 3630)
        self.assertEqual(dedupe_key("ocr", "a" * 64, {}),
                         dedupe_key("ocr", "a" * 64, {}))
        self.assertNotEqual(dedupe_key("ocr", "a" * 64, {}),
                            dedupe_key("ocr", "a" * 64, {"lang": "spa"}))


class ComputeSingleNodeTests(unittest.TestCase):
    def setUp(self):
        self.node = Node("solo")

    def tearDown(self):
        self.node.cleanup()

    def test_enqueue_idempotent_and_execute_image_jobs(self):
        file_row = self.node.upload("foto.jpg", jpeg_bytes(),
                                    "image/jpeg")
        # Auto-encolado tras subida: thumbnail + duplicates.
        status, payload = self.node.request("GET", "/api/cluster/jobs")
        self.assertEqual(status, 200)
        kinds = {j["kind"] for j in payload["jobs"]}
        self.assertTrue({"thumbnail", "duplicates"} <= kinds)
        # Re-encolar lo mismo no duplica (idempotencia).
        status, again = self.node.request("POST", "/api/cluster/jobs", {
            "kind": "thumbnail", "file_id": file_row["id"]})
        self.assertEqual(again["created"], 0)
        self.assertEqual(again["existing"], 1)
        # Integridad + ejecución real de todo lo encolado.
        self.node.request("POST", "/api/cluster/jobs", {
            "kind": "integrity", "file_id": file_row["id"]})
        status, run = self.node.request(
            "POST", "/api/cluster/jobs/run-once", {"max_jobs": 10})
        self.assertEqual(status, 200, run)
        self.assertEqual(run["failed"], 0, run)
        self.assertGreaterEqual(run["done"], 3)
        status, payload = self.node.request(
            "GET", "/api/cluster/jobs?status=done")
        results = {j["kind"]: j["result"] for j in payload["jobs"]}
        self.assertTrue(results["integrity"]["ok"])
        self.assertIn("phash", results["duplicates"])
        self.assertGreater(results["thumbnail"]["thumb_bytes"], 0)
        # Miniatura servible y análisis con phash.
        status, body = self.node.request(
            "GET", f"/api/files/{file_row['id']}/thumbnail")
        self.assertEqual(status, 200)
        self.assertGreater(len(body), 0)

    def test_unauthorized_and_admin_settings(self):
        status, _ = self.node.request("GET", "/api/cluster/compute",
                                      auth=False)
        self.assertEqual(status, 401)
        status, _ = self.node.request("GET", "/api/cluster/jobs",
                                      auth=False)
        self.assertEqual(status, 401)
        status, payload = self.node.request(
            "POST", "/api/cluster/compute/settings",
            {"min_battery_percent": 35, "wifi_only": True})
        self.assertEqual(status, 200, payload)
        self.assertEqual(payload["settings"]["min_battery_percent"], 35)
        self.assertTrue(payload["settings"]["wifi_only"])
        status, payload = self.node.request(
            "POST", "/api/cluster/compute/settings",
            {"min_battery_percent": 500})
        self.assertEqual(status, 400)

    def test_schedule_blocks_execution(self):
        file_row = self.node.upload("foto.jpg", jpeg_bytes(),
                                    "image/jpeg")
        hour = time.localtime().tm_hour
        # Ventana que excluye la hora actual.
        start = (hour + 2) % 24
        end = (hour + 3) % 24 or 24
        self.node.request("POST", "/api/cluster/compute/settings", {
            "schedule_start_hour": start, "schedule_end_hour": end})
        status, run = self.node.request(
            "POST", "/api/cluster/jobs/run-once", {"max_jobs": 5})
        self.assertEqual(run["claimed"], 0)
        status, plan = self.node.request(
            "GET", "/api/cluster/compute/plan")
        reasons = [r for a in plan["assignments"]
                   for c in a["candidates"] for r in c["reasons"]]
        self.assertTrue(any("horario" in r for r in reasons))

    def test_ocr_without_tesseract_stays_queued(self):
        if shutil.which("tesseract"):
            self.skipTest("tesseract presente en esta máquina")
        file_row = self.node.upload("foto.jpg", jpeg_bytes(),
                                    "image/jpeg")
        self.node.request("POST", "/api/cluster/jobs", {
            "kind": "ocr", "file_id": file_row["id"]})
        status, run = self.node.request(
            "POST", "/api/cluster/jobs/run-once", {"max_jobs": 10})
        status, payload = self.node.request(
            "GET", "/api/cluster/jobs?kind=ocr")
        self.assertEqual(payload["jobs"][0]["status"], "queued")
        status, compute = self.node.request("GET", "/api/cluster/compute")
        self.assertFalse(
            compute["nodes"][0]["compute"]["capabilities"]["tesseract"])

    def test_lease_expiry_requeue_and_fencing(self):
        compute = self.node.app.compute
        file_row = self.node.upload("foto.jpg", jpeg_bytes(),
                                    "image/jpeg")
        job, _ = compute.enqueue_one("integrity",
                                     file_id=file_row["id"])
        claimed = compute._claim_next(compute.settings())
        # Puede reclamar otro auto-encolado antes; busca el nuestro.
        while claimed is not None and claimed["id"] != job["id"]:
            compute._commit(claimed, {"ok": True})
            claimed = compute._claim_next(compute.settings())
        self.assertIsNotNone(claimed)
        token = claimed["lease_token"]
        # Caducidad del lease -> reencolado con backoff.
        with compute.db.connect() as conn:
            conn.execute(
                "UPDATE cluster_jobs SET lease_expires_at=? WHERE id=?",
                (compute._now() - 10, job["id"]))
        self.assertEqual(compute._requeue_expired(), 1)
        fresh = compute.get_job(job["id"])
        self.assertEqual(fresh["status"], "queued")
        # El ejecutor zombi con token viejo no puede commitear.
        zombie = {**claimed, "lease_token": token}
        self.assertFalse(compute._commit(zombie, {"ok": True}))
        self.assertEqual(compute.get_job(job["id"])["status"], "queued")

    def test_retry_after_failure_and_cancel(self):
        compute = self.node.app.compute
        job, _ = compute.enqueue_one(
            "integrity", sha256="f" * 64, params={"probe": 1})
        # Sin archivo en catálogo: integridad de objeto ausente
        # completa con present=False (no es fallo del trabajo).
        run = compute.run_once(5)
        self.assertGreaterEqual(run["done"], 1)
        cancelled = compute.cancel_job(job["id"])
        self.assertFalse(cancelled["cancelled"])  # ya done
        retried = compute.retry_job(job["id"])
        self.assertEqual(retried["job"]["status"], "queued")
        cancelled = compute.cancel_job(job["id"])
        self.assertTrue(cancelled["cancelled"])


class ComputeLabelsAndCorruptTests(unittest.TestCase):
    def test_labels_external_command(self):
        script_dir = tempfile.TemporaryDirectory()
        script = Path(script_dir.name) / "labeler.py"
        script.write_text(
            "import json,sys; print(json.dumps("
            "[{'label':'playa','confidence':0.9},"
            "{'label':'cielo','confidence':0.8}]))")
        node = Node("labels", labels_command=[
            __import__("sys").executable, str(script)])
        try:
            file_row = node.upload("foto.jpg", jpeg_bytes(),
                                   "image/jpeg")
            node.request("POST", "/api/cluster/jobs", {
                "kind": "labels", "file_id": file_row["id"]})
            status, run = node.request(
                "POST", "/api/cluster/jobs/run-once", {"max_jobs": 10})
            self.assertEqual(run["failed"], 0, run)
            status, analysis = node.request(
                "GET", f"/api/files/{file_row['id']}/analysis")
            labels = {entry["label"]
                      for entry in analysis["auto_labels"]}
            self.assertEqual(labels, {"playa", "cielo"})
        finally:
            node.cleanup()
            script_dir.cleanup()

    def test_integrity_detects_corruption_without_deleting(self):
        node = Node("corrupt")
        try:
            content = b"contenido integro" * 10
            file_row = node.upload("doc.txt", content, "text/plain")
            compute = node.app.compute
            path = compute.storage.object_path_for(file_row["sha256"])
            original = path.read_bytes()
            path.write_bytes(b"X" * len(original))
            job, _ = compute.enqueue_one(
                "integrity", file_id=file_row["id"], force=True)
            run = compute.run_once(3)
            done = [r for r in run["results"]
                     if r["kind"] == "integrity"]
            self.assertTrue(done)
            self.assertFalse(done[0]["result"]["ok"])
            self.assertTrue(path.is_file())  # nunca se borra
            with compute.db.connect() as conn:
                row = conn.execute(
                    "SELECT status FROM cluster_replicas "
                    "WHERE sha256=? AND node_id=?",
                    (file_row["sha256"], compute.node_id)).fetchone()
            self.assertEqual(row["status"], "corrupt")
        finally:
            node.cleanup()


class ComputeTwoNodeTests(unittest.TestCase):
    def setUp(self):
        self.a = Node("nodo-a")
        self.b = Node("nodo-b")
        status, payload = self.a.request(
            "POST", "/api/cluster/nodes/add",
            {"qr_text": self.b.join_code()})
        assert status == 200 and payload["added"], payload

    def tearDown(self):
        self.a.cleanup()
        self.b.cleanup()

    def test_job_replicates_and_runs_on_other_node(self):
        file_row = self.a.upload("foto.jpg", jpeg_bytes(), "image/jpeg")
        self.a.request("POST", "/api/cluster/sync-now", {})
        # La cola auto-encolada en A se replica a B.
        status, payload = self.b.request("GET", "/api/cluster/jobs")
        self.assertEqual(status, 200)
        self.assertGreaterEqual(len(payload["jobs"]), 2, payload)
        # Afinidad: B espera mientras A (dueño del objeto) vive.
        status, run = self.b.request(
            "POST", "/api/cluster/jobs/run-once", {"max_jobs": 5})
        self.assertEqual(run["claimed"], 0, run)
        # Pasada la ventana de afinidad, B reclama, trae el objeto
        # verificado y genera la miniatura en B.
        compute_b = self.b.app.compute
        with compute_b.db.connect() as conn:
            conn.execute(
                "UPDATE cluster_jobs SET created_at=created_at-1000")
        status, run = self.b.request(
            "POST", "/api/cluster/jobs/run-once", {"max_jobs": 5})
        self.assertGreaterEqual(run["done"], 1, run)
        status, payload = self.b.request(
            "GET", "/api/cluster/jobs?status=done")
        done_kinds = {j["kind"] for j in payload["jobs"]}
        self.assertIn("thumbnail", done_kinds)
        # El resultado vuelve a A por anti-entropía.
        self.a.request("POST", "/api/cluster/sync-now", {})
        status, payload = self.a.request(
            "GET", "/api/cluster/jobs?status=done")
        self.assertTrue(any(j["kind"] == "thumbnail"
                            for j in payload["jobs"]))

    def test_service_placement_migration_and_failover(self):
        a, b = self.a, self.b
        # Notas instalada en A con una nota real.
        status, _ = a.request("POST", "/api/services/notas/install", {})
        self.assertEqual(status, 200)
        status, note = a.request("POST", "/svc/notas/notes",
                                 {"text": "nota del clúster"})
        self.assertIn(status, (200, 201), note)
        # Colocar en B: migra datos verificados y para en A.
        status, cluster = a.request("GET", "/api/cluster")
        node_b = [n for n in cluster["nodes"]
                  if n["name"] == "nodo-b"][0]
        status, placed = a.request(
            "POST", "/api/cluster/services/notas/place",
            {"node_id": node_b["node_id"]})
        self.assertEqual(status, 200, placed)
        self.assertEqual(placed["placed_on"], node_b["node_id"])
        # Invocar desde A enruta a B y ve la nota migrada.
        status, notes = a.request("GET", "/svc/notas/notes")
        self.assertEqual(status, 200, notes)
        texts = [n.get("text") for n in notes.get("notes", [])]
        self.assertIn("nota del clúster", texts)
        # Mutación vía A->B: standby en A se actualiza en segundo plano.
        status, _ = a.request("POST", "/svc/notas/notes",
                              {"text": "segunda nota"})
        self.assertIn(status, (200, 201))
        deadline = time.time() + 10
        standby_ok = False
        while time.time() < deadline:
            snapshot = a.app.runtime.export_data("notas")
            import base64
            raw = base64.b64decode(
                snapshot["files"].get("notes.json", ""))
            if b"segunda nota" in raw:
                standby_ok = True
                break
            time.sleep(0.3)
        self.assertTrue(standby_ok, "standby no replicado")
        # B cae de verdad (HTTP + servicios): failover a A con los
        # datos del standby.
        b.app.runtime.shutdown()
        b.stop()
        status, notes = a.request("GET", "/svc/notas/notes")
        self.assertEqual(status, 200, notes)
        texts = [n.get("text") for n in notes.get("notes", [])]
        self.assertIn("segunda nota", texts)
        status, services = a.request("GET", "/api/cluster/services")
        notas = [s for s in services["services"]
                 if s["id"] == "notas"][0]
        self.assertNotEqual(notas["actual_node_id"],
                            node_b["node_id"])


if __name__ == "__main__":
    unittest.main()
