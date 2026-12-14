from __future__ import annotations

import hashlib
import json
import shutil
import tempfile
import time
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

from redmi_drive.app import create_server
from redmi_drive.config import Config
from redmi_drive.qr import encode as qr_encode
from redmi_drive.qr import render_png, render_svg
from redmi_drive.services.cluster import (load_score, node_weight,
                                         parse_join_qr,
                                         placement_ranking,
                                         vector_compare, vector_merge)


class Node:
    """Nodo NestStore temporal real (socket HTTP en 127.0.0.1)."""

    def __init__(self, name: str, quota_bytes: int = 10**9):
        self.name = name
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.config = Config(
            root=root, data_dir=root / "data", host="127.0.0.1", port=0,
            token=f"master-{name}", quota_bytes=quota_bytes,
            backup_threshold_bytes=10**9, discovery_udp_port=0,
            cluster_sync_seconds=0, cluster_node_name=name)
        self.server = create_server(self.config)
        self.port = self.server.server_address[1]
        self.url = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(target=self.server.serve_forever,
                                       daemon=True)
        self.thread.start()
        self.running = True

    def stop(self):
        if self.running:
            self.server.shutdown()
            self.server.server_close()
            self.running = False

    def restart(self):
        self.server = create_server(self.config)
        self.port = self.server.server_address[1]
        self.url = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(target=self.server.serve_forever,
                                       daemon=True)
        self.thread.start()
        self.running = True

    def cleanup(self):
        self.stop()
        # Hilos de fondo (sync/reparación) pueden escribir un
        # instante tras shutdown: reintenta y no enmascares el
        # resultado del test con un error de limpieza temporal.
        for _ in range(20):
            try:
                self.tmp.cleanup()
                return
            except OSError:
                time.sleep(0.1)
        shutil.rmtree(self.tmp.name, ignore_errors=True)

    def request(self, method, path, payload=None, *, auth=True, raw=None,
                headers=None, token=None):
        data = raw
        hdrs = dict(headers or {})
        if payload is not None:
            data = json.dumps(payload).encode()
            hdrs["Content-Type"] = "application/json"
        if auth:
            hdrs["Authorization"] = f"Bearer {token or f'master-{self.name}'}"
        req = urllib.request.Request(f"{self.url}{path}", data=data,
                                     method=method, headers=hdrs)
        try:
            with urllib.request.urlopen(req, timeout=10) as resp:
                body = resp.read()
                if body and resp.headers.get_content_type() == "application/json":
                    return resp.status, json.loads(body)
                return resp.status, body
        except urllib.error.HTTPError as exc:
            body = exc.read()
            try:
                return exc.code, json.loads(body)
            except Exception:
                return exc.code, body

    def upload(self, name="foto.txt", content=b"hola cluster",
               folder="Pictures/Camera"):
        sha = hashlib.sha256(content).hexdigest()
        status, init = self.request("POST", "/api/uploads", {
            "name": name, "folder": folder, "mime": "text/plain",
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


class ClusterLogicTests(unittest.TestCase):
    def test_vector_compare_merge(self):
        self.assertEqual(vector_compare({"a": 2}, {"a": 1}), "dominates")
        self.assertEqual(vector_compare({"a": 1}, {"a": 2}), "dominated")
        self.assertEqual(vector_compare({"a": 1}, {"a": 1}), "equal")
        self.assertEqual(vector_compare({"a": 2}, {"b": 1}), "concurrent")
        self.assertEqual(vector_merge({"a": 2}, {"a": 1, "b": 3}),
                         {"a": 2, "b": 3})

    def test_placement_weighted_and_stable(self):
        nodes = [
            {"node_id": "a", "free_bytes": 50 * 1024**3,
             "reliability": 1.0},
            {"node_id": "b", "free_bytes": 1 * 1024**3,
             "reliability": 1.0},
            {"node_id": "c", "free_bytes": 50 * 1024**3,
             "reliability": 1.0, "battery_percent": 10,
             "battery_charging": False},
        ]
        firsts = {}
        for i in range(300):
            sha = hashlib.sha256(f"obj-{i}".encode()).hexdigest()
            ranking = placement_ranking(sha, nodes)
            self.assertEqual(sorted(ranking), ["a", "b", "c"])
            # Determinista para el mismo objeto/nodos.
            self.assertEqual(ranking, placement_ranking(sha, nodes))
            firsts[ranking[0]] = firsts.get(ranking[0], 0) + 1
        # El nodo con mucho espacio gana mucho más que el casi lleno
        # y que el de batería baja.
        self.assertGreater(firsts["a"], firsts["b"] * 3)
        self.assertGreater(firsts["a"], firsts["c"] * 2)
        self.assertGreater(node_weight(nodes[0]), node_weight(nodes[1]))

    def test_load_score_and_join_qr_parse(self):
        loaded = {"free_bytes": 1, "total_bytes": 100,
                  "quota_bytes": 100, "objects_bytes": 95,
                  "battery_percent": 10, "battery_charging": False,
                  "temperature_c": 48}
        idle = {"free_bytes": 90, "total_bytes": 100,
                "quota_bytes": 100, "objects_bytes": 5,
                "battery_percent": 100, "battery_charging": True}
        self.assertGreater(load_score(loaded), load_score(idle))
        parsed = parse_join_qr(
            "neststore://join?v=1&node=abc&url=http%3A%2F%2F192.168.1.5"
            "%3A8080&code=xyz")
        self.assertEqual(parsed["url"], "http://192.168.1.5:8080")
        with self.assertRaises(Exception):
            parse_join_qr("https://example.com/no-es-qr")

    def test_qr_image_render(self):
        matrix = qr_encode("neststore://join?v=1&node=abc")
        self.assertGreaterEqual(matrix.size, 21)
        png = render_png("neststore://join?v=1&node=abc")
        self.assertTrue(png.startswith(b"\x89PNG\r\n\x1a\n"))
        svg = render_svg("neststore://join?v=1&node=abc")
        self.assertIn(b"<svg", svg)


class ClusterHttpTests(unittest.TestCase):
    def setUp(self):
        self.nodes = [Node("nodo-a"), Node("nodo-b"), Node("nodo-c")]
        self.a, self.b, self.c = self.nodes

    def tearDown(self):
        for node in self.nodes:
            node.cleanup()

    def join_all(self):
        for node in (self.b, self.c):
            status, payload = self.a.request(
                "POST", "/api/cluster/nodes/add",
                {"qr_text": node.join_code()})
            self.assertEqual(status, 200, payload)
            self.assertTrue(payload["added"])

    def test_single_node_full_function_and_auth(self):
        status, health = self.a.request("GET", "/health", auth=False)
        self.assertEqual(status, 200)
        self.assertIn("cluster_id", health)
        self.assertEqual(health["node_role"], "founder")
        status, _ = self.a.request("GET", "/api/cluster", auth=False)
        self.assertEqual(status, 401)
        status, cluster = self.a.request("GET", "/api/cluster")
        self.assertEqual(status, 200)
        self.assertTrue(cluster["single_node"])
        self.assertEqual(cluster["replica_factor"], 1)
        # QR imagen del servidor (admin) y 401 sin auth.
        status, body = self.a.request("GET", "/api/cluster/join-qr.png")
        self.assertEqual(status, 200)
        self.assertTrue(body.startswith(b"\x89PNG"))
        status, _ = self.a.request("GET", "/api/cluster/join-qr.png",
                                   auth=False)
        self.assertEqual(status, 401)
        # Peer sin firma HMAC: 401.
        status, _ = self.a.request("POST", "/api/cluster/peer/sync",
                                   {"cluster_id": "x"}, auth=False)
        self.assertEqual(status, 401)
        # Biblioteca completa con un nodo.
        uploaded = self.a.upload()
        status, body = self.a.request(
            "GET", f"/api/files/{uploaded['id']}/download")
        self.assertEqual(body, b"hola cluster")

    def test_join_catalog_replication_and_transparent_read(self):
        uploaded = self.a.upload(content=b"contenido replicado " * 50)
        # Dispositivo emparejado en A: su token debe valer en B/C.
        status, paired = self.a.request("POST", "/api/devices/pair",
                                        {"name": "realme"})
        self.assertEqual(status, 201, paired)
        device_token = paired["token"]
        self.join_all()
        # Factor 2 y reparación: cada objeto en 2 nodos.
        status, _ = self.a.request("POST", "/api/cluster/settings",
                                   {"replica_factor": 2})
        self.assertEqual(status, 200)
        status, sync = self.a.request("POST", "/api/cluster/sync-now", {})
        self.assertEqual(status, 200, sync)
        status, repair = self.a.request("POST", "/api/cluster/repair", {})
        self.assertEqual(status, 200, repair)
        status, cluster = self.a.request("GET", "/api/cluster")
        self.assertEqual(len(cluster["nodes"]), 3)
        self.assertEqual(cluster["objects"]["under_replicated"], 0,
                         cluster["objects"])
        # Catálogo transparente en B con el token de dispositivo de A.
        status, files = self.b.request("GET", "/api/files",
                                       token=device_token)
        self.assertEqual(status, 200, files)
        names = [f["name"] for f in files["files"]]
        self.assertIn("foto.txt", names)
        # Lectura desde C (tenga o no el objeto: se trae del par).
        status, body = self.c.request(
            "GET", f"/api/files/{uploaded['id']}/download",
            token=device_token)
        self.assertEqual(status, 200)
        self.assertEqual(body, b"contenido replicado " * 50)
        # Subida en B aparece en A tras sincronizar.
        uploaded_b = self.b.upload(name="desde-b.txt",
                                   content=b"subido en b")
        status, _ = self.a.request("POST", "/api/cluster/sync-now", {})
        self.assertEqual(status, 200)
        status, body = self.a.request(
            "GET", f"/api/files/{uploaded_b['id']}/download")
        self.assertEqual(body, b"subido en b")

    def test_node_down_read_and_repair_factor3(self):
        uploaded = self.a.upload(content=b"tres copias " * 20)
        self.join_all()
        self.a.request("POST", "/api/cluster/settings",
                       {"replica_factor": 3})
        self.a.request("POST", "/api/cluster/sync-now", {})
        self.a.request("POST", "/api/cluster/repair", {})
        status, cluster = self.a.request("GET", "/api/cluster")
        self.assertEqual(cluster["objects"]["present_copies_online"], 3,
                         cluster["objects"])
        # Cae B: la biblioteca replicada se sigue leyendo en A y C.
        self.b.stop()
        for node in (self.a, self.c):
            status, body = node.request(
                "GET", f"/api/files/{uploaded['id']}/download")
            self.assertEqual(status, 200)
            self.assertEqual(body, b"tres copias " * 20)
        # Factor no válido rechazado.
        status, _ = self.a.request("POST", "/api/cluster/settings",
                                   {"replica_factor": 4})
        self.assertEqual(status, 400)

    def test_conflict_visible_and_resolvable(self):
        uploaded = self.a.upload()
        self.join_all()
        self.a.request("POST", "/api/cluster/sync-now", {})
        # Ediciones concurrentes del mismo metadato en A y B sin sync
        # entre medias: conflicto CRDT al sincronizar.
        status, _ = self.a.request(
            "PATCH", f"/api/files/{uploaded['id']}",
            {"favorite": True})
        self.assertEqual(status, 200)
        status, _ = self.b.request(
            "PATCH", f"/api/files/{uploaded['id']}",
            {"name": "renombrado-en-b.txt"})
        self.assertEqual(status, 200)
        status, _ = self.a.request("POST", "/api/cluster/sync-now", {})
        self.assertEqual(status, 200)
        status, payload = self.a.request("GET", "/api/cluster/conflicts")
        self.assertEqual(status, 200)
        self.assertGreaterEqual(len(payload["conflicts"]), 1, payload)
        conflict = payload["conflicts"][0]
        status, resolved = self.a.request(
            "POST", "/api/cluster/conflicts/resolve",
            {"entity_type": conflict["entity_type"],
             "entity_id": conflict["entity_id"], "choice": "remote"})
        self.assertEqual(status, 200, resolved)
        status, payload = self.a.request("GET", "/api/cluster/conflicts")
        self.assertEqual(payload["conflicts"], [])

    def test_evacuation_and_safe_remove(self):
        self.a.upload(content=b"evacuar esto " * 30)
        self.join_all()
        self.a.request("POST", "/api/cluster/settings",
                       {"replica_factor": 2})
        self.a.request("POST", "/api/cluster/sync-now", {})
        self.a.request("POST", "/api/cluster/repair", {})
        status, cluster = self.a.request("GET", "/api/cluster")
        node_b = [n for n in cluster["nodes"]
                  if n["name"] == "nodo-b"][0]
        status, payload = self.a.request(
            "POST", f"/api/cluster/nodes/{node_b['node_id']}/evacuate", {})
        self.assertEqual(status, 200, payload)
        self.assertTrue(payload["progress"]["complete"], payload)
        status, payload = self.a.request(
            "POST", f"/api/cluster/nodes/{node_b['node_id']}/remove", {})
        self.assertEqual(status, 200, payload)
        self.assertFalse(payload["bytes_deleted"])
        status, cluster = self.a.request("GET", "/api/cluster")
        removed = [n for n in cluster["nodes"]
                   if n["node_id"] == node_b["node_id"]][0]
        self.assertEqual(removed["status"], "removed")
        # La biblioteca sigue completa en A/C.
        status, files = self.c.request("GET", "/api/files")
        self.assertEqual(status, 200)
        self.assertEqual(len(files["files"]), 1)

    def test_join_code_single_use_and_wrong_identity(self):
        qr_text = self.b.join_code()
        status, payload = self.a.request(
            "POST", "/api/cluster/nodes/add", {"qr_text": qr_text})
        self.assertEqual(status, 200, payload)
        # Reusar el mismo QR en otro clúster: código ya usado.
        status, payload = self.c.request(
            "POST", "/api/cluster/nodes/add", {"qr_text": qr_text})
        self.assertIn(status, (400, 401, 409), payload)


if __name__ == "__main__":
    unittest.main()
