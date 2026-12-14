"""Fase 3 bloque 3: catálogo instalable de servicios ligeros."""
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from redmi_drive.app import build_app
from redmi_drive.config import Config
from redmi_drive.errors import ForbiddenError, UnauthorizedError
from redmi_drive.http.handlers import Request
from redmi_drive.portable import Capabilities, choose_profile
from redmi_drive.runtime import CATALOG, ServiceRuntime

ROOT = Path(__file__).resolve().parent.parent


def caps():
    return Capabilities(ram_bytes=int(3.5 * 1024**3), cpu_count=8,
                        disk_free_bytes=30 * 1024**3,
                        battery_percent=None, battery_charging=None,
                        python_version="3.12.0", sqlite_version="3.40")


def fake_index(sid):
    if sid == "musica":
        return {"items": [{"id": "f1", "name": "tema.mp3",
                           "mime": "audio/mpeg", "size": 10,
                           "created_at": 1}]}
    if sid == "documentos":
        return {"items": [{"id": "f2", "name": "contrato.pdf",
                           "mime": "application/pdf", "size": 20,
                           "created_at": 2}]}
    if sid == "copias":
        return {"backup": {"unbacked_bytes": 5,
                           "backup_recommended": False}}
    return {}


class CatalogTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data = Path(self.tmp.name)
        self.runtime = ServiceRuntime(
            root=ROOT, data_dir=self.data,
            profile=choose_profile(caps()), drive_port=18097,
            index_provider=fake_index)

    def tearDown(self):
        self.runtime.shutdown()
        self.tmp.cleanup()

    def test_catalog_entries_hash_verified_not_installed(self):
        catalog = {s["id"]: s
                   for s in self.runtime.catalog()["services"]}
        self.assertEqual(
            set(catalog),
            {"drive", "notas", "musica", "documentos", "sensores",
             "copias"})
        self.assertTrue(catalog["drive"]["installed"])
        for entry in CATALOG:
            service = catalog[entry["id"]]
            self.assertFalse(service["installed"], entry["id"])
            self.assertTrue(service["hash_verified"], entry["id"])
            self.assertEqual(service["permissions"],
                             entry["permissions"])
            self.assertGreater(service["quota_bytes"], 0)
            self.assertNotIn("command", service)

    def test_start_requires_install_and_enable(self):
        with self.assertRaises(RuntimeError):
            self.runtime.start("sensores")
        self.runtime.install("sensores")
        self.runtime.set_enabled("sensores", False)
        with self.assertRaises(RuntimeError):
            self.runtime.start("sensores")
        self.runtime.set_enabled("sensores", True)
        status, body, _ = self.runtime.invoke(
            "sensores", "status", "GET", b"")
        self.assertEqual(status, 200)
        payload = json.loads(body)
        self.assertIn("battery", payload)
        self.assertIn("memory", payload)

    def test_install_uninstall_keeps_data_by_default(self):
        self.runtime.install("notas")
        status, _, _ = self.runtime.invoke(
            "notas", "notes", "POST", b'{"text":"persistente"}',
            "application/json")
        self.assertEqual(status, 201)
        self.runtime.uninstall("notas")
        notes = self.data / "services/notas/data/notes.json"
        self.assertTrue(notes.exists())
        self.assertFalse(self.runtime.describe("notas")["installed"])
        # Reinstalar recupera los datos conservados.
        self.runtime.install("notas")
        status, body, _ = self.runtime.invoke(
            "notas", "notes", "GET", b"")
        self.assertIn(b"persistente", body)
        self.runtime.uninstall("notas", delete_data=True)
        self.assertFalse(notes.exists())

    def test_drive_cannot_uninstall_or_disable(self):
        with self.assertRaises(RuntimeError):
            self.runtime.uninstall("drive")
        with self.assertRaises(RuntimeError):
            self.runtime.set_enabled("drive", False)

    def test_permissions_gate_index_and_devices(self):
        # Sin permiso drive:read-audio el índice va vacío y marcado.
        self.runtime.install("musica", permissions=["data:own"])
        status, body, _ = self.runtime.invoke(
            "musica", "tracks", "GET", b"")
        payload = json.loads(body)
        self.assertTrue(payload["permission_denied"])
        self.assertEqual(payload["tracks"], [])
        # Con permiso: índice + ruta de streaming del Drive.
        self.runtime.set_permissions(
            "musica",
            granted=["data:own", "drive:read-audio"])
        status, body, _ = self.runtime.invoke(
            "musica", "tracks?q=tema", "GET", b"")
        payload = json.loads(body)
        self.assertEqual(payload["tracks"][0]["stream_path"],
                         "/api/files/f1/download")
        # Dispositivos permitidos: otro dispositivo -> 403 lógico.
        self.runtime.set_permissions("musica",
                                     allowed_devices=["dev-1"])
        with self.assertRaises(PermissionError):
            self.runtime.invoke("musica", "tracks", "GET", b"",
                                device_id="dev-2")
        status, _, _ = self.runtime.invoke(
            "musica", "tracks", "GET", b"", device_id="dev-1")
        self.assertEqual(status, 200)
        status, _, _ = self.runtime.invoke(
            "musica", "tracks", "GET", b"", is_admin=True)
        self.assertEqual(status, 200)

    def test_documentos_and_copias(self):
        self.runtime.install("documentos")
        status, body, _ = self.runtime.invoke(
            "documentos", "docs?q=contrato", "GET", b"")
        doc = json.loads(body)["documents"][0]
        self.assertEqual(doc["open_path"], "/api/files/f2/preview")
        self.runtime.install("copias")
        status, body, _ = self.runtime.invoke(
            "copias", "status", "GET", b"")
        self.assertEqual(json.loads(body)["unbacked_bytes"], 5)

    def test_update_and_legacy_migration(self):
        self.runtime.install("sensores")
        with self.runtime._lock:
            self.runtime._catalog_state["sensores"][
                "installed_version"] = "0.9.0"
            self.runtime._save_catalog_state()
        self.assertTrue(
            self.runtime.describe("sensores")["update_available"])
        updated = self.runtime.update("sensores")
        self.assertFalse(updated["update_available"])
        # Migración: datos previos sin estado -> instalado.
        legacy_data = Path(self.tmp.name) / "legacy"
        notes = legacy_data / "services/notas/data"
        notes.mkdir(parents=True)
        (notes / "notes.json").write_text("[]")
        runtime = ServiceRuntime(
            root=ROOT, data_dir=legacy_data,
            profile=choose_profile(caps()), drive_port=18096)
        try:
            self.assertTrue(runtime.describe("notas")["installed"])
            self.assertTrue(runtime.describe("notas")["enabled"])
            self.assertFalse(runtime.describe("musica")["installed"])
        finally:
            runtime.shutdown()

    def test_tampered_file_fails_hash(self):
        manifest = self.runtime._manifests["sensores"]
        original = dict(manifest.files)
        manifest.files = {k: "0" * 64 for k in original}
        try:
            self.assertFalse(self.runtime.verify_files("sensores"))
            with self.assertRaises(RuntimeError):
                self.runtime.install("sensores")
        finally:
            manifest.files = original

    def test_logs_tail(self):
        self.runtime.install("sensores")
        self.runtime.invoke("sensores", "status", "GET", b"")
        logs = self.runtime.logs("sensores", 5)
        self.assertTrue(any("sensores" in line
                            for line in logs["lines"]))


class CatalogApiTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        config = Config(root=ROOT, data_dir=Path(self.tmp.name),
                        token="frase-test", port=18095)
        self.app = build_app(config)

    def tearDown(self):
        if self.app.runtime:
            self.app.runtime.shutdown()
        self.tmp.cleanup()

    def request(self, method, path, token="frase-test", body=b""):
        headers = {"Authorization": f"Bearer {token}"} if token else {}
        return self.app.dispatch(Request(
            method, path, {}, headers, {}, body,
            client_ip="127.0.0.1"))

    def test_catalog_api_flow_and_401(self):
        for path in ("/api/v1/services",
                     "/api/v1/services/sensores/logs"):
            with self.assertRaises(UnauthorizedError, msg=path):
                self.request("GET", path, token="")
        with self.assertRaises(UnauthorizedError):
            self.request("POST", "/api/v1/services/sensores/install",
                         token="", body=b"{}")
        installed = self.request(
            "POST", "/api/v1/services/sensores/install", body=b"{}")
        self.assertTrue(installed.payload["installed"])
        status = self.request("GET", "/svc/sensores/status")
        self.assertEqual(status.status, 200)
        logs = self.request("GET", "/api/v1/services/sensores/logs")
        self.assertIn("lines", logs.payload)
        stopped = self.request(
            "POST", "/api/v1/services/sensores/uninstall", body=b"{}")
        self.assertFalse(stopped.payload["installed"])


if __name__ == "__main__":
    unittest.main()
