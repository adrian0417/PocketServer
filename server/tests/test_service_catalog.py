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


class CatalogTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data = Path(self.tmp.name)
        self.runtime = ServiceRuntime(
            root=ROOT, data_dir=self.data,
            profile=choose_profile(caps()), drive_port=18097)

    def tearDown(self):
        self.runtime.shutdown()
        self.tmp.cleanup()

    def test_catalog_entries_hash_verified_not_installed(self):
        catalog = {s["id"]: s
                   for s in self.runtime.catalog()["services"]}
        self.assertEqual(
            set(catalog),
            {"drive", "notas", "voz", "asistente", "sensores"})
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

    def test_permissions_gate_devices(self):
        self.runtime.install("sensores")
        self.runtime.set_permissions("sensores",
                                     allowed_devices=["dev-1"])
        with self.assertRaises(PermissionError):
            self.runtime.invoke("sensores", "status", "GET", b"",
                                device_id="dev-2")
        status, _, _ = self.runtime.invoke(
            "sensores", "status", "GET", b"", device_id="dev-1")
        self.assertEqual(status, 200)
        status, _, _ = self.runtime.invoke(
            "sensores", "status", "GET", b"", is_admin=True)
        self.assertEqual(status, 200)

    def test_voz_and_asistente_status(self):
        self.runtime.install("voz")
        status, body, _ = self.runtime.invoke(
            "voz", "status", "GET", b"")
        payload = json.loads(body)
        self.assertEqual(status, 200)
        self.assertIn("ding", [e["id"] for e in payload["effects"]])
        self.runtime.install("asistente")
        status, body, _ = self.runtime.invoke(
            "asistente", "status", "GET", b"")
        payload = json.loads(body)
        self.assertEqual(status, 200)
        self.assertEqual(payload["model"], "Qwen3-0.6B Q4_K_M")
        self.assertFalse(payload["model_installed"])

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
            self.assertFalse(runtime.describe("voz")["installed"])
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

    def test_legacy_example_hidden_grants_and_data_kept(self):
        # Instalación antigua: manifiesto notas-ejemplo del bootstrap
        # en services/notas/, datos propios y concesiones guardadas.
        data = Path(self.tmp.name) / "legacy-example"
        manifest_dir = data / "services" / "notas"
        manifest_dir.mkdir(parents=True)
        (manifest_dir / "service.json").write_text(json.dumps({
            "id": "notas-ejemplo", "name": "Notas (copia editable)",
            "command": ["{python}",
                        "{root}/examples/notes_service.py"],
            "on_demand": True, "idle_stop_seconds": 300}))
        example_data = data / "services" / "notas-ejemplo" / "data"
        example_data.mkdir(parents=True)
        (example_data / "notes.json").write_text(
            '[{"id": 1, "text": "del ejemplo", "created_at": 1}]')
        grants = {"granted_permissions": ["data:own"],
                  "allowed_devices": ["dev-1"], "installed": True,
                  "enabled": True}
        (data / "services" / "catalog-state.json").write_text(
            json.dumps({"notas-ejemplo": grants,
                        "musica": grants, "documentos": grants,
                        "copias": grants}))
        runtime = ServiceRuntime(
            root=ROOT, data_dir=data,
            profile=choose_profile(caps()), drive_port=18094)
        try:
            catalog = runtime.catalog()
            ids = {svc["id"] for svc in catalog["services"]}
            self.assertNotIn("notas-ejemplo", ids)
            self.assertIn("notas", ids)
            self.assertNotIn("notas", catalog["manifest_errors"])
            # El manifiesto solo no marca Notas real como instalada.
            self.assertFalse(runtime.describe("notas")["installed"])
            # Guardar estado (instalar otro) no borra concesiones
            # retiradas/ocultas ni los datos del ejemplo.
            runtime.install("sensores")
            state = json.loads(
                (data / "services" / "catalog-state.json")
                .read_text())
            for sid in ("notas-ejemplo", "musica", "documentos",
                        "copias"):
                self.assertEqual(state[sid], grants, sid)
            self.assertTrue((manifest_dir / "service.json").exists())
            self.assertIn("del ejemplo",
                          (example_data / "notes.json").read_text())
        finally:
            runtime.shutdown()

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
