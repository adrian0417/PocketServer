"""v1.13.0: álbumes tematizados (schema v7).

Contrato: plantilla viaje/familia/trabajo/minimal con acento/orden
sugeridos al crear, descripción <=500, acento = paleta Aurora
validada (nunca color libre), portada automática/elegida con
fallback si la elegida deja de ser miembro vivo, orden
cronológico/inverso/nombre/manual con cursor propio por orden,
PATCH parcial compatible con clientes viejos, manifest/restore que
conservan el tema sin enlaces ni dispositivos y compartir álbum
sigue funcionando en el orden guardado.
"""
from __future__ import annotations

import io
import json
import sqlite3
import sys
import tarfile
import tempfile
import time
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "tools"))

from test_server import TempDrive  # noqa: E402
from test_albums_timeline import make_album, set_times, upload_taken  # noqa: E402
from restore_backup import restore_packages  # noqa: E402

from redmi_drive.config import Config  # noqa: E402
from redmi_drive.db import Database  # noqa: E402


def db(drive):
    return drive.server.drive_app.db


def add(drive, album_id, file_ids):
    status, result = drive.request(
        "POST", f"/api/albums/{album_id}/files", {"file_ids": file_ids})
    assert status == 200, result
    return result


def album_files(drive, album_id, query=""):
    status, page = drive.request(
        "GET", f"/api/albums/{album_id}/files{query}")
    assert status == 200, page
    return page


def names(page):
    return [f["name"] for f in page["files"]]


