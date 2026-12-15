"""Bloque A+B (1.18.0): plataforma portable + runtime ligero."""
import json
import sys
import tempfile
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "tools"))

from redmi_drive.app import build_app
from redmi_drive.config import Config
from redmi_drive.http.handlers import Request
from redmi_drive.portable import (Capabilities, choose_profile,
                                  migration_plan, pairing_payload,
                                  recommended_quota, validate_declarative)
from redmi_drive.runtime import ServiceRuntime, validate_manifest
import bootstrap as bootstrap_tool
import migrate_import

ROOT = Path(__file__).resolve().parent.parent


def caps(ram_gb, cpus, free_gb, battery=None, charging=None):
    return Capabilities(ram_bytes=int(ram_gb * 1024**3), cpu_count=cpus,
                        disk_free_bytes=int(free_gb * 1024**3),
                        battery_percent=battery,
                        battery_charging=charging,
                        python_version="3.12.0", sqlite_version="3.40")


class ProfilesTest(unittest.TestCase):
    def test_profiles_by_hardware(self):
        self.assertEqual(choose_profile(caps(3.5, 8, 30)).name, "low")
        self.assertEqual(choose_profile(caps(6, 8, 30)).name, "medium")
        self.assertEqual(choose_profile(caps(12, 8, 100)).name, "high")
        self.assertEqual(choose_profile(caps(12, 8, 100), "low").name,
                         "low")

    def test_low_battery_downgrades(self):
        self.assertEqual(
            choose_profile(caps(12, 8, 100, 10, False)).name, "medium")
        self.assertEqual(
            choose_profile(caps(12, 8, 100, 10, True)).name, "high")

    def test_quota_never_below_used(self):
        profile = choose_profile(caps(3.5, 8, 30))
        quota = recommended_quota(profile, caps(3.5, 8, 30),
                                  current_used_bytes=20 * 1024**3)
        self.assertGreaterEqual(quota, 20 * 1024**3)

    def test_declarative_rejects_secrets(self):
        with self.assertRaises(ValueError):
            validate_declarative({"profile": "low", "token": "x"})
        ok = validate_declarative({"profile": "low",
                                   "services": {"enabled": False}})
        self.assertFalse(ok["services"]["enabled"])

    def test_pairing_qr_has_no_secret(self):
        payload = pairing_payload(server_id="abc", base_url="http://x:8080",
                                  version="1.22.0", profile="low")
        self.assertFalse(payload["contains_secret"])
        self.assertIn("server_id=abc", payload["qr_text"])


class ManifestTest(unittest.TestCase):
    def test_manifest_validation(self):
        manifest = validate_manifest({
            "id": "notas2", "command": ["{python}", "{root}/x.py"]})
        self.assertEqual(manifest.id, "notas2")
        for bad in ({"id": "Bad Id", "command": ["x"]},
                    {"id": "ok-id", "command": "ls -la"},
                    {"id": "ok-id", "command": ["sh", "-c", "ls"]},
                    {"id": "ok-id", "command": ["x"],
                     "env": {"API_TOKEN": "secreto"}}):
            with self.assertRaises(ValueError, msg=str(bad)):
                validate_manifest(bad)


class RuntimeTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data = Path(self.tmp.name)
        profile = choose_profile(caps(3.5, 8, 30))
        self.runtime = ServiceRuntime(
            root=ROOT, data_dir=self.data, profile=profile,
            drive_port=18099)

    def tearDown(self):
        self.runtime.shutdown()
        self.tmp.cleanup()

    def test_catalog_drive_and_notas(self):
        catalog = self.runtime.catalog()
        ids = {s["id"]: s for s in catalog["services"]}
        self.assertEqual(catalog["platform"], "PocketServer")
        self.assertEqual(catalog["default_service"], "drive")
        self.assertEqual(catalog["default_service_name"], "NestStore")
        self.assertTrue(catalog["configurable_services"])
        self.assertEqual(ids["drive"]["name"], "NestStore")
        self.assertEqual(ids["drive"]["status"], "running")
        self.assertEqual(ids["notas"]["status"], "stopped")
        self.assertFalse(ids["notas"]["lan_exposed"])
        self.assertNotIn("command", ids["notas"])

    def test_on_demand_invoke_and_stop(self):
        self.runtime.install("notas")
        status, body, _ = self.runtime.invoke(
            "notas", "notes", "POST", b'{"text":"hola"}',
            "application/json")
        self.assertEqual(status, 201)
        self.assertEqual(self.runtime.describe("notas")["status"],
                         "running")
        status, body, _ = self.runtime.invoke("notas", "notes", "GET", b"")
        self.assertIn(b"hola", body)
        # Datos aislados en su directorio, token fuera del manifiesto.
        self.assertTrue((self.data / "services/notas/data/notes.json")
                        .exists())
        token_path = self.data / "services/notas/private/service-token.txt"
        self.assertTrue(token_path.exists())
        self.assertNotIn(token_path.read_text().strip(),
                         json.dumps(self.runtime.catalog()))
        self.runtime.stop("notas")
        self.assertEqual(self.runtime.describe("notas")["status"],
                         "stopped")

    def test_idle_stop_with_injected_clock(self):
        now = [time.time()]
        runtime = ServiceRuntime(
            root=ROOT, data_dir=self.data,
            profile=choose_profile(caps(3.5, 8, 30)),
            drive_port=18098, idle_stop_seconds=30,
            clock=lambda: now[0])
        try:
            runtime.install("notas")
            runtime.start("notas")
            self.assertEqual(runtime.describe("notas")["status"],
                             "running")
            now[0] += 31
            runtime.tick()
            self.assertEqual(runtime.describe("notas")["status"],
                             "stopped")
        finally:
            runtime.shutdown()

    def test_drive_cannot_stop_and_rotate_hides_token(self):
        with self.assertRaises(RuntimeError):
            self.runtime.stop("drive")
        result = self.runtime.rotate_token("notas")
        self.assertTrue(result["token_rotated"])
        self.assertNotIn("token", {k for k in result
                                   if k != "token_rotated"})

    def test_broken_manifest_does_not_break_catalog(self):
        bad = self.data / "services" / "roto"
        bad.mkdir(parents=True)
        (bad / "service.json").write_text('{"id":"roto","command":"ls"}')
        self.runtime.reload()
        catalog = self.runtime.catalog()
        self.assertIn("roto", catalog["manifest_errors"])
        self.assertIn("drive",
                      {s["id"] for s in catalog["services"]})


class ApiTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        config = Config(root=ROOT, data_dir=Path(self.tmp.name),
                        token="frase-test", profile="low")
        self.app = build_app(config)

    def tearDown(self):
        if self.app.runtime:
            self.app.runtime.shutdown()
        self.tmp.cleanup()

    def request(self, method, path, token=None, body=b""):
        headers = {"Authorization": f"Bearer {token}"} if token else {}
        return self.app.dispatch(Request(
            method, path, {}, headers, {}, body, client_ip="127.0.0.1"))

    def test_platform_and_services_v1_and_alias(self):
        for prefix in ("/api/v1", "/api"):
            platform = self.request("GET", f"{prefix}/platform",
                                    "frase-test")
            self.assertEqual(platform.payload["profile"]["name"], "low")
            self.assertEqual(
                platform.payload["contracts"]["api_version"], "v1")
            services = self.request("GET", f"{prefix}/services",
                                    "frase-test")
            self.assertIn("notas", {s["id"] for s in
                                    services.payload["services"]})

    def test_unauthenticated_401(self):
        from redmi_drive.errors import UnauthorizedError
        for path in ("/api/v1/platform", "/api/v1/services",
                     "/svc/notas/notes"):
            with self.assertRaises(UnauthorizedError, msg=path):
                self.request("GET", path)

    def test_proxy_on_demand_via_api(self):
        self.request("POST", "/api/v1/services/notas/install",
                     "frase-test", b"{}")
        created = self.request("POST", "/svc/notas/notes", "frase-test",
                               b'{"text":"desde api"}')
        self.assertEqual(created.status, 201)
        listed = self.request("GET", "/svc/notas/notes", "frase-test")
        self.assertIn(b"desde api", listed.body)
        stopped = self.request("POST", "/api/v1/services/notas/stop",
                               "frase-test")
        self.assertEqual(stopped.payload["status"], "stopped")

    def test_health_declares_api_and_profile(self):
        health = self.app.stats.health()
        self.assertEqual(health["api_version"], "v1")
        self.assertEqual(health["profile"], "low")
        self.assertEqual(health["version"], "1.36.2")


class BootstrapMigrationTest(unittest.TestCase):
    def test_bootstrap_idempotent_no_secret_printed(self):
        with tempfile.TemporaryDirectory() as tmp:
            data = Path(tmp) / "data"
            first = bootstrap_tool.bootstrap(ROOT, data)
            # Sin servicio de ejemplo duplicado: Notas es el real
            # del catálogo y el bootstrap no deja manifiesto.
            self.assertFalse(
                (data / "services" / "notas" / "service.json")
                .exists())
            self.assertNotIn("manifiesto notas-ejemplo",
                             first["created"])
            token = (data / "token.txt").read_text().strip()
            second = bootstrap_tool.bootstrap(ROOT, data)
            self.assertEqual((data / "token.txt").read_text().strip(),
                             token)
            self.assertIn("platform.json", second["kept"])
            self.assertNotIn(token, json.dumps(first))
            self.assertNotIn(token, json.dumps(second))

    def test_migration_plan_and_apply_skips_secrets(self):
        with tempfile.TemporaryDirectory() as tmp:
            source, dest = Path(tmp) / "old", Path(tmp) / "new"
            source.mkdir()
            (source / "catalog.sqlite3").write_bytes(b"db")
            (source / "token.txt").write_text("secreto")
            (source / "server-id.txt").write_text("id-viejo")
            plan = migration_plan(source, dest)
            self.assertTrue(plan["ready"])
            self.assertFalse(plan["secrets_copied"])
            result = migrate_import.apply_import(source, dest, plan)
            self.assertTrue(result["applied"])
            self.assertTrue((dest / "catalog.sqlite3").exists())
            self.assertFalse((dest / "token.txt").exists())
            # Destino no vacío: nunca sobrescribir.
            self.assertFalse(migration_plan(source, dest)["ready"])


if __name__ == "__main__":
    unittest.main()
