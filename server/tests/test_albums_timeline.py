"""v1.10.0: álbumes, timeline por taken_at y bulk-actions por ids.

Contrato: schema v4 (albums/album_files, files.taken_at,
uploads.taken_at), GET /api/timeline, CRUD /api/albums (+files
add/remove), POST /api/files/bulk-actions, taken_at en subida
(dedup y completa) con backfill EXIF oportunista, manifest de
backup con albums/taken_at y restore que conserva álbumes.
"""
from __future__ import annotations

import hashlib
import io
import json
import sqlite3
import sys
import tarfile
import tempfile
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "tools"))

from test_server import TempDrive  # noqa: E402
from test_security import full_request, pair  # noqa: E402
from restore_backup import restore_packages  # noqa: E402

from redmi_drive.config import Config  # noqa: E402
from redmi_drive.db import Database  # noqa: E402

try:
    from PIL import Image
except Exception:  # Pillow opcional
    Image = None

_MISSING = object()


def db(drive):
    return drive.server.drive_app.db


def upload_taken(drive, name, folder, content, mime, taken_at=_MISSING):
    sha = hashlib.sha256(content).hexdigest()
    payload = {"name": name, "folder": folder, "mime": mime,
               "size": len(content), "sha256": sha}
    if taken_at is not _MISSING:
        payload["taken_at"] = taken_at
    status, init = drive.request("POST", "/api/uploads", payload)
    assert status == 201, init
    if init.get("deduplicated"):
        return init["file"], True
    upload_id = init["upload_id"]
    status, patched = drive.request(
        "PATCH", f"/api/uploads/{upload_id}", raw=content,
        headers={"Upload-Offset": "0"})
    assert status == 200, patched
    status, done = drive.request(
        "POST", f"/api/uploads/{upload_id}/complete", raw=b"")
    assert status == 201, done
    return done["file"], False


def set_times(drive, file_id, *, created_at=None, taken_at=_MISSING):
    with db(drive).connect() as conn:
        if created_at is not None:
            conn.execute("UPDATE files SET created_at=? WHERE id=?",
                         (created_at, file_id))
        if taken_at is not _MISSING:
            conn.execute("UPDATE files SET taken_at=? WHERE id=?",
                         (taken_at, file_id))


def make_album(drive, name="Viaje"):
    status, payload = drive.request("POST", "/api/albums", {"name": name})
    assert status == 201, payload
    return payload["album"]


