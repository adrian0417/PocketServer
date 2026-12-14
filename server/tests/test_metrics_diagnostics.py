"""1.16.0 refactor: métricas locales, diagnóstico e índices v10."""
from __future__ import annotations
import sys, unittest
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_server import TempDrive
from redmi_drive.metrics import MetricsRegistry, route_template

class MetricsTests(unittest.TestCase):
    def test_route_template_hides_ids_and_tokens(self):
        self.assertEqual(route_template("/s/AbC1234567890tokenXYZ_-/download"), "/s/{id}/download")
        self.assertEqual(route_template("/api/files/123e4567-e89b-12d3-a456-426614174000/download"),
                         "/api/files/{id}/download")
        self.assertEqual(route_template("/api/home"), "/api/home")
        self.assertEqual(route_template("/api/files/42/versions/7/download"),
                         "/api/files/{id}/versions/{id}/download")

    def test_registry_aggregates_and_budgets(self):
        m = MetricsRegistry(clock=lambda: 100.0)
        m.record("GET", "/api/home", 200, 10, 100)
        m.record("GET", "/api/home", 500, 30, 50)
        snap = m.snapshot()
        self.assertEqual((snap["requests"], snap["errors"], snap["response_bytes"]), (2, 1, 150))
        route = snap["routes"][0]
        self.assertEqual((route["avg_ms"], route["max_ms"], route["budget_ms"], route["over_budget"]),
                         (20.0, 30.0, 300, False))

    def test_diagnostics_requires_auth_and_has_no_secrets(self):
        with TempDrive() as d:
            status, _ = d.request("GET", "/api/diagnostics", auth=False)
            self.assertEqual(status, 401)
            d.upload()
            status, diag = d.request("GET", "/api/diagnostics")
            self.assertEqual(status, 200, diag)
            self.assertEqual(diag["server_version"], "1.35.2")
            self.assertEqual(diag["schema_version"], 19)
            self.assertEqual(diag["catalog"]["live_files"], 1)
            routes = {r["route"] for r in diag["metrics"]["routes"]}
            self.assertIn("POST /api/uploads", routes)
            blob = str(diag)
            self.assertNotIn("test-token", blob)
            self.assertNotIn("127.0.0.1", blob)

    def test_v10_covering_indexes_exist(self):
        with TempDrive() as d:
            import sqlite3
            conn = sqlite3.connect(d.config.db_path)
            names = {r[0] for r in conn.execute(
                "SELECT name FROM sqlite_master WHERE type='index'")}
            conn.close()
            for name in ("idx_files_live_sha_cover", "idx_files_trash_cover",
                         "idx_files_counts_cover", "idx_versions_sha_cover"):
                self.assertIn(name, names)

if __name__ == "__main__":
    unittest.main()
