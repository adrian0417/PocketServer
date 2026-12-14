"""Bloque C3 (1.21.0): backup cifrado/programado, restore dry-run,
multi-dispositivo y personas desactivadas."""
from __future__ import annotations

import io
import os
import sqlite3
import sys
import tarfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_server import TempDrive  # noqa: E402

from redmi_drive.backup_crypto import (BackupCryptoError,  # noqa: E402
                                       decrypt_stream, encrypt_stream)
from redmi_drive.services.c3 import validate_filter_summary  # noqa: E402
from redmi_drive.errors import ValidationError  # noqa: E402

PASS = "frase-de-backup-larga"


class CryptoTests(unittest.TestCase):
    def test_roundtrip_tamper_wrong_pass_truncate(self):
        data = os.urandom(200_000)
        out = io.BytesIO()
        meta = encrypt_stream(io.BytesIO(data), out, PASS,
                              iterations=10_000)
        blob = out.getvalue()
        back = io.BytesIO()
        check = decrypt_stream(io.BytesIO(blob), back, PASS)
        self.assertEqual(back.getvalue(), data)
        self.assertEqual(check["plain_sha256"], meta["plain_sha256"])
        with self.assertRaises(BackupCryptoError):
            decrypt_stream(io.BytesIO(blob), None, "otra-frase-distinta")
        tampered = bytearray(blob)
        tampered[-50] ^= 1
        with self.assertRaises(BackupCryptoError):
            decrypt_stream(io.BytesIO(bytes(tampered)), None, PASS)
        with self.assertRaises(BackupCryptoError):
            decrypt_stream(io.BytesIO(blob[:-100]), None, PASS)
        with self.assertRaises(BackupCryptoError):
            encrypt_stream(io.BytesIO(b"x"), io.BytesIO(), "corta")

    def test_filter_summary_validation(self):
        ok = validate_filter_summary({"mode": "all_except",
                                      "folder_count": 3,
                                      "categories": ["image"]})
        self.assertEqual(ok["folder_count"], 3)
        with self.assertRaises(ValidationError):
            validate_filter_summary({"token": "secreto"})
        with self.assertRaises(ValidationError):
            validate_filter_summary({"mode": "x" * 100})