class MigrationV7Tests(unittest.TestCase):
    def test_migration_from_v6_idempotent_with_positions(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            config = Config(root=root, data_dir=root / "data",
                            token="test-token")
            config.ensure_layout()
            conn = sqlite3.connect(config.db_path)
            # Schema v6: álbumes sin tema y relaciones sin posición.
            conn.executescript("""
                CREATE TABLE files(id TEXT PRIMARY KEY,name TEXT,folder TEXT,
                    folder_id TEXT,mime TEXT,size INTEGER,sha256 TEXT,
                    object_path TEXT,thumb_path TEXT,preview_path TEXT,
                    status TEXT,derivative_error TEXT,created_at INTEGER,
                    updated_at INTEGER,favorite INTEGER NOT NULL DEFAULT 0,
                    backup_ready_at INTEGER,backed_up_at INTEGER,
                    deleted_at INTEGER,taken_at INTEGER,taken_source TEXT);
                CREATE TABLE uploads(id TEXT PRIMARY KEY,name TEXT,folder TEXT,
                    folder_id TEXT,mime TEXT,expected_size INTEGER,
                    expected_sha256 TEXT,offset INTEGER,temp_path TEXT,
                    status TEXT,file_id TEXT,created_at INTEGER,
                    updated_at INTEGER,taken_at INTEGER,taken_source TEXT);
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
                CREATE TABLE albums(id TEXT PRIMARY KEY,name TEXT NOT NULL,
                    created_at INTEGER NOT NULL,updated_at INTEGER NOT NULL);
                CREATE TABLE album_files(album_id TEXT NOT NULL,
                    file_id TEXT NOT NULL,added_at INTEGER NOT NULL,
                    PRIMARY KEY(album_id,file_id));
                CREATE TABLE shares(id TEXT PRIMARY KEY,
                    token_hash TEXT NOT NULL UNIQUE,target_type TEXT NOT NULL,
                    target_id TEXT NOT NULL,target_name TEXT NOT NULL,
                    created_by_device_id TEXT,created_at INTEGER NOT NULL,
                    expires_at INTEGER NOT NULL,max_downloads INTEGER,
                    download_count INTEGER NOT NULL DEFAULT 0,
                    revoked_at INTEGER,last_download_at INTEGER);
                CREATE TABLE schema_migrations(version INTEGER PRIMARY KEY,
                    applied_at INTEGER);
                INSERT INTO schema_migrations VALUES(2,1),(3,1),(4,1),(5,1),(6,1);
                INSERT INTO albums VALUES('al1','Viaje',10,10);
                INSERT INTO files(id,name,folder,mime,size,sha256,object_path,
                    status,created_at,updated_at)
                    VALUES('f1','a.jpg','', 'image/jpeg',3,'a','/tmp/a',
                           'stored',10,10),
                          ('f2','b.jpg','', 'image/jpeg',3,'b','/tmp/b',
                           'stored',20,20);
                INSERT INTO album_files VALUES('al1','f2',200),('al1','f1',100);
            """)
            conn.commit(); conn.close()

            database = Database(config)
            database.migrate(); database.migrate()  # idempotente
            with database.connect() as c:
                versions = {r[0] for r in c.execute(
                    "SELECT version FROM schema_migrations")}
                self.assertEqual(versions, {2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19})
                album_cols = {r[1] for r in c.execute(
                    "PRAGMA table_info(albums)")}
                self.assertTrue(
                    {"template", "description", "accent", "cover_mode",
                     "chosen_cover_file_id", "sort_order"} <= album_cols)
                row = c.execute(
                    "SELECT template,description,accent,cover_mode,"
                    "chosen_cover_file_id,sort_order FROM albums "
                    "WHERE id='al1'").fetchone()
                self.assertEqual(
                    tuple(row),
                    ("minimal", "", "default", "auto", None,
                     "reverse_chronological"))
                # Posición por orden de incorporación (f1 antes que f2).
                positions = dict(c.execute(
                    "SELECT file_id,position FROM album_files").fetchall())
                self.assertEqual(positions, {"f1": 0, "f2": 1})

                # Valores ajenos se sanean sin tocar los válidos.
                c.execute(
                    "UPDATE albums SET template='neon',accent='#FF0000',"
                    "cover_mode='chosen',chosen_cover_file_id=NULL,"
                    "sort_order='random',description=? WHERE id='al1'",
                    ("x" * 600,))
            database.migrate()
            with database.connect() as c:
                row = c.execute(
                    "SELECT template,accent,cover_mode,sort_order,"
                    "length(description) FROM albums WHERE id='al1'"
                ).fetchone()
                self.assertEqual(
                    tuple(row),
                    ("minimal", "default", "auto",
                     "reverse_chronological", 500))


class AlbumThemeCrudTests(unittest.TestCase):
    def test_create_templates_defaults_and_validation(self):
        with TempDrive() as d:
            status, payload = d.request("POST", "/api/albums", {
                "name": "Ruta", "template": "viaje",
                "description": "  Primera línea\nSegunda  "})
            self.assertEqual(status, 201, payload)
            album = payload["album"]
            self.assertEqual(album["template"], "viaje")
            self.assertEqual(album["accent"], "oceano")       # sugerido
            self.assertEqual(album["sort_order"], "chronological")
            self.assertEqual(album["description"],
                             "Primera línea\nSegunda")
            self.assertEqual(album["cover_mode"], "auto")
            self.assertIsNone(album["chosen_cover_file_id"])
            self.assertFalse(album["cover_is_chosen"])

            # Explícito manda sobre la sugerencia de la plantilla.
            status, payload = d.request("POST", "/api/albums", {
                "name": "Casa", "template": "familia", "accent": "bosque",
                "sort_order": "name"})
            self.assertEqual(payload["album"]["accent"], "bosque")
            self.assertEqual(payload["album"]["sort_order"], "name")

            # Cliente viejo: solo nombre -> defectos legacy.
            legacy = make_album(d, "Viejo")
            self.assertEqual(
                (legacy["template"], legacy["accent"],
                 legacy["sort_order"], legacy["description"]),
                ("minimal", "default", "reverse_chronological", ""))

            for bad, code in (
                    ({"name": "X1", "template": "neon"},
                     "invalid_album_template"),
                    ({"name": "X2", "accent": "#FF0000"},
                     "invalid_album_accent"),
                    ({"name": "X3", "accent": "rojo"},
                     "invalid_album_accent"),
                    ({"name": "X4", "sort_order": "random"},
                     "invalid_album_sort_order"),
                    ({"name": "X5", "cover_mode": "fija"},
                     "invalid_album_cover_mode"),
                    ({"name": "X6", "description": "x" * 501},
                     "invalid_album_description"),
                    ({"name": "X7", "description": 42},
                     "invalid_album_description"),
                    ({"name": "X8", "cover_mode": "chosen"},
                     "invalid_cover"),
                    ({"name": "X9", "chosen_cover_file_id": "no-existe"},
                     "invalid_cover"),
                    ({"name": "XA", "manual_order": []},
                     "invalid_manual_order")):
                status, err = d.request("POST", "/api/albums", bad)
                self.assertEqual((status, err["code"]), (400, code), bad)

    def test_patch_partial_cover_fallback_and_audit(self):
        with TempDrive() as d:
            now = int(time.time())
            old, _ = upload_taken(d, "vieja.jpg", "Cam", b"o" * 100,
                                  "image/jpeg", now - 90000)
            new, _ = upload_taken(d, "nueva.jpg", "Cam", b"n" * 100,
                                  "image/jpeg", now - 3600)
            outside, _ = d.upload("fuera.jpg", "Cam", b"f" * 100,
                                  "image/jpeg")
            album = make_album(d, "Viaje")
            add(d, album["id"], [old["id"], new["id"]])
            # Portada automática: la reciente (sin miniaturas).
            got = d.request("GET", f"/api/albums/{album['id']}")[1]["album"]
            self.assertEqual(got["cover_file_id"], new["id"])
            self.assertEqual(got["auto_cover_file_id"], new["id"])

            # Portada inválida: fuera del álbum / inexistente / papelera.
            for cover in (outside["id"], "no-existe"):
                status, err = d.request(
                    "PATCH", f"/api/albums/{album['id']}",
                    {"chosen_cover_file_id": cover})
                self.assertEqual((status, err["code"]),
                                 (400, "invalid_cover"))
            d.request("DELETE", f"/api/files/{old['id']}")
            status, err = d.request(
                "PATCH", f"/api/albums/{album['id']}",
                {"chosen_cover_file_id": old["id"]})
            self.assertEqual((status, err["code"]), (400, "invalid_cover"))
            d.request("POST", f"/api/files/{old['id']}/restore", raw=b"")

            # Elegir la vieja: manda aunque no sea la automática.
            status, payload = d.request(
                "PATCH", f"/api/albums/{album['id']}", {
                    "template": "viaje", "accent": "bosque",
                    "description": "Ruta de verano",
                    "chosen_cover_file_id": old["id"]})
            self.assertEqual(status, 200, payload)
            themed = payload["album"]
            self.assertEqual(themed["cover_mode"], "chosen")
            self.assertEqual(themed["cover_file_id"], old["id"])
            self.assertEqual(themed["auto_cover_file_id"], new["id"])
            self.assertTrue(themed["cover_is_chosen"])
            # PATCH de plantilla no reescribió el orden guardado.
            self.assertEqual(themed["sort_order"], "reverse_chronological")

            # La elegida va a papelera: fallback automático, elección
            # conservada; un PATCH ajeno no falla por ello.
            d.request("DELETE", f"/api/files/{old['id']}")
            got = d.request("GET", f"/api/albums/{album['id']}")[1]["album"]
            self.assertEqual(got["cover_file_id"], new["id"])
            self.assertEqual(got["chosen_cover_file_id"], old["id"])
            self.assertFalse(got["cover_is_chosen"])
            status, _ = d.request(
                "PATCH", f"/api/albums/{album['id']}",
                {"description": "Sigue editable"})
            self.assertEqual(status, 200)
            # Reactivar explícitamente con la portada en papelera: 400.
            status, err = d.request(
                "PATCH", f"/api/albums/{album['id']}",
                {"cover_mode": "chosen"})
            self.assertEqual((status, err["code"]), (400, "invalid_cover"))
            # Al restaurarla, la elección vuelve sola.
            d.request("POST", f"/api/files/{old['id']}/restore", raw=b"")
            got = d.request("GET", f"/api/albums/{album['id']}")[1]["album"]
            self.assertEqual(got["cover_file_id"], old["id"])

            # Quitarla del álbum: fallback igual.
            d.request("POST", f"/api/albums/{album['id']}/files/remove",
                      {"file_ids": [old["id"]]})
            got = d.request("GET", f"/api/albums/{album['id']}")[1]["album"]
            self.assertEqual(got["cover_file_id"], new["id"])
            add(d, album["id"], [old["id"]])
            got = d.request("GET", f"/api/albums/{album['id']}")[1]["album"]
            self.assertEqual(got["cover_file_id"], old["id"])

            # Automática conserva la elección; null la olvida.
            status, payload = d.request(
                "PATCH", f"/api/albums/{album['id']}",
                {"cover_mode": "auto"})
            self.assertEqual(payload["album"]["cover_file_id"], new["id"])
            self.assertEqual(payload["album"]["chosen_cover_file_id"],
                             old["id"])
            status, payload = d.request(
                "PATCH", f"/api/albums/{album['id']}",
                {"chosen_cover_file_id": None})
            self.assertIsNone(payload["album"]["chosen_cover_file_id"])
            self.assertEqual(payload["album"]["cover_mode"], "auto")

            # PATCH vacío / desconocido y renombrar como cliente viejo.
            status, _err = d.request(
                "PATCH", f"/api/albums/{album['id']}", {})
            self.assertEqual(status, 400)
            status, payload = d.request(
                "PATCH", f"/api/albums/{album['id']}", {"name": "Ruta 2"})
            self.assertEqual(payload["album"]["name"], "Ruta 2")
            self.assertEqual(payload["album"]["template"], "viaje")

            with db(d).connect() as conn:
                events = [(r[0], r[1]) for r in conn.execute(
                    "SELECT event,detail FROM audit_log ORDER BY id")]
            self.assertIn("album_update", [e for e, _ in events])
            self.assertIn("album_rename", [e for e, _ in events])
            # La auditoría no lleva nombre ni descripción.
            self.assertFalse(any("Ruta" in (detail or "")
                                 or "verano" in (detail or "")
                                 for _e, detail in events))


class AlbumSortTests(unittest.TestCase):
    def _album_with_files(self, d):
        now = int(time.time())
        files = {}
        for name, taken in (("b.jpg", now - 1000), ("a.jpg", now - 3000),
                            ("c.jpg", now - 2000)):
            record, _ = upload_taken(
                d, name, "Cam", name.encode() * 20, "image/jpeg", taken)
            files[name] = record
        album = make_album(d, "Orden")
        add(d, album["id"], [files["b.jpg"]["id"], files["a.jpg"]["id"],
                             files["c.jpg"]["id"]])
        return album, files

    def test_sort_orders_and_cursors(self):
        with TempDrive() as d:
            album, _files = self._album_with_files(d)
            # Defecto legacy: fecha descendente.
            self.assertEqual(names(album_files(d, album["id"])),
                             ["b.jpg", "c.jpg", "a.jpg"])
            for sort, expected in (
                    ("chronological", ["a.jpg", "c.jpg", "b.jpg"]),
                    ("reverse_chronological", ["b.jpg", "c.jpg", "a.jpg"]),
                    ("name", ["a.jpg", "b.jpg", "c.jpg"]),
                    # Manual inicial = orden de incorporación.
                    ("manual", ["b.jpg", "a.jpg", "c.jpg"])):
                page = album_files(d, album["id"], f"?sort={sort}")
                self.assertEqual(names(page), expected, sort)
                self.assertEqual(page["sort_order"], sort)
                # Paginación completa sin repetir ni perder.
                seen, cursor = [], None
                while True:
                    query = f"?sort={sort}&limit=2"
                    if cursor:
                        query += f"&cursor={cursor}"
                    page = album_files(d, album["id"], query)
                    seen += names(page)
                    cursor = page["next_cursor"]
                    if not cursor:
                        break
                self.assertEqual(seen, expected, sort)

            # Cursor de un orden en otro: 400, no paginación silenciosa.
            page = album_files(d, album["id"], "?sort=name&limit=1")
            status, err = d.request(
                "GET", f"/api/albums/{album['id']}/files"
                       f"?sort=manual&cursor={page['next_cursor']}")
            self.assertEqual((status, err["code"]), (400, "invalid_cursor"))
            status, err = d.request(
                "GET", f"/api/albums/{album['id']}/files?sort=random")
            self.assertEqual((status, err["code"]),
                             (400, "invalid_album_sort_order"))

            # Orden guardado manda sin ?sort=.
            d.request("PATCH", f"/api/albums/{album['id']}",
                      {"sort_order": "chronological"})
            self.assertEqual(names(album_files(d, album["id"])),
                             ["a.jpg", "c.jpg", "b.jpg"])

    def test_manual_order_patch(self):
        with TempDrive() as d:
            album, files = self._album_with_files(d)
            outside, _ = d.upload("fuera.txt", "", b"fuera")
            status, err = d.request(
                "PATCH", f"/api/albums/{album['id']}",
                {"manual_order": [outside["id"]]})
            self.assertEqual((status, err["code"]),
                             (400, "invalid_manual_order"))
            # Parcial: listados primero, resto en su orden manual.
            status, payload = d.request(
                "PATCH", f"/api/albums/{album['id']}",
                {"manual_order": [files["c.jpg"]["id"],
                                  files["a.jpg"]["id"]]})
            self.assertEqual(status, 200, payload)
            self.assertEqual(payload["album"]["sort_order"], "manual")
            self.assertEqual(names(album_files(d, album["id"])),
                             ["c.jpg", "a.jpg", "b.jpg"])
            # Añadir después va al final del orden manual.
            extra, _ = d.upload("z.txt", "", b"zeta")
            add(d, album["id"], [extra["id"]])
            self.assertEqual(names(album_files(d, album["id"])),
                             ["c.jpg", "a.jpg", "b.jpg", "z.txt"])


class AlbumThemeBackupShareTests(unittest.TestCase):
    def test_backup_restore_preserves_theme_without_shares(self):
        with TempDrive() as d:
            now = int(time.time())
            a, _ = upload_taken(d, "a.jpg", "Cam", b"a" * 60,
                                "image/jpeg", now - 7200)
            b, _ = d.upload("b.txt", "Docs", b"b" * 40)
            status, payload = d.request("POST", "/api/albums", {
                "name": "Ruta", "template": "viaje",
                "description": "Verano", "accent": "atardecer"})
            album = payload["album"]
            add(d, album["id"], [b["id"], a["id"]])
            d.request("PATCH", f"/api/albums/{album['id']}", {
                "chosen_cover_file_id": a["id"],
                "manual_order": [a["id"], b["id"]]})
            # Enlace activo: no debe viajar en el paquete.
            status, share = d.request("POST", "/api/shares", {
                "target_type": "album", "target_id": album["id"],
                "expires_in_seconds": 3600})
            self.assertEqual(status, 201, share)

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
                "id": album["id"], "name": "Ruta", "template": "viaje",
                "description": "Verano", "accent": "atardecer",
                "cover_mode": "chosen", "chosen_cover_file_id": a["id"],
                "sort_order": "manual",
                # Orden manual guardado, no timeline.
                "file_ids": [a["id"], b["id"]],
            }])
            with tempfile.TemporaryDirectory() as tmp:
                catalog_path = Path(tmp) / "catalog.sqlite3"
                catalog_path.write_bytes(catalog_bytes)
                conn = sqlite3.connect(catalog_path)
                tables = {r[0] for r in conn.execute(
                    "SELECT name FROM sqlite_master WHERE type='table'")}
                self.assertNotIn("shares", tables)
                self.assertNotIn("devices", tables)
                conn.close()

                dest = Path(tmp) / "restored"
                report = restore_packages([package_path], dest)
                self.assertTrue(report["ok"], report)
                conn = sqlite3.connect(dest / "catalog.sqlite3")
                row = conn.execute(
                    "SELECT template,description,accent,cover_mode,"
                    "chosen_cover_file_id,sort_order FROM albums"
                ).fetchone()
                self.assertEqual(
                    row, ("viaje", "Verano", "atardecer", "chosen",
                          a["id"], "manual"))
                positions = dict(conn.execute(
                    "SELECT file_id,position FROM album_files").fetchall())
                self.assertEqual(positions, {a["id"]: 0, b["id"]: 1})
                tables = {r[0] for r in conn.execute(
                    "SELECT name FROM sqlite_master WHERE type='table'")}
                self.assertNotIn("shares", tables)
                self.assertNotIn("devices", tables)
                conn.close()

    def test_share_album_zip_in_saved_order(self):
        with TempDrive() as d:
            album, files = AlbumSortTests()._album_with_files(d)
            d.request("PATCH", f"/api/albums/{album['id']}",
                      {"manual_order": [files["c.jpg"]["id"],
                                        files["a.jpg"]["id"],
                                        files["b.jpg"]["id"]]})
            status, payload = d.request("POST", "/api/shares", {
                "target_type": "album", "target_id": album["id"],
                "expires_in_seconds": 3600})
            self.assertEqual(status, 201, payload)
            share = payload["share"]
            status, body = d.request(
                "GET", share["download_path"], auth=False)
            self.assertEqual(status, 200)
            with zipfile.ZipFile(io.BytesIO(body)) as archive:
                self.assertEqual(archive.namelist(),
                                 ["c.jpg", "a.jpg", "b.jpg"])


if __name__ == "__main__":
    unittest.main()
