"""v1.15.0 Más Drive 3B: versiones, etiquetas/comentarios,
duplicados/limpieza, manifiesto offline y backups (schema v9)."""
from __future__ import annotations

import hashlib
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "tools"))

from test_server import TempDrive  # noqa: E402
from test_albums_timeline import make_album  # noqa: E402

from redmi_drive.config import Config  # noqa: E402
from redmi_drive.db import Database  # noqa: E402
import restore_backup  # noqa: E402


def upload(drive, name, folder, content, mime="text/plain", **extra):
    sha = hashlib.sha256(content).hexdigest()
    payload = {"name": name, "folder": folder, "mime": mime,
               "size": len(content), "sha256": sha, **extra}
    status, init = drive.request("POST", "/api/uploads", payload)
    assert status == 201, init
    if init.get("deduplicated"):
        return init["file"], init
    upload_id = init["upload_id"]
    status, patched = drive.request(
        "PATCH", f"/api/uploads/{upload_id}", raw=content,
        headers={"Upload-Offset": "0"})
    assert status == 200, patched
    status, done = drive.request(
        "POST", f"/api/uploads/{upload_id}/complete", raw=b"")
    assert status == 201, done
    return done["file"], done


class VersionTests(unittest.TestCase):
    def test_manual_same_name_versions_auto_and_legacy_do_not(self):
        with TempDrive() as d:
            original, _ = upload(d, "nota.txt", "Docs", b"uno",
                                 source="manual")
            # Manual mismo nombre/carpeta, contenido distinto: versión.
            updated, result = upload(d, "nota.txt", "Docs", b"dos-dos",
                                     source="manual")
            self.assertEqual(updated["id"], original["id"])
            self.assertTrue(result["version_created"])
            self.assertEqual(updated["version_no"], 2)
            # Manual mismo contenido: sin ruido.
            same, result = upload(d, "nota.txt", "Docs", b"dos-dos",
                                  source="manual")
            self.assertEqual(same["id"], original["id"])
            self.assertFalse(result["version_created"])
            # Automática mismo nombre: archivo nuevo, no versión.
            auto, _ = upload(d, "nota.txt", "Docs", b"tres",
                             source="auto")
            self.assertNotEqual(auto["id"], original["id"])
            # Legacy sin source: archivo nuevo (compatibilidad).
            legacy, _ = upload(d, "nota.txt", "Docs", b"cuatro")
            self.assertNotEqual(legacy["id"], original["id"])
            status, page = d.request(
                "GET", f"/api/files/{original['id']}/versions")
            self.assertEqual(status, 200, page)
            self.assertEqual(
                [v["version_no"] for v in page["versions"]], [2, 1])
            self.assertTrue(page["versions"][0]["is_current"])
            # Descargar versión antigua y restaurarla sin perder la 2.
            v1 = page["versions"][1]
            status, body = d.request(
                "GET", f"/api/files/{original['id']}/versions/"
                       f"{v1['id']}/download")
            self.assertEqual((status, body), (200, b"uno"))
            status, restored = d.request(
                "POST", f"/api/files/{original['id']}/versions/"
                        f"{v1['id']}/restore", {})
            self.assertEqual(status, 200, restored)
            self.assertTrue(restored["restored"])
            self.assertEqual(restored["file"]["version_no"], 3)
            self.assertEqual(restored["file"]["sha256"],
                             hashlib.sha256(b"uno").hexdigest())
            status, page = d.request(
                "GET", f"/api/files/{original['id']}/versions")
            self.assertEqual(
                [v["version_no"] for v in page["versions"]], [3, 2, 1])
            # Explícita sobre otro archivo.
            explicit, result = upload(
                d, "otro.txt", "Docs", b"cinco",
                version_of_file_id=original["id"])
            self.assertEqual(explicit["id"], original["id"])
            self.assertEqual(explicit["name"], "nota.txt")
            self.assertTrue(result["version_created"])
            self.assertEqual(
                d.request("GET", "/api/cleanup", auth=False)[0], 401)
            self.assertEqual(
                d.request("GET",
                          f"/api/files/{original['id']}/versions",
                          auth=False)[0], 401)

    def test_migration_v9_backfills_initial_version_idempotent(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            config = Config(root=root, data_dir=root / "data",
                            token="x")
            config.ensure_layout()
            conn = sqlite3.connect(config.db_path)
            conn.executescript("""
                CREATE TABLE files(id TEXT PRIMARY KEY,name TEXT,folder TEXT,
                    mime TEXT,size INTEGER,sha256 TEXT,object_path TEXT,
                    thumb_path TEXT,preview_path TEXT,status TEXT,
                    derivative_error TEXT,created_at INTEGER,
                    backup_ready_at INTEGER,backed_up_at INTEGER,
                    deleted_at INTEGER);
                INSERT INTO files VALUES('f1','a.txt','','text/plain',3,
                    'abc','/tmp/a',NULL,NULL,'stored',NULL,100,
                    NULL,NULL,NULL);
            """)
            conn.commit(); conn.close()
            db = Database(config)
            db.migrate(); db.migrate()
            with db.connect() as conn:
                versions = conn.execute(
                    "SELECT version_no, source FROM file_versions "
                    "WHERE file_id='f1'").fetchall()
                schema = {r[0] for r in conn.execute(
                    "SELECT version FROM schema_migrations")}
            self.assertEqual(
                [(v[0], v[1]) for v in versions], [(1, "initial")])
            self.assertIn(9, schema)


class AnnotationTests(unittest.TestCase):
    def test_tags_comments_search_bulk_and_activity_without_body(self):
        with TempDrive() as d:
            file, _ = upload(d, "playa.jpg", "Pictures", b"foto",
                             mime="image/jpeg")
            other, _ = upload(d, "montana.jpg", "Pictures", b"foto2",
                              mime="image/jpeg")
            album = make_album(d, "Verano")
            status, payload = d.request(
                "POST", f"/api/files/{file['id']}/tags",
                {"tags": ["#Viaje", " familia ", "viaje"]})
            self.assertEqual(status, 201, payload)
            self.assertEqual([t["name"] for t in payload["tags"]],
                             ["familia", "Viaje"])
            status, payload = d.request(
                "POST", f"/api/albums/{album['id']}/tags",
                {"tags": ["Viaje"]})
            self.assertEqual(status, 201, payload)
            status, payload = d.request("GET", "/api/tags")
            viaje = [t for t in payload["tags"]
                     if t["name"] == "Viaje"][0]
            self.assertEqual((viaje["file_count"], viaje["album_count"]),
                             (1, 1))
            # Filtro por etiqueta y búsqueda por texto de etiqueta.
            status, page = d.request("GET", "/api/search?tag=viaje")
            self.assertEqual([f["id"] for f in page["files"]],
                             [file["id"]])
            status, page = d.request("GET", "/api/search?q=familia")
            self.assertEqual([f["id"] for f in page["files"]],
                             [file["id"]])
            # Bulk etiquetar selección.
            status, payload = d.request(
                "POST", "/api/files/bulk-actions",
                {"action": "add_tags",
                 "file_ids": [file["id"], other["id"]],
                 "tags": ["2026"]})
            self.assertEqual((status, payload["affected"]), (200, 2))
            # Comentarios CRUD archivo y álbum.
            status, payload = d.request(
                "POST", f"/api/files/{file['id']}/comments",
                {"body": "  Atardecer precioso  "})
            self.assertEqual(status, 201, payload)
            comment = payload["comment"]
            self.assertEqual(comment["body"], "Atardecer precioso")
            status, payload = d.request(
                "PATCH", f"/api/comments/{comment['id']}",
                {"body": "Editado"})
            self.assertEqual(payload["comment"]["body"], "Editado")
            status, _ = d.request(
                "POST", f"/api/albums/{album['id']}/comments",
                {"body": "Del álbum"})
            self.assertEqual(status, 201)
            status, payload = d.request(
                "GET", f"/api/files/{file['id']}")
            self.assertEqual(payload["file"]["comment_count"], 1)
            self.assertEqual(len(payload["file"]["tags"]), 3)
            # Límites/sanitización.
            self.assertEqual(d.request(
                "POST", f"/api/files/{file['id']}/tags",
                {"tags": ["x" * 41]})[0], 400)
            self.assertEqual(d.request(
                "POST", f"/api/files/{file['id']}/comments",
                {"body": "   "})[0], 400)
            self.assertEqual(d.request(
                "POST", f"/api/files/{file['id']}/comments",
                {"body": "x" * 1001})[0], 400)
            # Actividad sin cuerpo del comentario ni etiquetas.
            status, page = d.request("GET", "/api/activity?limit=50")
            events = [a["event"] for a in page["activity"]]
            self.assertIn("tag_add", events)
            self.assertIn("comment_add", events)
            self.assertNotIn("Editado", str(page))
            self.assertNotIn("Viaje", str(page))
            status, _ = d.request(
                "DELETE", f"/api/comments/{comment['id']}")
            self.assertEqual(status, 200)
            self.assertEqual(
                d.request("GET", "/api/tags", auth=False)[0], 401)


class CleanupOfflineTests(unittest.TestCase):
    def test_duplicates_large_old_trash_and_keep_one_guard(self):
        with TempDrive() as d:
            a, _ = upload(d, "a.txt", "Docs", b"mismo contenido",
                          source="auto")
            b, _ = upload(d, "b.txt", "Docs", b"mismo contenido",
                          source="auto")
            big, _ = upload(d, "grande.bin", "Docs", b"x" * 5000,
                            mime="application/octet-stream")
            old, _ = upload(d, "viejo.txt", "Docs", b"viejo")
            d.request("DELETE", f"/api/files/{old['id']}")
            with Database(d.config).connect() as conn:
                conn.execute(
                    "UPDATE files SET deleted_at=deleted_at-40*86400 "
                    "WHERE id=?", (old["id"],))
            status, page = d.request("GET", "/api/cleanup")
            self.assertEqual(status, 200, page)
            self.assertEqual(page["summary"]["duplicate_groups"], 1)
            self.assertEqual(page["summary"]["redundant_copies"], 1)
            group = page["duplicate_groups"][0]
            self.assertEqual(len(group["files"]), 2)
            self.assertEqual(len(group["suggested_trash_ids"]), 1)
            self.assertEqual(page["large_files"][0]["id"], big["id"])
            self.assertEqual([f["id"] for f in page["old_trash"]],
                             [old["id"]])
            self.assertFalse(page["summary"]["auto_purge"])
            # Sin confirmación y purgando: rechazado.
            self.assertEqual(d.request(
                "POST", "/api/cleanup/actions",
                {"action": "trash_duplicates",
                 "file_ids": group["suggested_trash_ids"]})[0], 400)
            self.assertEqual(d.request(
                "POST", "/api/cleanup/actions",
                {"action": "purge", "confirm": True,
                 "file_ids": [a["id"]]})[0], 400)
            # Todas las copias: guarda keep-one.
            status, payload = d.request(
                "POST", "/api/cleanup/actions",
                {"action": "trash_duplicates", "confirm": True,
                 "file_ids": [a["id"], b["id"]]})
            self.assertEqual(status, 409, payload)
            self.assertEqual(payload["code"], "keep_one_copy_required")
            # Sugerida a papelera lógica y restaurar papelera antigua.
            status, payload = d.request(
                "POST", "/api/cleanup/actions",
                {"action": "trash_duplicates", "confirm": True,
                 "file_ids": group["suggested_trash_ids"]})
            self.assertEqual((status, payload["affected"],
                              payload["purged"]), (200, 1, 0))
            status, payload = d.request(
                "POST", "/api/cleanup/actions",
                {"action": "restore_files", "confirm": True,
                 "file_ids": [old["id"]]})
            self.assertEqual(payload["affected"], 1)
            # Manifiesto offline: favorito + reciente, sin rutas.
            d.request("PATCH", f"/api/files/{big['id']}",
                      {"favorite": True})
            status, manifest = d.request(
                "GET", "/api/offline/manifest?recent_limit=2")
            self.assertEqual(status, 200, manifest)
            self.assertTrue(manifest["policy"]["wifi_only"])
            fav = [f for f in manifest["files"]
                   if f["id"] == big["id"]][0]
            self.assertIn("favorite", fav["offline_reasons"])
            self.assertNotIn("object_path", str(manifest))
            self.assertEqual(
                d.request("GET", "/api/offline/manifest",
                          auth=False)[0], 401)


class BackupMoreBTests(unittest.TestCase):
    def test_backup_preserves_versions_tags_comments_and_metadata_pkg(self):
        with TempDrive() as d:
            file, _ = upload(d, "nota.txt", "Docs", b"uno",
                             source="manual")
            upload(d, "nota.txt", "Docs", b"dos", source="manual")
            d.request("POST", f"/api/files/{file['id']}/tags",
                      {"tags": ["Viaje"]})
            d.request("POST", f"/api/files/{file['id']}/comments",
                      {"body": "hola"})
            status, backup = d.request("POST", "/api/backups", {})
            self.assertEqual(status, 201, backup)
            package = Path(d.config.backups_dir) / backup["filename"]
            with tempfile.TemporaryDirectory() as tmp:
                info = restore_backup.verify_package(
                    package, Path(tmp))
                self.assertEqual(len(info.manifest["versions"]), 2)
                self.assertEqual(
                    [t["name"] for t in info.manifest["tags"]],
                    ["Viaje"])
                self.assertEqual(info.manifest["comments_count"], 1)
                dest = Path(tmp) / "restored"
                summary = restore_backup.restore_packages(
                    [package], dest=dest)
                self.assertEqual(summary["versions_restored"], 2)
                self.assertEqual(summary["tags_restored"], 1)
                self.assertEqual(summary["comments_restored"], 1)
                conn = sqlite3.connect(dest / "catalog.sqlite3")
                bodies = [r[0] for r in conn.execute(
                    "SELECT body FROM comments")]
                conn.close()
                self.assertEqual(bodies, ["hola"])
            status, _ = d.request(
                "POST", f"/api/backups/{backup['id']}/confirm", {"evidence": {"type": "verified_download", "sha256": backup["sha256"], "size": backup["size"], "external_copy_ack": True}})
            self.assertEqual(status, 200)
            # Sin archivos nuevos pero con etiqueta nueva: paquete
            # solo-metadatos (snapshot), confirmable.
            d.request("POST", f"/api/files/{file['id']}/tags",
                      {"tags": ["2026"]})
            status, backup2 = d.request("POST", "/api/backups", {})
            self.assertEqual(status, 201, backup2)
            self.assertEqual(backup2["file_count"], 0)


if __name__ == "__main__":
    unittest.main()
