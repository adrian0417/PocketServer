from __future__ import annotations

import hashlib
import json
import sqlite3
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

from redmi_drive.app import build_app, create_server
from redmi_drive.config import Config
from redmi_drive.db import Database
from redmi_drive.discovery import DiscoveryService
from redmi_drive.errors import ConflictError
from redmi_drive.validation import decode_cursor, encode_cursor, safe_folder_path, safe_logical_name


class TempDrive:
    def __init__(self, quota_bytes=10**9):
        self.quota_bytes = quota_bytes

    def __enter__(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.config = Config(root=root, data_dir=root / "data", host="127.0.0.1", port=0,
                             token="test-token", quota_bytes=self.quota_bytes,
                             backup_threshold_bytes=10**9, discovery_udp_port=0)
        self.server = create_server(self.config)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        return self

    def __exit__(self, *exc):
        self.server.shutdown()
        self.server.server_close()
        self.tmp.cleanup()

    def request(self, method, path, payload=None, *, auth=True, raw=None, headers=None):
        data = raw
        hdrs = dict(headers or {})
        if payload is not None:
            data = json.dumps(payload).encode()
            hdrs["Content-Type"] = "application/json"
        if auth:
            hdrs["Authorization"] = "Bearer test-token"
        req = urllib.request.Request(f"http://127.0.0.1:{self.port}{path}", data=data,
                                     method=method, headers=hdrs)
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                body = resp.read()
                return resp.status, json.loads(body) if body and resp.headers.get_content_type() == "application/json" else body
        except urllib.error.HTTPError as exc:
            body = exc.read()
            try:
                return exc.code, json.loads(body)
            except Exception:
                return exc.code, body

    def upload(self, name="foto.txt", folder="Pictures/Camera", content=b"hola drive", mime="text/plain"):
        sha = hashlib.sha256(content).hexdigest()
        status, init = self.request("POST", "/api/uploads", {
            "name": name, "folder": folder, "mime": mime, "size": len(content), "sha256": sha})
        assert status == 201, init
        if init.get("deduplicated"):
            return init["file"], True
        upload_id = init["upload_id"]
        status, patched = self.request("PATCH", f"/api/uploads/{upload_id}", raw=content,
                                       headers={"Upload-Offset": "0"})
        assert status == 200, patched
        status, done = self.request("POST", f"/api/uploads/{upload_id}/complete", raw=b"")
        assert status == 201, done
        return done["file"], False


class ValidationTests(unittest.TestCase):
    def test_names_paths_cursor(self):
        self.assertEqual(safe_logical_name("../a/b.txt"), "b.txt")
        self.assertEqual(safe_folder_path("/Pictures//../Camera/"), "Pictures/Camera")
        self.assertEqual(decode_cursor(encode_cursor(123, "abc")), (123, "abc"))


class MigrationTests(unittest.TestCase):
    def test_legacy_schema_backfills_folders_idempotently(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            config = Config(root=root, data_dir=root / "data", token="t")
            config.ensure_layout()
            conn = sqlite3.connect(config.db_path)
            conn.executescript("""
                CREATE TABLE files(id TEXT PRIMARY KEY,name TEXT,folder TEXT,mime TEXT,size INTEGER,
                    sha256 TEXT,object_path TEXT,thumb_path TEXT,preview_path TEXT,status TEXT,
                    derivative_error TEXT,created_at INTEGER,backup_ready_at INTEGER,
                    backed_up_at INTEGER,deleted_at INTEGER);
                CREATE TABLE uploads(id TEXT PRIMARY KEY,name TEXT,folder TEXT,mime TEXT,
                    expected_size INTEGER,expected_sha256 TEXT,offset INTEGER,temp_path TEXT,
                    status TEXT,file_id TEXT,created_at INTEGER,updated_at INTEGER);
                CREATE TABLE backups(id TEXT PRIMARY KEY,filename TEXT UNIQUE,package_path TEXT,
                    package_sha256 TEXT,size INTEGER,file_count INTEGER,created_at INTEGER,confirmed_at INTEGER);
                CREATE TABLE backup_items(backup_id TEXT,file_id TEXT,PRIMARY KEY(backup_id,file_id));
            """)
            conn.execute("INSERT INTO files VALUES('f1','a.jpg','Pictures/Camera','image/jpeg',3,?,? ,NULL,NULL,'stored',NULL,10,NULL,NULL,NULL)",
                         ("a" * 64, "/tmp/obj"))
            conn.commit(); conn.close()
            db = Database(config)
            db.migrate(); db.migrate()
            with db.connect() as c:
                self.assertEqual(c.execute("SELECT COUNT(*) FROM files").fetchone()[0], 1)
                self.assertEqual(c.execute("SELECT COUNT(*) FROM folders").fetchone()[0], 2)
                row = c.execute("SELECT folder_id,favorite,updated_at FROM files WHERE id='f1'").fetchone()
                self.assertIsNotNone(row[0]); self.assertEqual(row[1], 0); self.assertEqual(row[2], 10)
                paths = [r[0] for r in c.execute("SELECT path FROM folders ORDER BY path")]
                self.assertEqual(paths, ["Pictures", "Pictures/Camera"])


class HttpCrudTests(unittest.TestCase):
    def test_apk_compatibility_and_file_crud(self):
        with TempDrive() as d:
            status, health = d.request("GET", "/health", auth=False)
            self.assertEqual(status, 200)
            # Wire legacy permanente: APK pre-rebrand solo acepta
            # service="redmi-drive"; nombre actual en service_name.
            self.assertEqual(health["service"], "redmi-drive")
            self.assertEqual(health["service_name"], "neststore")
            self.assertEqual(health["brand"], "NestStore")
            self.assertEqual(health["legacy_service"], "redmi-drive")
            self.assertEqual(health["accepted_services"],
                             ["neststore", "redmi-drive"])
            self.assertEqual(health["service_type"],
                             "_neststore._tcp.local")
            self.assertEqual(health["legacy_service_type"],
                             "_redmidrive._tcp.local")
            self.assertEqual(health["version"], "1.36.2")
            self.assertTrue(health["server_id"])
            self.assertEqual(d.request("GET", "/api/stats", auth=False)[0], 401)
            self.assertEqual(d.request("GET", "/api/stats")[0], 200)

            content = b"x" * 1000
            sha = hashlib.sha256(content).hexdigest()
            status, init = d.request("POST", "/api/uploads", {
                "name": "a.txt", "folder": "Pictures/Camera", "mime": "text/plain",
                "size": len(content), "sha256": sha})
            self.assertEqual(status, 201)
            uid = init["upload_id"]
            status, err = d.request("PATCH", f"/api/uploads/{uid}", raw=content[:10],
                                    headers={"Upload-Offset": "5"})
            self.assertEqual(status, 409); self.assertEqual(err["offset"], 0)
            d.request("PATCH", f"/api/uploads/{uid}", raw=content[:400], headers={"Upload-Offset": "0"})
            status, state = d.request("GET", f"/api/uploads/{uid}")
            self.assertEqual(state["offset"], 400)
            d.request("PATCH", f"/api/uploads/{uid}", raw=content[400:], headers={"Upload-Offset": "400"})
            status, done = d.request("POST", f"/api/uploads/{uid}/complete", raw=b"")
            self.assertEqual(status, 201)
            file_id = done["file"]["id"]
            status, again = d.request("POST", f"/api/uploads/{uid}/complete", raw=b"")
            self.assertEqual(status, 200); self.assertTrue(again["already_complete"])

            dedup, is_dedup = d.upload("copia.txt", "Otra", content)
            self.assertTrue(is_dedup)
            self.assertEqual(dedup["folder"], "Otra")
            self.assertIsNotNone(dedup["folder_id"])

            status, got = d.request("GET", f"/api/files/{file_id}")
            self.assertEqual(got["file"]["name"], "a.txt")
            status, patched = d.request("PATCH", f"/api/files/{file_id}",
                                        {"name": "renombrado.txt", "favorite": True, "folder": "Favoritos"})
            self.assertEqual(patched["file"]["name"], "renombrado.txt")
            self.assertTrue(patched["file"]["favorite"])
            self.assertEqual(patched["file"]["folder"], "Favoritos")
            status, listed = d.request("GET", "/api/files?favorite=true&q=renombrado")
            self.assertEqual([f["id"] for f in listed["files"]], [file_id])
            status, downloaded = d.request("GET", f"/api/files/{file_id}/download")
            self.assertEqual(downloaded, content)

            # Trash/restore/purge with shared object refcount.
            self.assertEqual(d.request("DELETE", f"/api/files/{file_id}")[0], 200)
            status, trash = d.request("GET", "/api/files?trashed=true")
            self.assertEqual([f["id"] for f in trash["files"]], [file_id])
            status, restored = d.request("POST", f"/api/files/{file_id}/restore", raw=b"")
            self.assertTrue(restored["restored"])
            d.request("DELETE", f"/api/files/{file_id}")
            status, purged = d.request("DELETE", f"/api/files/{file_id}/purge")
            self.assertFalse(purged["object_deleted"])  # dedup copy still references it
            # Archivo dedup + su versión inicial (v1.15.0).
            self.assertEqual(purged["remaining_object_references"], 2)
            status, downloaded = d.request("GET", f"/api/files/{dedup['id']}/download")
            self.assertEqual(downloaded, content)
            d.request("DELETE", f"/api/files/{dedup['id']}")
            status, purged2 = d.request("DELETE", f"/api/files/{dedup['id']}/purge")
            self.assertTrue(purged2["object_deleted"])

    def test_cursor_and_offset_pagination(self):
        with TempDrive() as d:
            ids = [d.upload(f"f{i}.txt", "", f"contenido-{i}".encode())[0]["id"] for i in range(5)]
            status, page1 = d.request("GET", "/api/files?limit=2")
            self.assertEqual(len(page1["files"]), 2)
            self.assertIsNotNone(page1["next_cursor"])
            status, page2 = d.request("GET", f"/api/files?limit=2&cursor={page1['next_cursor']}")
            seen = [f["id"] for f in page1["files"] + page2["files"]]
            self.assertEqual(len(seen), len(set(seen)))
            status, offset_page = d.request("GET", "/api/files?limit=2&offset=2")
            self.assertEqual([f["id"] for f in offset_page["files"]],
                             [f["id"] for f in page2["files"]])

    def test_folders_crud_cycles_and_delete_guard(self):
        with TempDrive() as d:
            status, parent = d.request("POST", "/api/folders", {"name": "Pictures"})
            self.assertEqual(status, 201)
            parent_id = parent["folder"]["id"]
            status, child = d.request("POST", "/api/folders", {"name": "Camera", "parent_id": parent_id})
            child_id = child["folder"]["id"]
            self.assertEqual(child["folder"]["path"], "Pictures/Camera")
            self.assertEqual(d.request("POST", "/api/folders", {"name": "Camera", "parent_id": parent_id})[0], 409)
            status, err = d.request("PATCH", f"/api/folders/{parent_id}", {"parent_id": child_id})
            self.assertEqual(status, 409)
            file, _ = d.upload("x.txt", "Pictures/Camera", b"xyz")
            status, err = d.request("DELETE", f"/api/folders/{child_id}")
            self.assertEqual(status, 409)
            status, renamed = d.request("PATCH", f"/api/folders/{parent_id}", {"name": "Fotos"})
            self.assertEqual(renamed["folder"]["path"], "Fotos")
            status, got = d.request("GET", f"/api/files/{file['id']}")
            self.assertEqual(got["file"]["folder"], "Fotos/Camera")
            status, listed = d.request("GET", "/api/folders")
            paths = {f["path"] for f in listed["folders"]}
            self.assertIn("Fotos/Camera", paths)
            status, empty = d.request("POST", "/api/folders", {"path": "Vacia/Sub"})
            sub_id = empty["folder"]["id"]
            self.assertEqual(d.request("DELETE", f"/api/folders/{sub_id}")[0], 200)

    def test_folder_recursive_aggregates_empty_and_trash_only(self):
        with TempDrive() as d:
            # Padre sin directos, hijo con archivos; vacía; solo papelera.
            f1, _ = d.upload("a.txt", "Pictures/Camera", b"12345")
            f2, _ = d.upload("b.txt", "Pictures/Camera", b"1234567")
            gone, _ = d.upload("c.txt", "SoloPapelera", b"xyz")
            d.request("POST", "/api/folders", {"path": "Vacia/Sub"})
            status, _ = d.request("DELETE", f"/api/files/{gone['id']}")
            self.assertEqual(status, 200)
            status, listed = d.request("GET", "/api/folders")
            self.assertEqual(status, 200)
            by_path = {f["path"]: f for f in listed["folders"]}
            pictures = by_path["Pictures"]
            self.assertEqual(pictures["file_count"], 0)  # directos
            self.assertEqual(pictures["recursive_file_count"], 2)
            self.assertEqual(pictures["recursive_size"], 12)
            self.assertEqual(pictures["nonempty_child_folder_count"], 1)
            self.assertIsNotNone(pictures["latest_file_at"])
            camera = by_path["Pictures/Camera"]
            self.assertEqual(camera["recursive_file_count"], 2)
            # Sin miniaturas (txt): portada ausente, no error.
            self.assertIsNone(camera["cover_file_id"])
            self.assertEqual(by_path["Vacia"]["recursive_file_count"], 0)
            self.assertEqual(by_path["Vacia/Sub"]["recursive_file_count"], 0)
            trash_only = by_path["SoloPapelera"]
            self.assertEqual(trash_only["recursive_file_count"], 0)
            self.assertEqual(trash_only["recursive_trashed_count"], 1)
            # Filtro por padre conserva agregados recursivos.
            status, children = d.request(
                "GET", f"/api/folders?parent_id={pictures['id']}")
            self.assertEqual([c["path"] for c in children["folders"]],
                             ["Pictures/Camera"])
            self.assertEqual(children["folders"][0]["recursive_file_count"], 2)
            status, got = d.request("GET", f"/api/folders/{pictures['id']}")
            self.assertEqual(got["folder"]["recursive_file_count"], 2)

    def test_upload_cancel_cleanup_and_backups_crud(self):
        with TempDrive() as d:
            file, _ = d.upload("b.txt", "Docs", b"backup-content")
            status, init = d.request("POST", "/api/uploads", {
                "name": "cancel.txt", "folder": "", "mime": "text/plain", "size": 10, "sha256": ""})
            uid = init["upload_id"]
            d.request("PATCH", f"/api/uploads/{uid}", raw=b"123", headers={"Upload-Offset": "0"})
            status, cancelled = d.request("DELETE", f"/api/uploads/{uid}")
            self.assertTrue(cancelled["cancelled"])
            self.assertEqual(d.request("GET", f"/api/uploads/{uid}")[0], 404)

            # Orphan cleanup only removes stale incomplete uploads.
            app = d.server.drive_app
            status, init2 = d.request("POST", "/api/uploads", {
                "name": "vieja.txt", "folder": "", "mime": "text/plain", "size": 10, "sha256": ""})
            old_id = init2["upload_id"]
            with app.db.connect() as conn:
                conn.execute("UPDATE uploads SET updated_at=1 WHERE id=?", (old_id,))
            status, init3 = d.request("POST", "/api/uploads", {
                "name": "activa.txt", "folder": "", "mime": "text/plain", "size": 10, "sha256": ""})
            active_id = init3["upload_id"]
            result = app.uploads.cleanup_orphans(max_age_seconds=3600, now=10_000_000)
            self.assertEqual(result["upload_ids"], [old_id])
            self.assertEqual(d.request("GET", f"/api/uploads/{active_id}")[0], 200)
            status, cleaned = d.request("POST", "/api/maintenance/uploads/cleanup",
                                        {"max_age_seconds": 999999999})
            self.assertEqual(cleaned["cleaned"], 0)

            status, backup = d.request("POST", "/api/backups", raw=b"")
            self.assertEqual(status, 201)
            backup_id = backup["id"]
            status, listed = d.request("GET", "/api/backups")
            self.assertEqual([b["id"] for b in listed["backups"]], [backup_id])
            status, got = d.request("GET", f"/api/backups/{backup_id}")
            self.assertEqual(got["backup"]["file_count"], 1)
            status, package = d.request("GET", f"/api/backups/{backup_id}/download")
            self.assertGreater(len(package), 100)
            status, confirmed = d.request("POST", f"/api/backups/{backup_id}/confirm", {"evidence": {"type": "verified_download", "sha256": backup["sha256"], "size": backup["size"], "external_copy_ack": True}})
            self.assertTrue(confirmed["confirmed"])


class GenericFilesTests(unittest.TestCase):
    """v1.5.0: cualquier tipo de archivo, no solo fotos."""

    def test_pdf_zip_video_upload_dedup_resume_range_and_backup(self):
        import io
        import tarfile
        with TempDrive() as d:
            pdf = b"%PDF-1.7\n" + b"contenido-pdf" * 50
            zip_bytes = b"PK\x03\x04" + b"zipdata" * 80
            video = bytes(range(256)) * 40
            files = {}
            for name, content, mime in (
                ("informe.pdf", pdf, "application/pdf"),
                ("copia.zip", zip_bytes, "application/zip"),
            ):
                record, dedup = d.upload(name, "Documentos", content, mime)
                self.assertFalse(dedup)
                self.assertEqual(record["mime"], mime)
                self.assertFalse(record["has_thumbnail"])
                files[name] = (record, content)

            # Vídeo con reanudación: fragmento parcial, offset, resto.
            sha = hashlib.sha256(video).hexdigest()
            status, init = d.request("POST", "/api/uploads", {
                "name": "clip.mp4", "folder_id": None, "mime": "video/mp4",
                "size": len(video), "sha256": sha})
            self.assertEqual(status, 201, init)
            uid = init["upload_id"]
            d.request("PATCH", f"/api/uploads/{uid}", raw=video[:1000],
                      headers={"Upload-Offset": "0"})
            status, state = d.request("GET", f"/api/uploads/{uid}")
            self.assertEqual(state["offset"], 1000)
            d.request("PATCH", f"/api/uploads/{uid}", raw=video[1000:],
                      headers={"Upload-Offset": "1000"})
            status, done = d.request("POST", f"/api/uploads/{uid}/complete", raw=b"")
            self.assertEqual(status, 201, done)
            video_record = done["file"]
            self.assertEqual(video_record["folder"], "")
            files["clip.mp4"] = (video_record, video)

            # Descarga íntegra (hash idéntico), Range y sin miniatura.
            for record, content in files.values():
                status, downloaded = d.request(
                    "GET", f"/api/files/{record['id']}/download")
                self.assertEqual(status, 200)
                self.assertEqual(
                    hashlib.sha256(downloaded).hexdigest(), record["sha256"])
                self.assertEqual(
                    d.request("GET", f"/api/files/{record['id']}/thumbnail")[0], 404)
                self.assertEqual(
                    d.request("GET", f"/api/files/{record['id']}/download",
                              auth=False)[0], 401)
            status, part = d.request(
                "GET", f"/api/files/{video_record['id']}/download",
                headers={"Range": "bytes=100-199"})
            self.assertEqual(status, 206)
            self.assertEqual(part, video[100:200])
            status, suffix = d.request(
                "GET", f"/api/files/{video_record['id']}/download",
                headers={"Range": "bytes=-16"})
            self.assertEqual((status, suffix), (206, video[-16:]))
            self.assertEqual(d.request(
                "GET", f"/api/files/{video_record['id']}/download",
                headers={"Range": "bytes=999999-"} )[0], 416)

            # Dedup de no-imagen y archivo vacío.
            again, dedup = d.upload("informe-copia.pdf", "Otra", pdf, "application/pdf")
            self.assertTrue(dedup)
            empty, _ = d.upload("vacio.bin", "", b"", "application/octet-stream")
            self.assertEqual(empty["size"], 0)

            # El backup incluye los no-imagen.
            status, backup = d.request("POST", "/api/backups", raw=b"")
            self.assertEqual(status, 201, backup)
            status, package = d.request(
                "GET", f"/api/backups/{backup['id']}/download")
            with tarfile.open(fileobj=io.BytesIO(package), mode="r:gz") as tar:
                manifest = json.loads(
                    tar.extractfile("manifest.json").read().decode())
            names = {item["name"] for item in manifest["files"]}
            self.assertTrue(
                {"informe.pdf", "copia.zip", "clip.mp4", "vacio.bin"} <= names)

    def test_mime_validation_and_quota(self):
        with TempDrive(quota_bytes=100) as d:
            status, err = d.request("POST", "/api/uploads", {
                "name": "x.bin", "folder": "", "mime": "esto no es mime",
                "size": 1, "sha256": ""})
            self.assertEqual(status, 400)
            self.assertIn("MIME", err["error"])
            # Parámetros MIME se normalizan.
            record, _ = d.upload("nota.txt", "", b"a" * 60,
                                 "text/plain; charset=utf-8")
            self.assertEqual(record["mime"], "text/plain")
            # Otro contenido distinto que supera la cuota -> 413 claro.
            status, err = d.request("POST", "/api/uploads", {
                "name": "grande.bin", "folder": "",
                "mime": "application/octet-stream", "size": 60,
                "sha256": hashlib.sha256(b"b" * 60).hexdigest()})
            self.assertEqual(status, 413, err)
            self.assertEqual(err["code"], "quota_exceeded")
            # Deduplicar lo ya almacenado no consume cuota.
            _, dedup = d.upload("nota-copia.txt", "", b"a" * 60, "text/plain")
            self.assertTrue(dedup)
            # Tamaño incoherente con el hash conocido -> 400.
            status, _ = d.request("POST", "/api/uploads", {
                "name": "mal.txt", "folder": "", "mime": "text/plain",
                "size": 61, "sha256": hashlib.sha256(b"a" * 60).hexdigest()})
            self.assertEqual(status, 400)

    def test_parse_range(self):
        from redmi_drive.http.handlers import parse_range
        self.assertIsNone(parse_range(None, 100))
        self.assertEqual(parse_range("bytes=0-", 100), (0, 99))
        self.assertEqual(parse_range("bytes=10-20", 100), (10, 20))
        self.assertEqual(parse_range("bytes=-5", 100), (95, 99))
        self.assertEqual(parse_range("bytes=90-999", 100), (90, 99))
        for bad in ("bytes=100-", "bytes=50-40", "items=0-1", "bytes=0-1,3-4"):
            with self.assertRaises(ValueError):
                parse_range(bad, 100)


class DiscoveryTests(unittest.TestCase):
    def test_mdns_response_and_broadcast_payload(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            config = Config(root=root, data_dir=root / "data", token="t", port=8080)
            app = build_app(config)
            discovery = DiscoveryService(config, app.stats)
            import struct
            query = struct.pack(">HHHHHH", 0, 0, 1, 0, 0, 0) + DiscoveryService._dns_name(
                "_redmidrive._tcp.local") + struct.pack(">HH", 12, 1)
            built = discovery._mdns_response(query, "192.168.1.50")
            self.assertIsNotNone(built)
            self.assertIn(b"_redmidrive", built[0])
            # El tipo nuevo también responde (ambos service_type).
            query2 = struct.pack(">HHHHHH", 0, 0, 1, 0, 0, 0) + DiscoveryService._dns_name(
                "_neststore._tcp.local") + struct.pack(">HH", 12, 1)
            built2 = discovery._mdns_response(query2, "192.168.1.50")
            self.assertIsNotNone(built2)
            self.assertIn(b"_neststore", built2[0])
            payload = discovery._broadcast_payload({"nonce": "n1"})
            # Broadcast hereda health: wire legacy + nombre actual.
            self.assertEqual(payload["service"], "redmi-drive")
            self.assertEqual(payload["service_name"], "neststore")
            self.assertEqual(payload["brand"], "NestStore")
            self.assertEqual(payload["legacy_service"], "redmi-drive")
            self.assertTrue(payload["server_id"])
            self.assertEqual(payload["nonce"], "n1")
            self.assertEqual(payload["port"], 8080)


if __name__ == "__main__":
    unittest.main()


class AppUpdateTests(unittest.TestCase):
    def test_no_update_auth_publish_download_and_validation(self):
        with TempDrive() as d:
            self.assertEqual(d.request("GET", "/api/app-update", auth=False)[0], 401)
            status, payload = d.request("GET", "/api/app-update")
            self.assertEqual(status, 404)
            self.assertEqual(payload["code"], "no_update")
            self.assertEqual(d.request("GET", "/api/app-update/download")[0], 404)

            apk = Path(d.tmp.name) / "app.apk"
            content = b"PK\x03\x04" + b"fake-apk" * 100
            apk.write_bytes(content)
            manifest = d.server.drive_app.updates.publish(
                apk, package="es.redmidrive.app", version_code=4,
                version_name="1.3.0", notes="Autoactualización")
            self.assertEqual(manifest["sha256"], hashlib.sha256(content).hexdigest())
            self.assertEqual(manifest["size"], len(content))

            status, payload = d.request("GET", "/api/app-update")
            self.assertEqual(status, 200)
            self.assertEqual(payload["update"]["version_code"], 4)
            self.assertEqual(d.request("GET", "/api/app-update/download", auth=False)[0], 401)
            status, downloaded = d.request("GET", "/api/app-update/download")
            self.assertEqual(status, 200)
            self.assertEqual(downloaded, content)

    def test_manifest_path_traversal_and_hash_mismatch_rejected(self):
        from redmi_drive.errors import DriveError
        from redmi_drive.services.updates import validate_manifest
        base = {"package": "es.redmidrive.app", "version_code": 4,
                "version_name": "1.3.0", "sha256": "a" * 64, "size": 10,
                "filename": "../token.txt"}
        with self.assertRaises(DriveError):
            validate_manifest(base)
        with TempDrive() as d:
            apk = Path(d.tmp.name) / "app.apk"
            apk.write_bytes(b"1234567890")
            d.server.drive_app.updates.publish(
                apk, package="es.redmidrive.app", version_code=4, version_name="1.3.0")
            published = d.config.updates_dir / "neststore-v1.3.0.apk"
            published.write_bytes(b"0987654321")  # same size, wrong hash
            d.server.drive_app.updates._verified = None
            self.assertEqual(d.request("GET", "/api/app-update")[0], 422)
            self.assertEqual(d.request("GET", "/api/app-update/download")[0], 422)
