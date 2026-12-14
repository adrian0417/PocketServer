"""Bloque C1 (1.19.0): similares, OCR/FTS5, etiquetas, salud."""
from __future__ import annotations

import sqlite3
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_server import TempDrive  # noqa: E402

from redmi_drive.analysis import (dhash64, fts_match_query,  # noqa: E402
                                 group_similar, hamming, normalize_label)
from redmi_drive.db import Database  # noqa: E402
from redmi_drive.metrics import MetricsRegistry  # noqa: E402


def upload_image(d, name, content):
    file, _ = d.upload(name=name, folder="Pictures/Camera",
                       content=content, mime="image/jpeg")
    return file


class PureAnalysisTests(unittest.TestCase):
    def test_dhash_and_grouping_bands(self):
        flat = [[100] * 9 for _ in range(8)]
        gradient = [[255 - x * 20 for x in range(9)] for _ in range(8)]
        self.assertEqual(dhash64(flat), 0)
        self.assertEqual(dhash64(gradient), 2**64 - 1)
        self.assertEqual(hamming(0, 0b111), 3)
        items = [("a", 0), ("b", 0b101), ("c", 2**64 - 1),
                 ("d", (2**64 - 1) ^ 0b11), ("e", 0xAAAAAAAAAAAAAAAA)]
        groups = group_similar(items, threshold=6)
        self.assertEqual(sorted(map(sorted, groups)),
                         [["a", "b"], ["c", "d"]])
        # Umbral conservador: distancia 7 no agrupa con 6.
        self.assertEqual(group_similar([("a", 0), ("b", 0x7F)], 6), [])
        # Sin encadenamiento: a~b y b~c pero a lejos de c no fusiona
        # los tres (clustering por líder, distancia al líder manda).
        chain = [("a", 0), ("b", 0b111111), ("c", 0b111111111111)]
        groups = group_similar(chain, threshold=6)
        self.assertEqual(groups, [["a", "b"]])

    def test_fts_query_sanitizes_and_labels_translate(self):
        self.assertEqual(fts_match_query('factura " OR *'),
                         '"factura"* AND "OR"*')
        self.assertIsNone(fts_match_query("a *"))
        self.assertEqual(normalize_label("Dog"), "perro")
        self.assertEqual(normalize_label("Beach"), "playa")
        self.assertIsNone(normalize_label("  "))


