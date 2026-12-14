"""v1.8.0: bulk trash/restore/purge + resumen de papelera.

Contrato: POST /api/files/bulk/trash|restore|purge y GET /api/trash,
autenticados con scope drive (token de dispositivo o frase maestra,
igual que trash/restore/purge individual). Transaccionales e
idempotentes, sin auto-purga: vaciar es un paso manual separado y la
purga física respeta refcount por SHA y por ruta en cualquier columna.
"""
from __future__ import annotations

import sys
import threading
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from test_server import TempDrive  # noqa: E402
from test_security import full_request, pair  # noqa: E402

from redmi_drive.http.web import INDEX_HTML  # noqa: E402


def db(drive):
    return drive.server.drive_app.db


class BulkTrashTests(unittest.TestCase):
    def test_trash_all_restore_all_counts_bytes_idempotent(self):
        with TempDrive() as d:
            a, _ = d.upload("a.txt", "Docs", b"a" * 100)
            b, _ = d.upload("b.txt", "Docs/Sub", b"b" * 250)
            c, _ = d.upload("c.txt", "", b"c" * 50)
            # Uno ya en papelera con antigüedad conocida: trash_all no
            # debe resetear su deleted_at.
            d.request("DELETE", f"/api/files/{c['id']}")
            with db(d).connect() as conn:
                conn.execute("UPDATE files SET deleted_at=1000 WHERE id=?",
                             (c["id"],))

            status, summary = d.request("GET", "/api/trash")
            self.assertEqual(status, 200)
            self.assertEqual(summary["trashed_files"], 1)
            self.assertEqual(summary["logical_bytes"], 50)
            self.assertEqual(summary["trash_only_physical_bytes"], 50)
            self.assertEqual(summary["oldest_deleted_at"], 1000)
            self.assertGreater(summary["oldest_age_seconds"], 0)
            self.assertEqual(summary["retention"],
                             {"auto_purge": False, "mode": "manual"})

            status, result = d.request("POST", "/api/files/bulk/trash",
                                       {"confirm": True})
            self.assertEqual(status, 200, result)
            self.assertEqual(result["action"], "trash_all")
            self.assertEqual(result["affected_files"], 2)
            self.assertEqual(result["logical_bytes"], 350)
            self.assertEqual(result["already_trashed_files"], 1)
            self.assertEqual(result["trashed_files"], 3)
            self.assertEqual(result["trashed_logical_bytes"], 400)
            self.assertEqual(result["live_files"], 0)

            # Idempotente: segunda llamada, 200 y cero afectados.
            status, again = d.request("POST", "/api/files/bulk/trash", raw=b"")
            self.assertEqual((status, again["affected_files"]), (200, 0))
            self.assertEqual(again["logical_bytes"], 0)

            status, listed = d.request("GET", "/api/files?trashed=true&limit=10")
            self.assertEqual(len(listed["files"]), 3)
            by_id = {f["id"]: f for f in listed["files"]}
            self.assertEqual(by_id[c["id"]]["deleted_at"], 1000)
            self.assertGreater(by_id[c["id"]]["trashed_age_seconds"], 0)
            self.assertEqual(d.request("GET", "/api/files")[1]["files"], [])
            # Nada físico se ha borrado y las carpetas siguen ahí.
            status, stats = d.request("GET", "/api/stats")
            self.assertEqual(stats["trashed_files"], 3)
            self.assertEqual(stats["trashed_logical_bytes"], 400)
            self.assertEqual(stats["trashed_only_physical_bytes"], 400)
            self.assertEqual(stats["trashed_oldest_deleted_at"], 1000)
            self.assertFalse(stats["trash_auto_purge"])
            self.assertGreaterEqual(stats["folders"], 2)

            status, restored = d.request("POST", "/api/files/bulk/restore",
                                         raw=b"")
            self.assertEqual(status, 200, restored)
            self.assertEqual(restored["affected_files"], 3)
            self.assertEqual(restored["logical_bytes"], 400)
            self.assertEqual(restored["live_files"], 3)
            self.assertEqual(restored["trashed_files"], 0)
            status, again = d.request("POST", "/api/files/bulk/restore",
                                      raw=b"")
            self.assertEqual((status, again["affected_files"]), (200, 0))
            # Contenido íntegro tras el ciclo completo.
            for record, content in ((a, b"a" * 100), (b, b"b" * 250),
                                    (c, b"c" * 50)):
                status, downloaded = d.request(
                    "GET", f"/api/files/{record['id']}/download")
                self.assertEqual((status, downloaded), (200, content))

    def test_purge_trash_refcount_dedup_shared_paths_and_untouched(self):
        with TempDrive() as d:
            shared = b"s" * 300
            live, _ = d.upload("vivo.txt", "Docs", shared)
            dedup, is_dedup = d.upload("copia.txt", "Docs", shared)
            self.assertTrue(is_dedup)
            unique, _ = d.upload("unico.txt", "Docs", b"u" * 120)
            # Backup previo: el paquete y su fila no se tocan al purgar;
            # solo desaparecen los backup_items de los purgados.
            status, backup = d.request("POST", "/api/backups", raw=b"")
            self.assertEqual(status, 201, backup)
            paired = pair(d, "realme")
            folders_before = d.request("GET", "/api/stats")[1]["folders"]

            # Derivados: uno único del archivo único y una ruta
            # compartida cross-column (thumb del vivo = preview del
            # que se purgará) que debe sobrevivir.
            deriv_dir = d.config.derivatives_dir
            unique_thumb = deriv_dir / "unico-thumb.webp"
            unique_thumb.write_bytes(b"t" * 40)
            shared_deriv = deriv_dir / "compartido.webp"
            shared_deriv.write_bytes(b"d" * 60)
            with db(d).connect() as conn:
                conn.execute("UPDATE files SET thumb_path=? WHERE id=?",
                             (str(unique_thumb), unique["id"]))
                conn.execute("UPDATE files SET preview_path=? WHERE id=?",
                             (str(shared_deriv), unique["id"]))
                conn.execute("UPDATE files SET thumb_path=? WHERE id=?",
                             (str(shared_deriv), live["id"]))
                object_paths = {
                    row[0]: row[1] for row in conn.execute(
                        "SELECT id, object_path FROM files")}

            d.request("DELETE", f"/api/files/{dedup['id']}")
            d.request("DELETE", f"/api/files/{unique['id']}")
            status, summary = d.request("GET", "/api/trash")
            self.assertEqual(summary["trashed_files"], 2)
            self.assertEqual(summary["logical_bytes"], 420)
            # Solo el objeto único está solo en papelera (300 compartido
            # con el vivo no cuenta).
            self.assertEqual(summary["trash_only_physical_bytes"], 120)

            status, result = d.request("POST", "/api/files/bulk/purge",
                                       {"confirm": True})
            self.assertEqual(status, 200, result)
            self.assertEqual(result["action"], "purge_trash")
            self.assertEqual(result["affected_files"], 2)
            self.assertEqual(result["logical_bytes"], 420)
            self.assertEqual(result["objects_deleted"], 1)
            self.assertEqual(result["objects_retained"], 1)
            self.assertEqual(result["derivatives_deleted"], 1)
            self.assertEqual(result["derivatives_retained"], 1)
            self.assertEqual(result["physical_bytes_freed"], 120)
            self.assertEqual(result["derivative_bytes_freed"], 40)
            self.assertEqual(result["total_bytes_freed"], 160)
            self.assertEqual(result["physical_delete_failures"], 0)
            self.assertEqual(result["live_files"], 1)
            self.assertEqual(result["trashed_files"], 0)

            # Físico: objeto único y derivado único fuera; objeto
            # compartido y derivado compartido intactos.
            self.assertFalse(Path(object_paths[unique["id"]]).exists())
            self.assertTrue(Path(object_paths[live["id"]]).exists())
            self.assertFalse(unique_thumb.exists())
            self.assertTrue(shared_deriv.exists())
            status, downloaded = d.request(
                "GET", f"/api/files/{live['id']}/download")
            self.assertEqual((status, downloaded), (200, shared))
            self.assertEqual(d.request("GET", f"/api/files/{unique['id']}")[0],
                             404)

            # Carpetas, backup (fila + paquete) y dispositivo intactos.
            self.assertEqual(d.request("GET", "/api/stats")[1]["folders"],
                             folders_before)
            status, got_backup = d.request("GET", f"/api/backups/{backup['id']}")
            self.assertEqual(status, 200)
            self.assertTrue(got_backup["backup"]["package_available"])
            with db(d).connect() as conn:
                items = conn.execute(
                    "SELECT file_id FROM backup_items").fetchall()
                devices = conn.execute(
                    "SELECT COUNT(*) FROM devices").fetchone()[0]
                audit = conn.execute(
                    "SELECT event, detail FROM audit_log "
                    "WHERE event='bulk_purge_trash'").fetchall()
            self.assertEqual([row[0] for row in items], [live["id"]])
            self.assertEqual(devices, 1)
            self.assertEqual(len(audit), 1)
            self.assertIn("files=2", audit[0][1])
            self.assertNotIn(paired["token"], audit[0][1])

            # Idempotente sobre papelera vacía.
            status, again = d.request("POST", "/api/files/bulk/purge", raw=b"")
            self.assertEqual(status, 200)
            self.assertEqual(again["affected_files"], 0)
            self.assertEqual(again["total_bytes_freed"], 0)

    def test_purge_only_trashed_and_full_cycle(self):
        with TempDrive() as d:
            keep, _ = d.upload("keep.txt", "", b"k" * 10)
            drop, _ = d.upload("drop.txt", "", b"x" * 20)
            d.request("DELETE", f"/api/files/{drop['id']}")
            status, result = d.request("POST", "/api/files/bulk/purge",
                                       raw=b"")
            self.assertEqual(result["affected_files"], 1)
            self.assertEqual(result["physical_bytes_freed"], 20)
            status, downloaded = d.request(
                "GET", f"/api/files/{keep['id']}/download")
            self.assertEqual((status, downloaded), (200, b"k" * 10))
            # trash_all + purge vacía el Drive de archivos (no carpetas).
            d.request("POST", "/api/files/bulk/trash", raw=b"")
            status, result = d.request("POST", "/api/files/bulk/purge",
                                       raw=b"")
            self.assertEqual(result["affected_files"], 1)
            self.assertEqual(result["live_files"], 0)
            self.assertEqual(d.request("GET", "/api/trash")[1]["trashed_files"],
                             0)

    def test_auth_scopes_device_token_and_payload_guard(self):
        with TempDrive() as d:
            record, _ = d.upload("a.txt", "", b"hola")
            for method, path in (("GET", "/api/trash"),
                                 ("POST", "/api/files/bulk/trash"),
                                 ("POST", "/api/files/bulk/restore"),
                                 ("POST", "/api/files/bulk/purge")):
                status, _h, _b, _p = full_request(
                    d, method, path, raw=b"" if method == "POST" else None)
                self.assertEqual(status, 401, path)
                status, _h, _b, _p = full_request(
                    d, method, path, token="no-valido",
                    raw=b"" if method == "POST" else None)
                self.assertEqual(status, 401, path)

            # Filtros en el cuerpo: 400 y sin efecto (nunca aplicar un
            # bulk creyendo que va acotado).
            for payload in ({"folder": "Docs"}, {"ids": [record["id"]]},
                            {"confirm": False}, {"older_than_days": 30}):
                status, err = d.request("POST", "/api/files/bulk/trash",
                                        payload)
                self.assertEqual(status, 400, payload)
                self.assertEqual(err["code"], "bulk_filters_not_supported")
            self.assertEqual(
                d.request("GET", f"/api/files/{record['id']}")[1]
                ["file"]["trashed"], False)

            # Token de dispositivo (scope drive) opera igual que el
            # CRUD individual: trash/restore/purge en bloque.
            token = pair(d, "realme")["token"]
            status, _h, _b, result = full_request(
                d, "POST", "/api/files/bulk/trash", token=token,
                payload={"confirm": True})
            self.assertEqual((status, result["affected_files"]), (200, 1))
            status, _h, _b, result = full_request(
                d, "POST", "/api/files/bulk/restore", token=token, raw=b"")
            self.assertEqual((status, result["affected_files"]), (200, 1))
            full_request(d, "POST", "/api/files/bulk/trash", token=token,
                         raw=b"")
            status, _h, _b, result = full_request(
                d, "POST", "/api/files/bulk/purge", token=token, raw=b"")
            self.assertEqual((status, result["affected_files"]), (200, 1))
            status, _h, _b, summary = full_request(
                d, "GET", "/api/trash", token=token)
            self.assertEqual((status, summary["trashed_files"]), (200, 0))

    def test_concurrent_bulk_calls_are_idempotent_in_total(self):
        with TempDrive() as d:
            for i in range(10):
                d.upload(f"f{i}.txt", "", f"contenido-{i}".encode())
            results, errors = [], []

            def call(path):
                try:
                    status, result = d.request("POST", path, raw=b"")
                    results.append((status, result["affected_files"]))
                except Exception as exc:  # pragma: no cover
                    errors.append(exc)

            threads = [threading.Thread(
                target=call, args=("/api/files/bulk/trash",))
                for _ in range(4)]
            for t in threads:
                t.start()
            for t in threads:
                t.join(timeout=10)
            self.assertEqual(errors, [])
            self.assertTrue(all(s == 200 for s, _ in results))
            self.assertEqual(sum(n for _s, n in results), 10)

            results.clear()
            threads = [threading.Thread(
                target=call, args=("/api/files/bulk/purge",))
                for _ in range(4)]
            for t in threads:
                t.start()
            for t in threads:
                t.join(timeout=10)
            self.assertEqual(errors, [])
            self.assertEqual(sum(n for _s, n in results), 10)
            self.assertEqual(d.request("GET", "/api/trash")[1]["trashed_files"],
                             0)

    def test_empty_drive_and_web_bulk_controls(self):
        with TempDrive() as d:
            for path in ("/api/files/bulk/trash", "/api/files/bulk/restore",
                         "/api/files/bulk/purge"):
                status, result = d.request("POST", path, raw=b"")
                self.assertEqual((status, result["affected_files"]), (200, 0),
                                 path)
            status, summary = d.request("GET", "/api/trash")
            self.assertEqual(summary["trashed_files"], 0)
            self.assertIsNone(summary["oldest_deleted_at"])
            self.assertIsNone(summary["oldest_age_seconds"])
            status, health = d.request("GET", "/health", auth=False)
            self.assertEqual(health["version"], "1.34.0")
        for needle in ("/api/trash", "/api/files/bulk/", "trashAll",
                       "restoreAll", "purgeTrash", "Vaciar papelera"):
            self.assertIn(needle, INDEX_HTML)


if __name__ == "__main__":
    unittest.main()
