"""Bloque 4 fase 3 (1.25.0): fiabilidad.

Copia externa guiada sin forzar + evidencia obligatoria, integridad
periódica (muestra rotativa/completa), ensayo de restauración solo
temporal, salud/alertas, migración verificada sin secretos y
expansión SD/USB solo-plan. Nada borra ni mueve datos reales.
"""
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_server import TempDrive  # noqa: E402


def evidence(pkg, kind="verified_download"):
    return {"evidence": {"type": kind, "sha256": pkg["sha256"],
                         "size": pkg["size"],
                         "external_copy_ack": True,
                         "destination_label": "disco USB casa"}}


class ReliabilityHttpTests(unittest.TestCase):
    def test_status_guide_snooze_and_401(self):
        with TempDrive() as d:
            d.upload(name="a.txt", content=b"contenido-a" * 50)
            for method, path in (
                    ("GET", "/api/reliability"),
                    ("GET", "/api/v1/reliability"),
                    ("PUT", "/api/reliability/settings"),
                    ("POST", "/api/reliability/integrity/run"),
                    ("GET", "/api/reliability/migration/export"),
                    ("POST", "/api/reliability/migration/import/verify"),
                    ("GET", "/api/reliability/expansion"),
                    ("POST", "/api/reliability/expansion/plan"),
                    ("POST", "/api/backups/x/restore-rehearsal")):
                self.assertEqual(
                    d.request(method, path, {}, auth=False)[0], 401, path)
            status, out = d.request("GET", "/api/reliability")
            self.assertEqual(status, 200, out)
            self.assertEqual(out["server_version"], "1.36.2")
            ext = out["external_copy"]
            self.assertTrue(ext["first_copy_pending"])
            self.assertEqual(len(ext["steps"]), 5)
            self.assertIn("no se fuerza", ext["note"])
            # Integridad vencida: la consulta ejecuta muestra acotada.
            self.assertTrue(out["integrity"]["ran_now"])
            self.assertEqual(out["integrity"]["last_run"]["status"],
                             "ok")
            self.assertFalse(out["integrity"]["due"])
            # Salud con null honesto o valores reales, nunca inventados.
            self.assertIn("battery", out["health"])
            self.assertIn("thermal", out["health"])
            self.assertTrue(out["recommendations"])
            # Aplazar recordatorio sin crear/confirmar nada.
            status, snoozed = d.request(
                "POST", "/api/reliability/external-copy/snooze",
                {"days": 14})
            self.assertEqual(status, 200, snoozed)
            status, out = d.request("GET", "/api/reliability")
            self.assertIsNotNone(out["external_copy"]["snoozed_until"])
            self.assertFalse(out["external_copy"]["reminder"])
            # Ajustes validados.
            status, err = d.request(
                "PUT", "/api/reliability/settings",
                {"integrity_interval_days": 0})
            self.assertEqual(status, 400, err)
            status, out = d.request(
                "PUT", "/api/reliability/settings",
                {"integrity_interval_days": 3,
                 "integrity_sample_objects": 16})
            self.assertEqual(status, 200, out)
            self.assertEqual(
                out["settings"]["integrity_interval_days"], 3)

    def test_confirm_requires_evidence(self):
        with TempDrive() as d:
            d.upload(name="a.txt", content=b"datos" * 100)
            status, pkg = d.request("POST", "/api/backups", {})
            self.assertEqual(status, 201, pkg)
            # Sin evidencia: 422 y nada confirmado.
            status, err = d.request(
                "POST", f"/api/backups/{pkg['id']}/confirm", {})
            self.assertEqual((status, err["code"]),
                             (422, "backup_evidence_required"))
            # Evidencia que no coincide: 422.
            bad = evidence(pkg)
            bad["evidence"]["sha256"] = "0" * 64
            status, err = d.request(
                "POST", f"/api/backups/{pkg['id']}/confirm", bad)
            self.assertEqual((status, err["code"]),
                             (422, "backup_evidence_mismatch"))
            # Sin reconocimiento externo: 422.
            noack = evidence(pkg)
            noack["evidence"]["external_copy_ack"] = False
            status, err = d.request(
                "POST", f"/api/backups/{pkg['id']}/confirm", noack)
            self.assertEqual(status, 422, err)
            status, stats = d.request("GET", "/api/stats")
            self.assertIsNone(stats["last_confirmed_backup_at"])
            # Con evidencia correcta confirma y la registra.
            status, confirmed = d.request(
                "POST", f"/api/backups/{pkg['id']}/confirm",
                evidence(pkg))
            self.assertEqual(status, 200, confirmed)
            self.assertTrue(confirmed["confirmed"])
            status, got = d.request("GET", f"/api/backups/{pkg['id']}")
            self.assertEqual(
                got["backup"]["confirm_evidence_type"],
                "verified_download")
            self.assertEqual(
                got["backup"]["confirm_destination_label"],
                "disco USB casa")
            # Idempotente sin evidencia (ya confirmado).
            status, again = d.request(
                "POST", f"/api/backups/{pkg['id']}/confirm", {})
            self.assertEqual(status, 200, again)
            self.assertTrue(again["already_confirmed"])

    def test_integrity_modes_and_corruption_detected_not_deleted(self):
        with TempDrive() as d:
            for i in range(5):
                d.upload(name=f"f{i}.txt",
                         content=f"contenido-{i}-".encode() * 80)
            status, run = d.request(
                "POST", "/api/reliability/integrity/run",
                {"mode": "full"})
            self.assertEqual(status, 200, run)
            self.assertEqual(run["status"], "ok")
            self.assertEqual(run["checked_objects"], 5)
            self.assertTrue(run["db_ok"])
            # Muestra rotativa: cursor avanza entre pasadas.
            d.request("PUT", "/api/reliability/settings",
                      {"integrity_sample_objects": 8})
            status, run1 = d.request(
                "POST", "/api/reliability/integrity/run",
                {"mode": "sample"})
            self.assertEqual(run1["checked_objects"], 5)
            status, err = d.request(
                "POST", "/api/reliability/integrity/run",
                {"mode": "inventado"})
            self.assertEqual(status, 400, err)
            # Corromper un objeto en el temporal de test: se detecta
            # y NO se borra el archivo del catálogo.
            app = d.server.drive_app
            with app.db.connect() as conn:
                row = conn.execute(
                    "SELECT id, object_path FROM files LIMIT 1"
                ).fetchone()
            obj = Path(row["object_path"])
            original = obj.read_bytes()
            obj.write_bytes(b"X" * len(original))
            try:
                status, run = d.request(
                    "POST", "/api/reliability/integrity/run",
                    {"mode": "full"})
                self.assertEqual(run["status"], "problems")
                self.assertEqual(run["corrupt_count"], 1)
                status, files = d.request("GET", "/api/files")
                self.assertEqual(len(files["files"]), 5)
            finally:
                obj.write_bytes(original)
            status, run = d.request(
                "POST", "/api/reliability/integrity/run",
                {"mode": "quick"})
            self.assertEqual(run["status"], "ok")

    def test_restore_rehearsal_temporal_only(self):
        with TempDrive() as d:
            d.upload(name="a.txt", content=b"ensayo" * 200)
            d.upload(name="b.txt", content=b"otro" * 200)
            status, pkg = d.request("POST", "/api/backups", {})
            self.assertEqual(status, 201, pkg)
            status, out = d.request(
                "POST", f"/api/backups/{pkg['id']}/restore-rehearsal",
                {})
            self.assertEqual(status, 200, out)
            self.assertTrue(out["verified"], out)
            self.assertTrue(out["dry_run"])
            self.assertEqual(out["files"], 2)
            self.assertEqual(out["objects_verified"], 2)
            self.assertEqual(out["catalog"]["secret_tables"], [])
            self.assertTrue(out["catalog"]["integrity_ok"])
            self.assertIn("no se han tocado", out["destination"])
            # El catálogo real sigue igual y sin confirmar.
            status, stats = d.request("GET", "/api/stats")
            self.assertEqual(stats["files"], 2)
            self.assertIsNone(stats["last_confirmed_backup_at"])
            status, err = d.request(
                "POST", "/api/backups/no-existe/restore-rehearsal", {})
            self.assertEqual(status, 404, err)

    def test_migration_export_verify_no_secrets(self):
        with TempDrive() as d:
            d.upload(name="a.txt", content=b"migra" * 100)
            status, manifest = d.request(
                "GET", "/api/reliability/migration/export")
            self.assertEqual(status, 200, manifest)
            self.assertEqual(manifest["format"],
                             "neststore-migration-v1")
            self.assertFalse(manifest["contains_secret"])
            blob = json.dumps(manifest)
            for forbidden in ("token", "passphrase", "server_id",
                              "object_path"):
                self.assertNotIn(forbidden, blob)
            self.assertEqual(manifest["counts"]["live_files"], 1)
            status, verified = d.request(
                "POST", "/api/reliability/migration/import/verify",
                {"manifest": manifest})
            self.assertEqual(status, 200, verified)
            self.assertTrue(verified["verified"])
            self.assertTrue(verified["digest_match"])
            self.assertEqual(verified["missing_count"], 0)
            # Manifiesto con un objeto que no está: no verificado.
            manifest["object_hashes"].append("f" * 64)
            status, verified = d.request(
                "POST", "/api/reliability/migration/import/verify",
                {"manifest": manifest})
            self.assertFalse(verified["verified"])
            self.assertEqual(verified["missing_count"], 1)
            status, err = d.request(
                "POST", "/api/reliability/migration/import/verify",
                {"manifest": {"format": "otro"}})
            self.assertEqual(status, 400, err)

    def test_expansion_detection_and_plan_moves_nothing(self):
        with TempDrive() as d:
            d.upload(name="a.txt", content=b"expansion" * 50)
            app = d.server.drive_app
            with tempfile.TemporaryDirectory() as tmp:
                volume = Path(tmp) / "SD-FAKE"
                volume.mkdir()
                app.reliability._expansion_candidates = [volume]
                status, out = d.request(
                    "GET", "/api/reliability/expansion")
                self.assertEqual(status, 200, out)
                self.assertEqual(len(out["volumes"]), 1)
                vol = out["volumes"][0]
                self.assertEqual(vol["label"], "SD-FAKE")
                self.assertGreater(vol["free_bytes"], 0)
                self.assertFalse(vol["contains_current_data"])
                status, plan = d.request(
                    "POST", "/api/reliability/expansion/plan",
                    {"label": "SD-FAKE",
                     "quota_bytes": 10 * 1024 * 1024})
                self.assertEqual(status, 200, plan)
                self.assertTrue(plan["dry_run"])
                self.assertTrue(plan["steps"])
                # Nada se ha movido al volumen.
                self.assertEqual(list(volume.iterdir()), [])
                # Cuota imposible rechazada.
                status, err = d.request(
                    "POST", "/api/reliability/expansion/plan",
                    {"label": "SD-FAKE",
                     "quota_bytes": vol["total_bytes"] + 1024**3})
                self.assertEqual(status, 422, err)
                status, err = d.request(
                    "POST", "/api/reliability/expansion/plan",
                    {"label": "NO-EXISTE"})
                self.assertEqual(status, 404, err)

    def test_health_alerts_from_injected_sensors(self):
        with TempDrive() as d:
            d.upload(name="a.txt", content=b"salud" * 50)
            app = d.server.drive_app
            with tempfile.TemporaryDirectory() as tmp:
                sys_root = Path(tmp) / "sys"
                battery = (sys_root / "class" / "power_supply"
                           / "battery")
                battery.mkdir(parents=True)
                (battery / "type").write_text("Battery")
                (battery / "capacity").write_text("12")
                (battery / "status").write_text("Discharging")
                (battery / "temp").write_text("410")
                zone = sys_root / "class" / "thermal" / "thermal_zone0"
                zone.mkdir(parents=True)
                (zone / "type").write_text("cpu")
                (zone / "temp").write_text("58000")
                app.reliability.sys_root = sys_root
                status, out = d.request("GET", "/api/reliability")
                self.assertEqual(status, 200, out)
                self.assertEqual(out["health"]["battery"]["percent"],
                                 12)
                self.assertEqual(
                    out["health"]["thermal"]["hottest_c"], 58.0)
                codes = {a["code"] for a in out["alerts"]}
                self.assertIn("battery_low", codes)
                self.assertIn("temperature_high", codes)
                # Con batería baja/calor no se ejecuta la muestra
                # oportunista aunque esté vencida.
                self.assertFalse(out["integrity"]["ran_now"])


if __name__ == "__main__":
    unittest.main()