class AnalysisHttpTests(unittest.TestCase):
    def test_similar_groups_exclude_exact_and_trash_keeps_keeper(self):
        with TempDrive() as d:
            a = upload_image(d, "rafaga1.jpg", b"a" * 500)
            b = upload_image(d, "rafaga2.jpg", b"b" * 400)
            # Exacto de a: mismo contenido, otro nombre.
            exact, _ = d.upload(name="copia.jpg", folder="Pictures",
                                content=b"a" * 500, mime="image/jpeg")
            far = upload_image(d, "otra.jpg", b"c" * 300)
            for path in ("/api/analysis/status", "/api/cleanup/similar",
                         "/api/analysis/pending?kind=ocr"):
                self.assertEqual(d.request("GET", path, auth=False)[0],
                                 401, path)
            status, pending = d.request(
                "GET", "/api/analysis/pending?kind=phash&limit=2")
            self.assertEqual(status, 200, pending)
            self.assertEqual(len(pending["files"]), 2)
            self.assertIsNotNone(pending["next_cursor"])
            results = [
                {"sha256": a["sha256"], "kind": "phash",
                 "phash": "0000000000000000"},
                {"sha256": b["sha256"], "kind": "phash",
                 "phash": "0000000000000007"},
                {"sha256": far["sha256"], "kind": "phash",
                 "phash": "ffffffffffffffff"},
            ]
            status, out = d.request("POST", "/api/analysis/results",
                                    {"results": results})
            self.assertEqual((status, out["accepted"]), (200, 3), out)
            # Idempotente: reenviar no duplica ni rompe.
            status, out = d.request("POST", "/api/analysis/results",
                                    {"results": results})
            self.assertEqual(out["accepted"], 3)
            status, sim = d.request("GET", "/api/cleanup/similar")
            self.assertEqual(status, 200, sim)
            self.assertEqual(sim["summary"]["similar_groups"], 1)
            self.assertFalse(sim["summary"]["exact_duplicates_included"])
            group = sim["similar_groups"][0]
            ids = {f["id"] for f in group["files"]}
            self.assertEqual(len(ids), 2)  # exacto colapsado a 1 repr.
            self.assertTrue(ids & {a["id"], exact["id"]})
            self.assertFalse({a["id"], exact["id"]} <= ids)
            repr_file = next(f for f in group["files"]
                             if f["sha256"] == a["sha256"])
            self.assertEqual(repr_file["exact_copies"], 2)
            keeper = group["keeper_file_id"]
            trash = group["suggested_trash_ids"]
            self.assertEqual(len(trash), 1)
            # Sin keeper o con keeper en la selección: rechazado.
            status, _ = d.request("POST", "/api/cleanup/actions", {
                "action": "trash_similar", "confirm": True,
                "file_ids": trash})
            self.assertEqual(status, 400)
            status, _ = d.request("POST", "/api/cleanup/actions", {
                "action": "trash_similar", "confirm": True,
                "file_ids": trash + [keeper], "keep_file_id": keeper})
            self.assertEqual(status, 400)
            status, out = d.request("POST", "/api/cleanup/actions", {
                "action": "trash_similar", "confirm": True,
                "file_ids": trash, "keep_file_id": keeper})
            self.assertEqual((status, out["affected"], out["purged"]),
                             (200, 1, 0), out)
            # Restaurable: papelera lógica, nunca purga.
            status, out = d.request("POST", "/api/cleanup/actions", {
                "action": "restore_files", "confirm": True,
                "file_ids": trash})
            self.assertEqual(out["affected"], 1)

    def test_ocr_fts_search_snippet_and_labels_editable(self):
        with TempDrive() as d:
            doc = upload_image(d, "captura.jpg", b"d" * 600)
            other = upload_image(d, "playa.jpg", b"e" * 600)
            status, out = d.request("POST", "/api/analysis/results", {
                "results": [
                    {"sha256": doc["sha256"], "kind": "ocr",
                     "text": "Factura número 1234 total 56 euros"},
                    {"sha256": other["sha256"], "kind": "labels",
                     "labels": [
                         {"label": "Beach", "confidence": 0.92},
                         {"label": "Sky", "confidence": 0.4},
                         {"label": "Dog", "confidence": 0.8}]},
                ]})
            self.assertEqual(out["accepted"], 2, out)
            status, found = d.request("GET", "/api/search?q=factura")
            self.assertEqual(status, 200, found)
            self.assertEqual([f["id"] for f in found["files"]],
                             [doc["id"]])
            self.assertIn("Factura", found["files"][0]["ocr_snippet"])
            self.assertIn("ocr", found["files"][0]["matched_in"])
            # Sin acento también (remove_diacritics / fold).
            status, found = d.request("GET", "/api/search?q=numero")
            self.assertEqual([f["id"] for f in found["files"]],
                             [doc["id"]])
            # Etiqueta automática en español, buscable; la de baja
            # confianza (Sky 0.4) no se sugiere.
            status, found = d.request("GET", "/api/search?q=playa")
            self.assertIn(other["id"],
                          [f["id"] for f in found["files"]])
            status, detail = d.request(
                "GET", f"/api/files/{other['id']}/analysis")
            labels = {l["label"]: l for l in detail["auto_labels"]}
            self.assertEqual(set(labels), {"playa", "perro"})
            self.assertEqual(labels["playa"]["status"], "suggested")
            # Rechazar perro: deja de buscarse y no resucita al
            # reenviar el mismo resultado del modelo.
            status, detail = d.request(
                "POST", f"/api/files/{other['id']}/auto-labels",
                {"label": "perro", "decision": "rejected"})
            self.assertEqual(status, 200, detail)
            d.request("POST", "/api/analysis/results", {"results": [
                {"sha256": other["sha256"], "kind": "labels",
                 "labels": [{"label": "Dog", "confidence": 0.95}]}]})
            status, detail = d.request(
                "GET", f"/api/files/{other['id']}/analysis")
            labels = {l["label"]: l["status"]
                      for l in detail["auto_labels"]}
            self.assertEqual(labels["perro"], "rejected")
            status, found = d.request("GET", "/api/search?q=perro")
            self.assertNotIn(other["id"],
                             [f["id"] for f in found["files"]])
            # Aceptar playa + etiqueta manual propia.
            d.request("POST", f"/api/files/{other['id']}/auto-labels",
                      {"label": "playa", "decision": "accepted"})
            status, detail = d.request(
                "POST", f"/api/files/{other['id']}/auto-labels",
                {"label": "verano", "decision": "accepted"})
            labels = {l["label"]: l["status"]
                      for l in detail["auto_labels"]}
            self.assertEqual(labels["playa"], "accepted")
            self.assertEqual(labels["verano"], "accepted")
            # Estado/progreso coherente.
            status, st = d.request("GET", "/api/analysis/status")
            self.assertEqual(st["kinds"]["ocr"]["done"], 1)
            self.assertEqual(st["kinds"]["labels"]["done"], 1)
            self.assertIn("fts5", st)

    def test_pending_error_attempts_and_validation(self):
        with TempDrive() as d:
            img = upload_image(d, "x.jpg", b"f" * 100)
            for _ in range(3):
                d.request("POST", "/api/analysis/results", {"results": [
                    {"sha256": img["sha256"], "kind": "ocr",
                     "status": "error", "error": "boom"}]})
            status, pending = d.request(
                "GET", "/api/analysis/pending?kind=ocr")
            self.assertEqual(pending["files"], [])  # 3 intentos: fuera
            status, _ = d.request("GET", "/api/analysis/pending?kind=x")
            self.assertEqual(status, 400)
            status, out = d.request("POST", "/api/analysis/results",
                                    {"results": [
                                        {"sha256": "nope", "kind": "ocr",
                                         "text": "hola"}]})
            self.assertEqual(out["rejected"], 1)

    def test_diagnostics_health_panel_and_metrics_p95(self):
        with TempDrive() as d:
            upload_image(d, "x.jpg", b"g" * 100)
            status, diag = d.request("GET", "/api/diagnostics")
            self.assertEqual(status, 200, diag)
            self.assertEqual(diag["schema_version"], 19)
            self.assertIn("disk_free_bytes", diag["health"])
            self.assertIn("db_bytes", diag["health"])
            self.assertIn("battery", diag["health"])  # puede ser null
            self.assertIn("analysis", diag)
            self.assertIn("throughput", diag["metrics"])
            blob = str(diag)
            self.assertNotIn("test-token", blob)
        m = MetricsRegistry(clock=lambda: 100.0)
        for ms in range(1, 101):
            m.record("GET", "/api/search", 200, ms, 10)
        route = m.snapshot()["routes"][0]
        self.assertEqual(route["p50_ms"], 50.0)
        self.assertEqual(route["p95_ms"], 95.0)

    def test_migration_v11_idempotent(self):
        with TempDrive() as d:
            db = Database(d.config)
            db.migrate()
            db.migrate()
            conn = sqlite3.connect(d.config.db_path)
            tables = {r[0] for r in conn.execute(
                "SELECT name FROM sqlite_master WHERE type='table'")}
            conn.close()
            self.assertIn("analysis_results", tables)
            self.assertIn("auto_labels", tables)


if __name__ == "__main__":
    unittest.main()