class C3HttpTests(unittest.TestCase):
    def test_encrypted_backup_schedule_dryrun_and_scrub(self):
        with TempDrive() as d:
            d.upload(name="a.txt", content=b"contenido-a" * 100)
            for method, path in (
                    ("GET", "/api/backups/schedule"),
                    ("GET", "/api/people/status"),
                    ("GET", "/api/devices/overview"),
                    ("GET", "/api/devices/me/profile")):
                self.assertEqual(
                    d.request(method, path, auth=False)[0], 401, path)
            status, backup = d.request("POST", "/api/backups", {})
            self.assertEqual(status, 201, backup)
            bid = backup["id"]
            # Frase débil rechazada; frase buena cifra y verifica.
            status, out = d.request(
                "POST", f"/api/backups/{bid}/encrypt",
                {"passphrase": "corta"})
            self.assertEqual(status, 400, out)
            status, out = d.request(
                "POST", f"/api/backups/{bid}/encrypt",
                {"passphrase": PASS})
            self.assertEqual(status, 200, out)
            self.assertTrue(out["verified"])
            self.assertTrue(out["backup"]["encrypted_filename"]
                            .endswith(".rdbk"))
            # La frase no está en la BD ni en el paquete cifrado.
            db_bytes = Path(d.config.db_path).read_bytes()
            self.assertNotIn(PASS.encode(), db_bytes)
            status, blob = d.request(
                "GET", f"/api/backups/{bid}/encrypted/download")
            self.assertEqual(status, 200)
            self.assertNotIn(PASS.encode(), blob)
            self.assertNotIn(b"contenido-a", blob)
            # Verificación con frase mala -> 422; buena -> ok.
            status, out = d.request(
                "POST", f"/api/backups/{bid}/verify-encrypted",
                {"passphrase": "frase-equivocada-larga"})
            self.assertEqual(status, 422, out)
            status, out = d.request(
                "POST", f"/api/backups/{bid}/verify-encrypted",
                {"passphrase": PASS})
            self.assertTrue(out["verified"])
            # Dry-run: no toca datos reales.
            status, out = d.request(
                "POST", f"/api/backups/{bid}/restore-dry-run", {})
            self.assertEqual(status, 200, out)
            self.assertTrue(out["verified"] and out["dry_run"])
            self.assertEqual(out["files"], 1)
            self.assertEqual(out["already_present"], 1)
            # Programación + recordatorio (paquete listo sin confirmar).
            status, out = d.request(
                "PUT", "/api/backups/schedule",
                {"enabled": True, "interval_days": 7,
                 "reminder_after_days": 0})
            self.assertEqual(status, 200, out)
            self.assertTrue(out["enabled"])
            status, out = d.request("GET", "/api/backups/schedule")
            self.assertTrue(out["reminder"])
            self.assertEqual(out["ready_backup"]["id"], bid)
            # Scrub: el snapshot del paquete no lleva tablas C3.
            status, pkg = d.request("GET", f"/api/backups/{bid}/download")
            with tarfile.open(fileobj=io.BytesIO(pkg), mode="r:gz") as tar:
                catalog = tar.extractfile("catalog.sqlite3").read()
            tmp = Path(d.tmp.name) / "snap.sqlite3"
            tmp.write_bytes(catalog)
            conn = sqlite3.connect(tmp)
            tables = {r[0] for r in conn.execute(
                "SELECT name FROM sqlite_master WHERE type='table'")}
            conn.close()
            for gone in ("backup_schedule", "device_profiles",
                         "people_settings", "devices", "guests"):
                self.assertNotIn(gone, tables)

    def test_schedule_creates_when_due(self):
        with TempDrive() as d:
            d.upload(name="b.txt", content=b"b" * 500)
            d.request("PUT", "/api/backups/schedule",
                      {"enabled": True, "interval_days": 1,
                       "reminder_after_days": 3})
            conn = sqlite3.connect(d.config.db_path)
            conn.execute("UPDATE backup_schedule SET next_due_at=1")
            conn.commit(); conn.close()
            status, out = d.request("GET", "/api/backups/schedule")
            self.assertEqual(status, 200, out)
            self.assertIsNotNone(out["created_now"])
            self.assertIsNotNone(out["ready_backup"])

    def test_multi_device_profile_overview_people(self):
        with TempDrive() as d:
            status, paired = d.request(
                "POST", "/api/devices/pair", {"name": "Tablet"})
            self.assertEqual(status, 201, paired)
            token = paired["token"]
            headers = {"Authorization": f"Bearer {token}"}
            # Perfil propio del dispositivo (filtros + destino).
            status, album = d.request("POST", "/api/albums",
                                      {"name": "Viajes"})
            self.assertIn(status, (200, 201), album)
            album_id = album.get("id") or album["album"]["id"]
            status, out = d.request(
                "PUT", "/api/devices/me/profile",
                {"filter_summary": {"mode": "only_chosen",
                                    "folder_count": 2},
                 "target_album_id": album_id,
                 "target_folder": "Pictures/Tablet"},
                auth=False, headers=headers)
            self.assertEqual(status, 200, out)
            self.assertEqual(out["profile"]["target_album_id"], album_id)
            # Subida desde el dispositivo: origen registrado.
            import hashlib
            content = b"desde-tablet"
            sha = hashlib.sha256(content).hexdigest()
            status, init = d.request(
                "POST", "/api/uploads",
                {"name": "t.txt", "folder": "", "mime": "text/plain",
                 "size": len(content), "sha256": sha},
                auth=False, headers=headers)
            self.assertEqual(status, 201, init)
            if not init.get("deduplicated"):
                d.request("PATCH", f"/api/uploads/{init['upload_id']}",
                          raw=content, auth=False,
                          headers={**headers, "Upload-Offset": "0"})
                status, done = d.request(
                    "POST", f"/api/uploads/{init['upload_id']}/complete",
                    raw=b"", auth=False, headers=headers)
                self.assertEqual(status, 201, done)
                self.assertEqual(done["file"]["device_id"],
                                 paired["device"]["id"])
            # Overview admin: estado/filtros/actividad; token no puede.
            status, out = d.request("GET", "/api/devices/overview",
                                    auth=False, headers=headers)
            self.assertEqual(status, 403, out)
            status, out = d.request("GET", "/api/devices/overview")
            self.assertEqual(status, 200, out)
            dev = out["devices"][0]
            self.assertEqual(dev["state"], "active")
            self.assertEqual(dev["uploaded_files"], 1)
            self.assertEqual(
                dev["profile"]["filter_summary"]["mode"], "only_chosen")
            self.assertEqual(dev["profile"]["target_album_name"], "Viajes")
            # Revocación inmediata.
            d.request("POST", f"/api/devices/{dev['id']}/revoke", {})
            status, _ = d.request("GET", "/api/stats", auth=False,
                                  headers=headers)
            self.assertEqual(status, 401)
            # Personas (1.32.0): opt-in desactivado, sin plantillas;
            # activar sin consentimiento solo-local se rechaza.
            status, out = d.request("GET", "/api/people/status")
            self.assertFalse(out["enabled"])
            self.assertTrue(out["available"])
            self.assertTrue(out["local_only"])
            self.assertEqual(out["templates_stored"], 0)
            status, out = d.request("POST", "/api/people/enable",
                                    {"enabled": True})
            self.assertEqual(status, 400, out)
            status, out = d.request("DELETE", "/api/people/data")
            self.assertEqual(status, 200, out)
            self.assertTrue(out["erased"])