class MigrationV4Tests(unittest.TestCase):
    def test_migration_from_v3_idempotent(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            config = Config(root=root, data_dir=root / "data",
                            token="secreto")
            config.ensure_layout()
            conn = sqlite3.connect(config.db_path)
            # Schema tal como queda tras v3 (carpetas + dispositivos).
            conn.executescript("""
                CREATE TABLE files(id TEXT PRIMARY KEY,name TEXT,folder TEXT,
                    folder_id TEXT,mime TEXT,size INTEGER,sha256 TEXT,
                    object_path TEXT,thumb_path TEXT,preview_path TEXT,
                    status TEXT,derivative_error TEXT,created_at INTEGER,
                    updated_at INTEGER,favorite INTEGER NOT NULL DEFAULT 0,
                    backup_ready_at INTEGER,backed_up_at INTEGER,
                    deleted_at INTEGER);
                CREATE TABLE uploads(id TEXT PRIMARY KEY,name TEXT,folder TEXT,
                    folder_id TEXT,mime TEXT,expected_size INTEGER,
                    expected_sha256 TEXT,offset INTEGER,temp_path TEXT,
                    status TEXT,file_id TEXT,created_at INTEGER,
                    updated_at INTEGER);
                CREATE TABLE backups(id TEXT PRIMARY KEY,filename TEXT UNIQUE,
                    package_path TEXT,package_sha256 TEXT,size INTEGER,
                    file_count INTEGER,created_at INTEGER,confirmed_at INTEGER);
                CREATE TABLE backup_items(backup_id TEXT,file_id TEXT,
                    PRIMARY KEY(backup_id,file_id));
                CREATE TABLE folders(id TEXT PRIMARY KEY,parent_id TEXT,
                    name TEXT,path TEXT,created_at INTEGER,
                    updated_at INTEGER,deleted_at INTEGER);
                CREATE TABLE devices(id TEXT PRIMARY KEY,name TEXT,
                    token_hash TEXT UNIQUE,scopes TEXT,created_at INTEGER,
                    last_used_at INTEGER,revoked_at INTEGER);
                CREATE TABLE audit_log(id INTEGER PRIMARY KEY AUTOINCREMENT,
                    event TEXT,device_id TEXT,ip TEXT,detail TEXT,
                    created_at INTEGER);
                CREATE TABLE schema_migrations(version INTEGER PRIMARY KEY,
                    applied_at INTEGER);
                INSERT INTO schema_migrations VALUES(2,1),(3,1);
            """)
            conn.execute(
                "INSERT INTO files(id,name,folder,mime,size,sha256,"
                "object_path,status,created_at,updated_at) VALUES"
                "('f1','a.jpg','Cam','image/jpeg',3,?,?,'stored',10,10)",
                ("a" * 64, "/tmp/obj"))
            conn.commit(); conn.close()

            database = Database(config)
            database.migrate(); database.migrate()  # idempotente
            with database.connect() as c:
                tables = {r[0] for r in c.execute(
                    "SELECT name FROM sqlite_master WHERE type='table'")}
                self.assertTrue({"albums", "album_files"} <= tables)
                file_cols = {r[1] for r in c.execute("PRAGMA table_info(files)")}
                upload_cols = {r[1] for r in c.execute(
                    "PRAGMA table_info(uploads)")}
                self.assertIn("taken_at", file_cols)
                self.assertIn("taken_at", upload_cols)
                versions = {r[0] for r in c.execute(
                    "SELECT version FROM schema_migrations")}
                self.assertEqual(versions, {2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19})
                indexes = {r[0] for r in c.execute(
                    "SELECT name FROM sqlite_master WHERE type='index'")}
                self.assertIn("idx_files_timeline", indexes)
                self.assertIn("idx_album_files_file", indexes)
                self.assertIn("idx_albums_name_ci", indexes)
                row = c.execute(
                    "SELECT name, taken_at FROM files WHERE id='f1'").fetchone()
                self.assertEqual((row[0], row[1]), ("a.jpg", None))
                # FKs presentes y nombre único case-insensitive.
                c.execute("INSERT INTO albums(id,name,created_at,updated_at) VALUES('al1','Viaje',1,1)")
                with self.assertRaises(sqlite3.IntegrityError):
                    c.execute("INSERT INTO albums(id,name,created_at,updated_at) VALUES('al2','viaje',1,1)")


class AlbumCrudTests(unittest.TestCase):
    def test_crud_validation_duplicate_aggregates_cover(self):
        with TempDrive() as d:
            now = int(time.time())
            old, _ = upload_taken(d, "vieja.jpg", "Cam", b"o" * 100,
                                  "image/jpeg", now - 90000)
            new, _ = upload_taken(d, "nueva.jpg", "Cam", b"n" * 250,
                                  "image/jpeg", now - 3600)
            trashed, _ = d.upload("papelera.jpg", "Cam", b"t" * 999,
                                  "image/jpeg")
            # La vieja tiene miniatura; la nueva no: portada = vieja.
            with db(d).connect() as conn:
                conn.execute("UPDATE files SET thumb_path='/tmp/t.webp' "
                             "WHERE id=?", (old["id"],))
                conn.execute("UPDATE files SET thumb_path=NULL, "
                             "preview_path=NULL WHERE id=?", (new["id"],))

            for bad in ({"name": ""}, {"name": "   "},
                        {"name": "x" * 129}, {"name": 42}, {}):
                status, _err = d.request("POST", "/api/albums", bad)
                self.assertEqual(status, 400, bad)
            album = make_album(d, "  Viaje  ")
            self.assertEqual(album["name"], "Viaje")  # trim
            self.assertEqual(album["file_count"], 0)
            self.assertIsNone(album["cover_file_id"])
            self.assertIsNone(album["latest_at"])
            status, err = d.request("POST", "/api/albums",
                                    {"name": "VIAJE"})
            self.assertEqual((status, err["code"]), (409, "album_exists"))

            status, added = d.request(
                "POST", f"/api/albums/{album['id']}/files",
                {"file_ids": [old["id"], new["id"], trashed["id"]]})
            self.assertEqual(added["added"], 3)
            d.request("DELETE", f"/api/files/{trashed['id']}")

            status, listed = d.request("GET", "/api/albums")
            self.assertEqual(status, 200)
            summary = listed["albums"][0]
            self.assertEqual(summary["file_count"], 2)       # solo vivos
            self.assertEqual(summary["total_size"], 350)
            self.assertEqual(summary["latest_at"], now - 3600)
            self.assertEqual(summary["cover_file_id"], old["id"])

            status, got = d.request("GET", f"/api/albums/{album['id']}")
            self.assertEqual(got["album"]["id"], album["id"])
            self.assertEqual(
                d.request("GET", "/api/albums/no-existe")[0], 404)

            other = make_album(d, "Familia")
            status, err = d.request("PATCH", f"/api/albums/{other['id']}",
                                    {"name": "viaje"})
            self.assertEqual((status, err["code"]), (409, "album_exists"))
            status, renamed = d.request(
                "PATCH", f"/api/albums/{album['id']}", {"name": "VIAJE"})
            self.assertEqual(status, 200)  # mismo álbum, solo cambia caso
            self.assertEqual(renamed["album"]["name"], "VIAJE")
            status, renamed = d.request(
                "PATCH", f"/api/albums/{album['id']}", {"name": "Verano"})
            self.assertEqual(renamed["album"]["name"], "Verano")
            self.assertEqual(
                d.request("PATCH", "/api/albums/no-existe",
                          {"name": "X"})[0], 404)

            # Orden updated_at DESC, name: se fuerza el orden en BD.
            with db(d).connect() as conn:
                conn.execute("UPDATE albums SET updated_at=100 WHERE id=?",
                             (album["id"],))
                conn.execute("UPDATE albums SET updated_at=200 WHERE id=?",
                             (other["id"],))
            names = [a["name"] for a in
                     d.request("GET", "/api/albums")[1]["albums"]]
            self.assertEqual(names, ["Familia", "Verano"])

            # Detalle de archivo con sus álbumes.
            status, detail = d.request("GET", f"/api/files/{old['id']}")
            self.assertEqual(detail["file"]["albums"],
                             [{"id": album["id"], "name": "Verano"}])
            self.assertEqual(detail["file"]["taken_at"], now - 90000)
            self.assertEqual(detail["file"]["timeline_at"], now - 90000)
            self.assertEqual(detail["file"]["taken_source"], "mediastore")

            # Auditoría de mutaciones sin secretos.
            with db(d).connect() as conn:
                events = [r[0] for r in conn.execute(
                    "SELECT event FROM audit_log ORDER BY id")]
            self.assertIn("album_create", events)
            self.assertIn("album_rename", events)
            self.assertIn("album_files_add", events)

            # Sin auth: 401 en todo lo nuevo.
            for method, path in (("GET", "/api/albums"),
                                 ("GET", "/api/timeline"),
                                 ("POST", "/api/files/bulk-actions")):
                self.assertEqual(
                    d.request(method, path, raw=b"", auth=False)[0], 401)
            # Token de dispositivo (scope drive) sí puede: es el flujo
            # del móvil emparejado, sin exigir admin/frase maestra.
            device_token = pair(d, "realme")["token"]
            for method, path, payload in (
                    ("GET", "/api/albums", None),
                    ("GET", "/api/timeline", None),
                    ("POST", "/api/albums", {"name": "Desde el móvil"})):
                status, _h, _b, _j = full_request(
                    d, method, path, token=device_token, payload=payload)
                self.assertIn(status, (200, 201), (method, path, status))

    def test_add_remove_idempotent_and_delete_keeps_files(self):
        with TempDrive() as d:
            a, _ = d.upload("a.txt", "Docs", b"a" * 10)
            b, _ = d.upload("b.txt", "Docs", b"b" * 20)
            c, _ = d.upload("c.txt", "Docs", b"c" * 30)
            d.request("DELETE", f"/api/files/{c['id']}")  # papelera
            album = make_album(d)

            status, result = d.request(
                "POST", f"/api/albums/{album['id']}/files",
                {"file_ids": [a["id"], a["id"], b["id"], c["id"], "nope"]})
            self.assertEqual(result, {"album_id": album["id"], "added": 2,
                                      "already_present": 0, "skipped": 2,
                                      "total": 4})
            status, again = d.request(
                "POST", f"/api/albums/{album['id']}/files",
                {"file_ids": [a["id"], b["id"]]})
            self.assertEqual((again["added"], again["already_present"]),
                             (0, 2))
            # Validación de la lista.
            for bad in ({"file_ids": "x"}, {"file_ids": [1]},
                        {"file_ids": ["x"] * 501}, {}):
                self.assertEqual(d.request(
                    "POST", f"/api/albums/{album['id']}/files", bad)[0], 400)
            self.assertEqual(d.request(
                "POST", "/api/albums/no-existe/files",
                {"file_ids": [a["id"]]})[0], 404)

            status, removed = d.request(
                "POST", f"/api/albums/{album['id']}/files/remove",
                {"file_ids": [a["id"], c["id"], "nope"]})
            self.assertEqual(removed, {"album_id": album["id"], "removed": 1,
                                       "not_present": 2, "total": 3})
            status, removed = d.request(
                "POST", f"/api/albums/{album['id']}/files/remove",
                {"file_ids": [a["id"]]})
            self.assertEqual((removed["removed"], removed["not_present"]),
                             (0, 1))

            # Borrar el álbum conserva los archivos (vivo y papelera).
            d.request("POST", f"/api/albums/{album['id']}/files",
                      {"file_ids": [a["id"]]})
            status, deleted = d.request("DELETE",
                                        f"/api/albums/{album['id']}")
            self.assertEqual(deleted, {"deleted": True, "id": album["id"],
                                       "files_kept": 2})
            self.assertEqual(
                d.request("GET", f"/api/albums/{album['id']}")[0], 404)
            for record, content in ((a, b"a" * 10), (b, b"b" * 20)):
                status, downloaded = d.request(
                    "GET", f"/api/files/{record['id']}/download")
                self.assertEqual((status, downloaded), (200, content))
            status, detail = d.request("GET", f"/api/files/{a['id']}")
            self.assertEqual(detail["file"]["albums"], [])


class TimelineTests(unittest.TestCase):
    def test_order_cursor_and_filters(self):
        with TempDrive() as d:
            base = 1_700_000_000
            # A: subida reciente, captura antigua. B: subida antigua,
            # captura reciente. C: sin captura. D: papelera.
            a, _ = d.upload("a.jpg", "Cam", b"a" * 10, "image/jpeg")
            b, _ = d.upload("b.mp4", "Cam", b"b" * 10, "video/mp4")
            c, _ = d.upload("c.pdf", "Docs", b"c" * 10, "application/pdf")
            gone, _ = d.upload("gone.jpg", "Cam", b"g" * 10, "image/jpeg")
            set_times(d, a["id"], created_at=base + 400, taken_at=base + 100)
            set_times(d, b["id"], created_at=base + 50, taken_at=base + 300)
            set_times(d, c["id"], created_at=base + 200, taken_at=None)
            set_times(d, gone["id"], created_at=base + 500,
                      taken_at=base + 500)
            d.request("DELETE", f"/api/files/{gone['id']}")
            d.request("PATCH", f"/api/files/{b['id']}", {"favorite": True})

            status, timeline = d.request("GET", "/api/timeline")
            self.assertEqual([f["name"] for f in timeline["files"]],
                             ["b.mp4", "c.pdf", "a.jpg"])
            self.assertIsNone(timeline["next_cursor"])
            by_name = {f["name"]: f for f in timeline["files"]}
            self.assertEqual(by_name["c.pdf"]["taken_at"], None)
            self.assertEqual(by_name["c.pdf"]["timeline_at"], base + 200)
            self.assertEqual(by_name["c.pdf"]["taken_source"], "upload")

            # Cursor sin duplicados ni saltos (también con empate de
            # timeline_at: desempata id DESC).
            for i in range(5):
                extra, _ = d.upload(f"e{i}.txt", "Docs", f"e{i}".encode() * 5)
                set_times(d, extra["id"], created_at=base + 200,
                          taken_at=None)
            seen, cursor = [], None
            while True:
                path = "/api/timeline?limit=3"
                if cursor:
                    path += f"&cursor={cursor}"
                status, page = d.request("GET", path)
                seen.extend(f["id"] for f in page["files"])
                cursor = page["next_cursor"]
                if not cursor:
                    break
            self.assertEqual(len(seen), 8)
            self.assertEqual(len(set(seen)), 8)
            self.assertEqual(seen[:1], [b["id"]])
            self.assertEqual(seen[-1], a["id"])

            # Filtros type/q/favorite.
            def names(path):
                return [f["name"] for f in d.request("GET", path)[1]["files"]]
            self.assertEqual(names("/api/timeline?type=image"), ["a.jpg"])
            self.assertEqual(names("/api/timeline?type=video"), ["b.mp4"])
            self.assertIn("c.pdf", names("/api/timeline?type=document"))
            self.assertEqual(names("/api/timeline?type=audio"), [])
            self.assertEqual(names("/api/timeline?q=cam"),
                             ["b.mp4", "a.jpg"])       # carpeta
            self.assertEqual(names("/api/timeline?q=A.JPG"), ["a.jpg"])
            self.assertEqual(names("/api/timeline?favorite=true"), ["b.mp4"])
            self.assertNotIn("b.mp4", names("/api/timeline?favorite=false"))
            status, err = d.request("GET", "/api/timeline?type=raro")
            self.assertEqual((status, err["code"]), (400, "invalid_type"))
            self.assertEqual(
                d.request("GET", "/api/timeline?cursor=basura")[0], 400)

    def test_type_categories_document_and_other(self):
        with TempDrive() as d:
            cases = [
                ("x.mp3", "audio/mpeg", "audio"),
                ("x.docx",
                 "application/vnd.openxmlformats-officedocument."
                 "wordprocessingml.document", "document"),
                ("x.doc", "application/msword", "document"),
                ("x.txt", "text/plain", "document"),
                ("x.zip", "application/zip", "other"),
            ]
            for name, mime, _cat in cases:
                d.upload(name, "", (name * 3).encode(), mime)
            for category in ("audio", "document", "other"):
                got = {f["name"] for f in d.request(
                    "GET", f"/api/timeline?type={category}")[1]["files"]}
                expected = {n for n, _m, c in cases if c == category}
                self.assertEqual(got, expected, category)

    def test_album_files_timeline_order_filters_cursor(self):
        with TempDrive() as d:
            base = 1_700_000_000
            ids = []
            for i in range(4):
                record, _ = d.upload(f"f{i}.jpg", "Cam", f"f{i}".encode() * 5,
                                     "image/jpeg")
                set_times(d, record["id"], created_at=base + i * 10,
                          taken_at=base + (3 - i) * 100)
                ids.append(record["id"])
            outside, _ = d.upload("fuera.jpg", "Cam", b"z" * 10,
                                  "image/jpeg")
            album = make_album(d)
            d.request("POST", f"/api/albums/{album['id']}/files",
                      {"file_ids": ids})

            status, page = d.request(
                "GET", f"/api/albums/{album['id']}/files?limit=3")
            self.assertEqual([f["name"] for f in page["files"]],
                             ["f0.jpg", "f1.jpg", "f2.jpg"])
            self.assertEqual(page["album"]["id"], album["id"])
            self.assertEqual(page["album"]["file_count"], 4)
            status, page2 = d.request(
                "GET", f"/api/albums/{album['id']}/files?limit=3"
                       f"&cursor={page['next_cursor']}")
            self.assertEqual([f["name"] for f in page2["files"]], ["f3.jpg"])
            self.assertIsNone(page2["next_cursor"])
            status, filtered = d.request(
                "GET", f"/api/albums/{album['id']}/files?type=video")
            self.assertEqual(filtered["files"], [])
            self.assertEqual(d.request(
                "GET", "/api/albums/no-existe/files")[0], 404)


class BulkActionsTests(unittest.TestCase):
    def test_each_action_counts_and_guards(self):
        with TempDrive() as d:
            a, _ = d.upload("a.txt", "Docs", b"a" * 10)
            b, _ = d.upload("b.txt", "Docs", b"b" * 20)
            c, _ = d.upload("c.txt", "Docs", b"c" * 30)
            d.request("DELETE", f"/api/files/{c['id']}")

            def bulk(payload):
                return d.request("POST", "/api/files/bulk-actions", payload)

            status, result = bulk({"action": "favorite",
                                   "file_ids": [a["id"], b["id"], c["id"],
                                                "nope", a["id"]]})
            self.assertEqual(result, {"action": "favorite", "affected": 2,
                                      "skipped": 2, "total": 4})
            status, again = bulk({"action": "favorite",
                                  "file_ids": [a["id"]]})
            self.assertEqual(again["affected"], 1)  # idempotente
            status, result = bulk({"action": "unfavorite",
                                   "file_ids": [a["id"]]})
            self.assertEqual(result["affected"], 1)
            detail = d.request("GET", f"/api/files/{a['id']}")[1]["file"]
            self.assertFalse(detail["favorite"])
            self.assertTrue(
                d.request("GET", f"/api/files/{b['id']}")[1]["file"]["favorite"])

            # move a carpeta existente, a raíz con null, 404 sin efecto.
            folder_id = detail["folder_id"]
            status, result = bulk({"action": "move", "file_ids": [a["id"]],
                                   "folder_id": None})
            self.assertEqual(result["affected"], 1)
            moved = d.request("GET", f"/api/files/{a['id']}")[1]["file"]
            self.assertEqual((moved["folder_id"], moved["folder"]), (None, ""))
            status, _err = bulk({"action": "move", "file_ids": [a["id"]],
                                 "folder_id": "no-existe"})
            self.assertEqual(status, 404)
            self.assertIsNone(
                d.request("GET", f"/api/files/{a['id']}")[1]["file"]["folder_id"])
            status, result = bulk({"action": "move", "file_ids": [a["id"]],
                                   "folder_id": folder_id})
            self.assertEqual(result["affected"], 1)

            # add_to_album + 404 + idempotente.
            album = make_album(d)
            status, result = bulk({"action": "add_to_album",
                                   "file_ids": [a["id"], c["id"]],
                                   "album_id": album["id"]})
            self.assertEqual((result["affected"], result["skipped"]), (1, 1))
            status, again = bulk({"action": "add_to_album",
                                  "file_ids": [a["id"]],
                                  "album_id": album["id"]})
            self.assertEqual(again["affected"], 1)
            self.assertEqual(
                d.request("GET", "/api/albums")[1]["albums"][0]["file_count"],
                1)
            self.assertEqual(bulk({"action": "add_to_album",
                                   "file_ids": [a["id"]],
                                   "album_id": "no-existe"})[0], 404)
            self.assertEqual(bulk({"action": "add_to_album",
                                   "file_ids": [a["id"]]})[0], 400)

            # trash exige confirm; con confirm solo vivos.
            status, err = bulk({"action": "trash", "file_ids": [b["id"]]})
            self.assertEqual((status, err["code"]), (400, "confirm_required"))
            self.assertFalse(
                d.request("GET", f"/api/files/{b['id']}")[1]["file"]["trashed"])
            status, result = bulk({"action": "trash",
                                   "file_ids": [b["id"], c["id"]],
                                   "confirm": True})
            self.assertEqual((result["affected"], result["skipped"]), (1, 1))

            # Validación general.
            self.assertEqual(bulk({"action": "purge",
                                   "file_ids": [a["id"]]})[0], 400)
            self.assertEqual(bulk({"action": "favorite",
                                   "file_ids": "x"})[0], 400)
            self.assertEqual(bulk({"file_ids": [a["id"]]})[0], 400)

            with db(d).connect() as conn:
                details = [r[0] for r in conn.execute(
                    "SELECT detail FROM audit_log "
                    "WHERE event='file_bulk_action'")]
            self.assertTrue(any("action=trash" in x for x in details))
            self.assertTrue(all("secreto" not in x for x in details))

            # La ruta bulk de TODO el catálogo sigue intacta.
            status, result = d.request("POST", "/api/files/bulk/trash",
                                       {"confirm": True})
            self.assertEqual((status, result["affected_files"]), (200, 1))


class UploadTakenAtTests(unittest.TestCase):
    def test_complete_dedup_range_and_type(self):
        with TempDrive() as d:
            now = int(time.time())
            taken = now - 86400
            record, dedup = upload_taken(d, "a.jpg", "Cam", b"a" * 50,
                                         "image/jpeg", taken)
            self.assertFalse(dedup)
            self.assertEqual(record["taken_at"], taken)
            self.assertEqual(record["timeline_at"], taken)
            self.assertEqual(record["taken_source"], "mediastore")

            # Dedup inmediato con otro taken_at declarado: manda el nuevo.
            copy, dedup = upload_taken(d, "copia.jpg", "Otra", b"a" * 50,
                                       "image/jpeg", taken + 60)
            self.assertTrue(dedup)
            self.assertEqual(copy["taken_at"], taken + 60)
            # Dedup sin taken_at: hereda el de la copia almacenada.
            copy2, dedup = upload_taken(d, "copia2.jpg", "Otra", b"a" * 50,
                                        "image/jpeg")
            self.assertTrue(dedup)
            self.assertIsNotNone(copy2["taken_at"])

            # Cliente viejo sin taken_at.
            plain, _ = d.upload("viejo.txt", "", b"v" * 10)
            self.assertIsNone(plain["taken_at"])
            self.assertEqual(plain["taken_source"], "upload")
            self.assertEqual(plain["timeline_at"], plain["created_at"])

            # Fuera de rango: se ignora (null), la subida no se rompe.
            for i, bad in enumerate((now + 3 * 86400, -100, 0 - 1)):
                record, _ = upload_taken(d, f"r{i}.txt", "",
                                         f"r{i}".encode() * 5,
                                         "text/plain", bad)
                self.assertIsNone(record["taken_at"], bad)
            # Explícito null: ok.
            record, _ = upload_taken(d, "nulo.txt", "", b"n" * 10,
                                     "text/plain", None)
            self.assertIsNone(record["taken_at"])
            # Tipo no numérico: 400.
            for bad in ("ayer", True, [123]):
                content = f"bad{bad}".encode()
                status, err = d.request("POST", "/api/uploads", {
                    "name": "x.txt", "mime": "text/plain",
                    "size": len(content),
                    "sha256": hashlib.sha256(content).hexdigest(),
                    "taken_at": bad})
                self.assertEqual(status, 400, bad)

    @unittest.skipIf(Image is None, "Pillow no disponible")
    def test_exif_backfill_and_client_taken_at_wins(self):
        def jpeg_with_exif(color):
            buffer = io.BytesIO()
            exif = Image.Exif()
            exif[36867] = "2021:03:04 05:06:07"  # DateTimeOriginal
            Image.new("RGB", (16, 16), color).save(
                buffer, "JPEG", exif=exif.tobytes())
            return buffer.getvalue()

        expected = int(time.mktime(
            time.strptime("2021:03:04 05:06:07", "%Y:%m:%d %H:%M:%S")))
        with TempDrive() as d:
            record, _ = d.upload("exif.jpg", "Cam", jpeg_with_exif("red"),
                                 "image/jpeg")
            storage = d.server.drive_app.files.storage
            storage.process_derivatives(record["id"])
            detail = d.request("GET", f"/api/files/{record['id']}")[1]["file"]
            self.assertEqual(detail["taken_at"], expected)
            self.assertEqual(detail["taken_source"], "exif")
            self.assertEqual(detail["timeline_at"], expected)

            declared = int(time.time()) - 3600
            record2, _ = upload_taken(d, "exif2.jpg", "Cam",
                                      jpeg_with_exif("blue"),
                                      "image/jpeg", declared)
            storage.process_derivatives(record2["id"])
            detail2 = d.request(
                "GET", f"/api/files/{record2['id']}")[1]["file"]
            self.assertEqual(detail2["taken_at"], declared)  # no sobrescribe


class PurgeAlbumRelationsTests(unittest.TestCase):
    def test_individual_and_bulk_purge_clean_relations(self):
        with TempDrive() as d:
            a, _ = d.upload("a.txt", "", b"a" * 10)
            b, _ = d.upload("b.txt", "", b"b" * 10)
            album = make_album(d)
            d.request("POST", f"/api/albums/{album['id']}/files",
                      {"file_ids": [a["id"], b["id"]]})

            # Snapshot sin FKs: se recrea album_files sin REFERENCES y
            # la purga debe limpiar la relación explícitamente.
            with db(d).connect() as conn:
                rows = conn.execute(
                    "SELECT album_id,file_id,added_at FROM album_files"
                ).fetchall()
                conn.execute("DROP TABLE album_files")
                conn.execute(
                    "CREATE TABLE album_files(album_id TEXT,file_id TEXT,"
                    "added_at INTEGER,PRIMARY KEY(album_id,file_id))")
                conn.executemany("INSERT INTO album_files VALUES(?,?,?)",
                                 [tuple(r) for r in rows])
            d.request("DELETE", f"/api/files/{a['id']}")
            status, _result = d.request("DELETE",
                                        f"/api/files/{a['id']}/purge")
            self.assertEqual(status, 200)
            with db(d).connect() as conn:
                remaining = [r[0] for r in conn.execute(
                    "SELECT file_id FROM album_files")]
            self.assertEqual(remaining, [b["id"]])

            d.request("DELETE", f"/api/files/{b['id']}")
            status, result = d.request("POST", "/api/files/bulk/purge",
                                       {"confirm": True})
            self.assertEqual((status, result["affected_files"]), (200, 1))
            with db(d).connect() as conn:
                self.assertEqual(conn.execute(
                    "SELECT COUNT(*) FROM album_files").fetchone()[0], 0)
            summary = d.request("GET", "/api/albums")[1]["albums"][0]
            self.assertEqual(summary["file_count"], 0)


class BackupAlbumsTests(unittest.TestCase):
    def test_manifest_snapshot_and_restore_keep_albums(self):
        with TempDrive() as d:
            now = int(time.time())
            taken = now - 7200
            a, _ = upload_taken(d, "a.jpg", "Cam", b"a" * 60,
                                "image/jpeg", taken)
            b, _ = d.upload("b.txt", "Docs", b"b" * 40)
            c, _ = d.upload("c.txt", "Docs", b"c" * 40)
            album = make_album(d, "Viaje")
            d.request("POST", f"/api/albums/{album['id']}/files",
                      {"file_ids": [a["id"], b["id"], c["id"]]})
            d.request("DELETE", f"/api/files/{c['id']}")  # papelera

            status, backup = d.request("POST", "/api/backups", raw=b"")
            self.assertEqual(status, 201, backup)
            with db(d).connect() as conn:
                package_path = Path(conn.execute(
                    "SELECT package_path FROM backups WHERE id=?",
                    (backup["id"],)).fetchone()[0])

            with tarfile.open(package_path) as tar:
                manifest = json.loads(
                    tar.extractfile("manifest.json").read().decode())
                catalog_bytes = tar.extractfile("catalog.sqlite3").read()
            self.assertEqual(manifest["albums"], [{
                "id": album["id"], "name": "Viaje",
                # Tema legacy por defecto (1.13.0).
                "template": "minimal", "description": "",
                "accent": "default", "cover_mode": "auto",
                "chosen_cover_file_id": None,
                "sort_order": "reverse_chronological",
                # Solo vivos, orden timeline (b subido ahora, a captura
                # de hace 2 h; c en papelera queda fuera).
                "file_ids": [b["id"], a["id"]],
            }])
            manifest_a = next(f for f in manifest["files"]
                              if f["id"] == a["id"])
            self.assertEqual(manifest_a["taken_at"], taken)
            self.assertEqual(manifest_a["taken_source"], "mediastore")

            with tempfile.TemporaryDirectory() as tmp:
                catalog_path = Path(tmp) / "catalog.sqlite3"
                catalog_path.write_bytes(catalog_bytes)
                conn = sqlite3.connect(catalog_path)
                tables = {r[0] for r in conn.execute(
                    "SELECT name FROM sqlite_master WHERE type='table'")}
                self.assertTrue({"albums", "album_files"} <= tables)
                self.assertNotIn("devices", tables)
                self.assertNotIn("audit_log", tables)
                self.assertEqual(conn.execute(
                    "SELECT COUNT(*) FROM album_files").fetchone()[0], 3)
                conn.close()

                dest = Path(tmp) / "restored"
                report = restore_packages([package_path], dest)
                self.assertTrue(report["ok"], report)
                self.assertEqual(report["albums_restored"], 1)
                self.assertEqual(report["albums_in_catalog"], 1)
                conn = sqlite3.connect(dest / "catalog.sqlite3")
                self.assertEqual(
                    conn.execute("SELECT name FROM albums").fetchall(),
                    [("Viaje",)])
                self.assertEqual(conn.execute(
                    "SELECT COUNT(*) FROM album_files").fetchone()[0], 3)
                self.assertEqual(conn.execute(
                    "SELECT taken_at FROM files WHERE id=?",
                    (a["id"],)).fetchone()[0], taken)
                tables = {r[0] for r in conn.execute(
                    "SELECT name FROM sqlite_master WHERE type='table'")}
                self.assertNotIn("devices", tables)
                conn.close()

    def test_old_package_without_albums_still_restores(self):
        with TempDrive() as d:
            a, _ = d.upload("a.txt", "Docs", b"a" * 50)
            status, backup = d.request("POST", "/api/backups", raw=b"")
            self.assertEqual(status, 201, backup)
            with db(d).connect() as conn:
                package_path = Path(conn.execute(
                    "SELECT package_path FROM backups WHERE id=?",
                    (backup["id"],)).fetchone()[0])

            # Paquete «antiguo»: manifest sin albums/taken_at y catálogo
            # sin tablas de álbumes ni columna taken_at.
            with tempfile.TemporaryDirectory() as tmp:
                tmp = Path(tmp)
                with tarfile.open(package_path) as tar:
                    members = {m.name: tar.extractfile(m).read()
                               for m in tar if m.isfile()}
                manifest = json.loads(members["manifest.json"].decode())
                manifest.pop("albums", None)
                for entry in manifest["files"]:
                    entry.pop("taken_at", None)
                    entry.pop("taken_source", None)
                members["manifest.json"] = json.dumps(manifest).encode()
                catalog_path = tmp / "catalog.sqlite3"
                catalog_path.write_bytes(members["catalog.sqlite3"])
                conn = sqlite3.connect(catalog_path)
                conn.execute("DROP TABLE album_files")
                conn.execute("DROP TABLE albums")
                conn.execute("DROP INDEX IF EXISTS idx_files_timeline")
                conn.execute(
                    "DROP INDEX IF EXISTS idx_files_live_timeline_cover")
                conn.execute("ALTER TABLE files DROP COLUMN taken_at")
                conn.execute("ALTER TABLE uploads DROP COLUMN taken_at")
                conn.execute(
                    "ALTER TABLE files DROP COLUMN taken_source")
                conn.execute(
                    "ALTER TABLE uploads DROP COLUMN taken_source")
                conn.commit(); conn.close()
                members["catalog.sqlite3"] = catalog_path.read_bytes()
                old_package = tmp / "old-backup.tar.gz"
                with tarfile.open(old_package, "w:gz") as tar:
                    for name, payload in members.items():
                        info = tarfile.TarInfo(name)
                        info.size = len(payload)
                        tar.addfile(info, io.BytesIO(payload))

                report = restore_packages([old_package], tmp / "dest")
                self.assertTrue(report["ok"], report)
                self.assertEqual(report["albums_restored"], 0)
                self.assertEqual(report["catalog_files_live"], 1)


if __name__ == "__main__":
    unittest.main()
