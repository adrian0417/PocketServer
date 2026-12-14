"""Fase 3 bloques 1-2: marca NestStore + asistente instalación."""
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "tools"))

import redmi_drive as brand
from redmi_drive.portable import (Capabilities, choose_profile,
                                  pairing_payload, setup_report)
import bootstrap as bootstrap_tool
import setup_wizard

ROOT = Path(__file__).resolve().parent.parent


def caps():
    return Capabilities(ram_bytes=4 * 1024**3, cpu_count=8,
                        disk_free_bytes=30 * 1024**3,
                        battery_percent=80, battery_charging=True,
                        adapter="termux", python_version="3.12.0",
                        sqlite_version="3.40", writable=True)


class BrandTest(unittest.TestCase):
    def test_brand_constants_and_legacy_aliases(self):
        self.assertEqual(brand.BRAND_NAME, "NestStore")
        self.assertEqual(brand.SERVICE_NAME, "neststore")
        # Wire legacy permanente: APK pre-rebrand deben descubrir.
        self.assertEqual(brand.WIRE_SERVICE_NAME, "redmi-drive")
        self.assertIn("neststore", brand.ACCEPTED_SERVICE_NAMES)
        self.assertIn("redmi-drive", brand.ACCEPTED_SERVICE_NAMES)
        self.assertEqual(brand.PAIRING_SCHEME, "neststore")
        self.assertIn("redmidrive", brand.ACCEPTED_PAIRING_SCHEMES)
        self.assertTrue(brand.UPDATE_FILENAME_PREFIX.startswith(
            "neststore"))
        self.assertTrue(brand.BACKUP_FILENAME_PREFIX.startswith(
            "neststore"))

    def test_pairing_qr_new_scheme_legacy_alias_no_secret(self):
        payload = pairing_payload(
            server_id="abc-123", base_url="http://192.168.1.2:8080",
            version=brand.__version__, profile="low")
        self.assertTrue(payload["qr_text"].startswith(
            "neststore://pair?"))
        self.assertTrue(payload["legacy_qr_text"].startswith(
            "redmidrive://pair?"))
        self.assertIn("server_id=abc-123", payload["qr_text"])
        self.assertFalse(payload["contains_secret"])
        blob = json.dumps(payload).lower()
        for hint in ("passphrase", "token.txt", "frase_maestra="):
            self.assertNotIn(hint, blob)

    def test_visible_scripts_have_no_device_brand(self):
        for name in ("install.sh", "install-clean.sh",
                     "start-server.sh", "run-termux.sh"):
            text = (ROOT / name).read_text()
            for word in ("realme", "MIUI", "Redmi 10C"):
                self.assertNotIn(word, text, f"{name}: {word}")


class SetupWizardTest(unittest.TestCase):
    def test_setup_report_steps_and_recovery(self):
        report = setup_report(caps(), choose_profile(caps()),
                              version=brand.__version__, port=8080,
                              data_dir="/tmp/x")
        ids = [s["id"] for s in report["steps"]]
        self.assertEqual(ids, ["hardware", "profile", "storage",
                               "battery", "network", "pairing"])
        self.assertTrue(report["compatible"])
        self.assertFalse(report["contains_secret"])
        self.assertTrue(any("idempotente" in r
                            for r in report["recovery"]))

    def test_default_data_dir_reuses_legacy(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            self.assertEqual(setup_wizard.default_data_dir(home),
                             home / "neststore-data")
            (home / "redmi-drive-data").mkdir()
            self.assertEqual(setup_wizard.default_data_dir(home),
                             home / "redmi-drive-data")

    def test_bootstrap_on_legacy_dir_keeps_identity_and_phrase(self):
        with tempfile.TemporaryDirectory() as tmp:
            data = Path(tmp) / "redmi-drive-data"
            data.mkdir()
            (data / "server-id.txt").write_text("id-fijo-123\n")
            (data / "token.txt").write_text("frase-de-prueba\n")
            result = bootstrap_tool.bootstrap(ROOT, data)
            self.assertIn("server_id", result["kept"])
            self.assertIn("frase maestra", result["kept"])
            self.assertEqual(
                (data / "server-id.txt").read_text().strip(),
                "id-fijo-123")
            self.assertEqual(
                (data / "token.txt").read_text().strip(),
                "frase-de-prueba")
            # Repetir es idempotente: nada se recrea ni se pierde.
            again = bootstrap_tool.bootstrap(ROOT, data)
            self.assertEqual(again["created"], [])

    def test_wizard_catalog_check_read_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            data = Path(tmp)
            check = setup_wizard.catalog_check(data)
            self.assertFalse(check["exists"])
            self.assertTrue(check["ok"])


if __name__ == "__main__":
    unittest.main()