class RestoreToolTests(unittest.TestCase):
    def test_rdbk_restore_to_empty_dest_and_dry_run(self):
        import importlib.util
        import tempfile
        spec = importlib.util.spec_from_file_location(
            "restore_backup",
            Path(__file__).resolve().parent.parent / "tools"
            / "restore_backup.py")
        tool = importlib.util.module_from_spec(spec)
        sys.modules["restore_backup"] = tool
        spec.loader.exec_module(tool)
        with TempDrive() as d:
            d.upload(name="c.txt", content=b"restaurame" * 50)
            status, backup = d.request("POST", "/api/backups", {})
            bid = backup["id"]
            d.request("POST", f"/api/backups/{bid}/encrypt",
                      {"passphrase": PASS})
            status, blob = d.request(
                "GET", f"/api/backups/{bid}/encrypted/download")
            with tempfile.TemporaryDirectory() as tmp:
                pkg = Path(tmp) / "copia.rdbk"
                pkg.write_bytes(blob)
                dest = Path(tmp) / "destino"
                os.environ["REDMI_BACKUP_PASSPHRASE"] = PASS
                try:
                    dry = tool.restore_packages([pkg], verify_only=True)
                    self.assertTrue(dry["ok"])
                    summary = tool.restore_packages([pkg], dest)
                finally:
                    os.environ.pop("REDMI_BACKUP_PASSPHRASE", None)
                self.assertEqual(summary["catalog_files_live"], 1)
                self.assertTrue((dest / "catalog.sqlite3").is_file())
                # Destino no vacío sin --force: se niega.
                os.environ["REDMI_BACKUP_PASSPHRASE"] = PASS
                try:
                    with self.assertRaises(tool.RestoreError):
                        tool.restore_packages([pkg], dest)
                finally:
                    os.environ.pop("REDMI_BACKUP_PASSPHRASE", None)


if __name__ == "__main__":
    unittest.main()
