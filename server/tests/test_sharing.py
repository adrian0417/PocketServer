"""v1.12.0: compartir temporal LAN (archivo/carpeta/álbum).

Token solo como SHA-256, caducidad cerrada, límite, revocación,
ZIP en streaming con nombres seguros, errores públicos genéricos,
rate limit de intentos, invalidación al borrar y backups sin enlaces.
"""
from __future__ import annotations

import hashlib
import io
import json
import sqlite3
import sys
import tarfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "tools"))

from test_security import ClockDrive, pair
from test_security import full_request as _full_request  # noqa: E402
from test_server import TempDrive  # noqa: E402
from restore_backup import restore_packages  # noqa: E402

from redmi_drive.auth import redact_log  # noqa: E402
from redmi_drive.services.sharing import (  # noqa: E402
    dedupe_arcnames, hash_share_token, safe_zip_segment, stream_zip,
    ZipEntry)


def full_request(drive, method, path, *, token="test-token", **kwargs):
    return _full_request(drive, method, path, token=token, **kwargs)


def create_share(drive, target_type, target_id, *, expires=900,
                 max_downloads=None, token="test-token"):
    payload = {"target_type": target_type, "target_id": target_id,
               "expires_in_seconds": expires}
    if max_downloads is not None:
        payload["max_downloads"] = max_downloads
    return full_request(drive, "POST", "/api/shares", token=token,
                        payload=payload)


def upload(drive, name="a.txt", folder="", content=b"a"):
    sha = hashlib.sha256(content).hexdigest()
    status, _h, _b, init = full_request(
        drive, "POST", "/api/uploads",
        payload={"name": name, "folder": folder, "mime": "text/plain",
                 "size": len(content), "sha256": sha})
    assert status == 201, init
    if init.get("deduplicated"):
        return init["file"]
    upload_id = init["upload_id"]
    status, _h, _b, patched = full_request(
        drive, "PATCH", f"/api/uploads/{upload_id}", raw=content,
        headers={"Upload-Offset": "0"})
    assert status == 200, patched
    status, _h, _b, done = full_request(
        drive, "POST", f"/api/uploads/{upload_id}/complete", raw=b"")
    assert status == 201, done
    return done["file"]


def db(drive):
    conn = sqlite3.connect(drive.config.db_path)
    conn.row_factory = sqlite3.Row
    return conn


class ShareFileTests(unittest.TestCase):
    def test_create_page_download_range_head_and_hash_only(self):
        with TempDrive() as drive:
            file, _ = drive.upload(name="hola.txt", folder="Docs",
                                   content=b"hola drive")
            other, _ = drive.upload(name="secreto.txt", folder="Docs",
                                    content=b"no compartir")
            status, _h, _b, payload = create_share(
                drive, "file", file["id"], max_downloads=5)
            self.assertEqual(status, 201, payload)
            share = payload["share"]
            token = share["token"]
            self.assertGreaterEqual(len(token), 43)
            self.assertEqual(share["path"], f"/s/{token}")
            self.assertEqual(share["status"], "active")
            self.assertEqual(share["downloads_remaining"], 5)
            conn = db(drive)
            row = conn.execute("SELECT * FROM shares").fetchone()
            self.assertEqual(row["token_hash"], hash_share_token(token))
            self.assertNotIn(token, json.dumps(dict(row)))
            audit = conn.execute(
                "SELECT detail FROM audit_log WHERE event='share_create'"
            ).fetchone()[0]
            self.assertNotIn(token, audit)
            conn.close()

            # Lista autenticada: sin token ni hash.
            status, _h, body, listing = full_request(
                drive, "GET", "/api/shares")
            self.assertEqual(status, 200)
            self.assertNotIn(token.encode(), body)
            self.assertNotIn(b"token_hash", body)
            self.assertEqual(listing["shares"][0]["target_name"], "hola.txt")

            # Página pública: solo el objetivo, cabeceras seguras.
            status, headers, body, _ = full_request(
                drive, "GET", f"/s/{token}", token=None)
            self.assertEqual(status, 200)
            page = body.decode()
            self.assertIn("hola.txt", page)
            self.assertNotIn("secreto.txt", page)
            self.assertIn("caduca", page)
            self.assertEqual(headers["Cache-Control"], "no-store")
            self.assertEqual(headers["Referrer-Policy"], "no-referrer")
            self.assertIn("default-src 'none'",
                          headers["Content-Security-Policy"])
            self.assertEqual(headers["X-Content-Type-Options"], "nosniff")

            # HEAD no cuenta; Range válido sí; Range inválido 416 no.
            status, headers, body, _ = full_request(
                drive, "HEAD", f"/s/{token}/download", token=None)
            self.assertEqual((status, body), (200, b""))
            status, headers, body, _ = full_request(
                drive, "GET", f"/s/{token}/download", token=None,
                headers={"Range": "bytes=0-3"})
            self.assertEqual((status, body), (206, b"hola"))
            self.assertEqual(headers["Content-Range"], "bytes 0-3/10")
            status, _h, _b, _ = full_request(
                drive, "GET", f"/s/{token}/download", token=None,
                headers={"Range": "bytes=99-100"})
            self.assertEqual(status, 416)
            status, headers, body, _ = full_request(
                drive, "GET", f"/s/{token}/download", token=None)
            self.assertEqual((status, body), (200, b"hola drive"))
            self.assertIn("hola.txt", headers["Content-Disposition"])
            self.assertEqual(headers["Cache-Control"], "no-store")
            conn = db(drive)
            count = conn.execute(
                "SELECT download_count FROM shares").fetchone()[0]
            self.assertEqual(count, 2)
            details = [r[0] for r in conn.execute(
                "SELECT detail FROM audit_log WHERE event='share_download'")]
            self.assertTrue(all(token not in d for d in details))
            conn.close()

    def test_auth_and_validation(self):
        with TempDrive() as drive:
            file, _ = drive.upload(name="a.txt", content=b"a")
            for method, path, payload in (
                    ("POST", "/api/shares", {}),
                    ("GET", "/api/shares", None),
                    ("POST", "/api/shares/x/revoke", {})):
                status, _h, _b, _p = full_request(
                    drive, method, path, token=None, payload=payload)
                self.assertEqual(status, 401, path)
            for payload, code in (
                    ({"target_type": "file", "target_id": file["id"],
                      "expires_in_seconds": 60}, 400),
                    ({"target_type": "file", "target_id": file["id"],
                      "expires_in_seconds": 900, "max_downloads": 0}, 400),
                    ({"target_type": "file", "target_id": file["id"],
                      "expires_in_seconds": 900, "max_downloads": True}, 400),
                    ({"target_type": "otro", "target_id": file["id"],
                      "expires_in_seconds": 900}, 400),
                    ({"target_type": "file", "target_id": "nope",
                      "expires_in_seconds": 900}, 404),
                    ({"target_type": "file", "target_id": file["id"],
                      "expires_in_seconds": 900, "extra": 1}, 400)):
                status, _h, _b, body = full_request(
                    drive, "POST", "/api/shares", payload=payload)
                self.assertEqual(status, code, body)
            # Carpeta/álbum vacíos no se comparten.
            _s, _h, _b, folder = full_request(
                drive, "POST", "/api/folders", payload={"name": "Vacia"})
            status, _h, _b, body = create_share(
                drive, "folder", folder["folder"]["id"])
            self.assertEqual((status, body["code"]), (400, "share_empty"))
            _s, _h, _b, album = full_request(
                drive, "POST", "/api/albums", payload={"name": "Vacio"})
            status, _h, _b, body = create_share(
                drive, "album", album["album"]["id"])
            self.assertEqual((status, body["code"]), (400, "share_empty"))
            # En papelera no se comparte.
            drive.request("DELETE", f"/api/files/{file['id']}")
            status, _h, _b, _p = create_share(drive, "file", file["id"])
            self.assertEqual(status, 404)

    def test_device_token_can_manage_and_revoke_is_immediate(self):
        with TempDrive() as drive:
            file, _ = drive.upload(name="a.txt", content=b"a")
            device_token = pair(drive)["token"]
            status, _h, _b, payload = create_share(
                drive, "file", file["id"], token=device_token)
            self.assertEqual(status, 201, payload)
            share = payload["share"]
            status, _h, _b, revoked = full_request(
                drive, "POST", f"/api/shares/{share['id']}/revoke",
                token=device_token, payload={})
            self.assertEqual(status, 200)
            self.assertEqual(revoked["share"]["status"], "revoked")
            self.assertFalse(revoked["already_revoked"])
            status, _h, body, _ = full_request(
                drive, "GET", share["path"], token=None)
            self.assertEqual(status, 404)
            self.assertIn("no válido o caducado", body.decode())
            status, _h, _b, _p = full_request(
                drive, "GET", share["download_path"], token=None)
            self.assertEqual(status, 404)
            # Idempotente.
            status, _h, _b, again = full_request(
                drive, "POST", f"/api/shares/{share['id']}/revoke",
                payload={})
            self.assertTrue(again["already_revoked"])

    def test_limit_and_expiry_are_generic(self):
        with TempDrive() as drive:
            file, _ = drive.upload(name="a.txt", content=b"a")
            _s, _h, _b, payload = create_share(
                drive, "file", file["id"], max_downloads=1)
            share = payload["share"]
            status, _h, _b, _p = full_request(
                drive, "GET", share["download_path"], token=None)
            self.assertEqual(status, 200)
            status, _h, _b, body = full_request(
                drive, "GET", share["download_path"], token=None)
            self.assertEqual((status, body["code"]),
                             (404, "share_unavailable"))
            _s, _h, _b, listing = full_request(drive, "GET", "/api/shares")
            self.assertEqual(listing["shares"][0]["status"], "exhausted")
            # Caducidad: mismo error genérico, estado expired en lista.
            _s, _h, _b, payload = create_share(drive, "file", file["id"])
            share2 = payload["share"]
            conn = db(drive)
            conn.execute("UPDATE shares SET expires_at=expires_at-10000 "
                         "WHERE id=?", (share2["id"],))
            conn.commit(); conn.close()
            status, _h, body, _ = full_request(
                drive, "GET", share2["path"], token=None)
            self.assertEqual(status, 404)
            self.assertNotIn("a.txt", body.decode())
            _s, _h, _b, listing = full_request(drive, "GET", "/api/shares")
            by_id = {s["id"]: s for s in listing["shares"]}
            self.assertEqual(by_id[share2["id"]]["status"], "expired")

    def test_trash_invalidates_and_restore_does_not_resurrect(self):
        with TempDrive() as drive:
            file, _ = drive.upload(name="a.txt", content=b"a")
            _s, _h, _b, payload = create_share(drive, "file", file["id"])
            share = payload["share"]
            drive.request("DELETE", f"/api/files/{file['id']}")
            status, _h, _b, _p = full_request(
                drive, "GET", share["download_path"], token=None)
            self.assertEqual(status, 404)
            drive.request("POST", f"/api/files/{file['id']}/restore",
                          raw=b"")
            status, _h, _b, _p = full_request(
                drive, "GET", share["download_path"], token=None)
            self.assertEqual(status, 404)
            _s, _h, _b, listing = full_request(drive, "GET", "/api/shares")
            self.assertEqual(listing["shares"][0]["status"], "revoked")


class ShareZipTests(unittest.TestCase):
    def test_folder_zip_nested_dedupe_and_traversal_names(self):
        with TempDrive() as drive:
            drive.upload(name="foto.txt", folder="Viaje",
                         content=b"uno")
            drive.upload(name="foto.txt", folder="Viaje/Sub",
                         content=b"dos!")
            evil, _ = drive.upload(name="evil.txt", folder="Viaje",
                                   content=b"tres")
            drive.upload(name="fuera.txt", folder="Otra",
                         content=b"fuera")
            conn = db(drive)
            conn.execute("UPDATE files SET name='../../evil.txt' "
                         "WHERE id=?", (evil["id"],))
            folder_id = conn.execute(
                "SELECT id FROM folders WHERE path='Viaje'").fetchone()[0]
            conn.commit(); conn.close()
            _s, _h, _b, payload = create_share(drive, "folder", folder_id)
            share = payload["share"]
            self.assertEqual(share["file_count"], 3)
            status, headers, body, _ = full_request(
                drive, "GET", share["download_path"], token=None)
            self.assertEqual(status, 200)
            self.assertEqual(headers["Content-Type"], "application/zip")
            self.assertIn("Viaje.zip", headers["Content-Disposition"])
            with zipfile.ZipFile(io.BytesIO(body)) as archive:
                names = archive.namelist()
                self.assertEqual(archive.testzip(), None)
                contents = {n: archive.read(n) for n in names}
            self.assertIn("foto.txt", names)
            self.assertIn("Sub/foto.txt", names)
            self.assertTrue(all(".." not in n.split("/") for n in names))
            self.assertTrue(all(not n.startswith("/") for n in names))
            self.assertNotIn(b"fuera", contents.values())
            self.assertEqual(sorted(contents.values()),
                             [b"dos!", b"tres", b"uno"])

    def test_album_zip_and_delete_album_invalidates(self):
        with TempDrive() as drive:
            one, _ = drive.upload(name="a.txt", content=b"a")
            two, _ = drive.upload(name="a.txt", folder="Otra",
                                  content=b"b")
            _s, _h, _b, album = full_request(
                drive, "POST", "/api/albums", payload={"name": "Album"})
            album_id = album["album"]["id"]
            full_request(drive, "POST", f"/api/albums/{album_id}/files",
                         payload={"file_ids": [one["id"], two["id"]]})
            _s, _h, _b, payload = create_share(drive, "album", album_id)
            share = payload["share"]
            status, _h, body, _ = full_request(
                drive, "GET", share["download_path"], token=None)
            self.assertEqual(status, 200)
            with zipfile.ZipFile(io.BytesIO(body)) as archive:
                self.assertEqual(sorted(archive.namelist()),
                                 ["a (2).txt", "a.txt"])
            full_request(drive, "DELETE", f"/api/albums/{album_id}")
            status, _h, _b, _p = full_request(
                drive, "GET", share["download_path"], token=None)
            self.assertEqual(status, 404)
            # Los archivos se conservan.
            status, _h, _b, _p = full_request(
                drive, "GET", f"/api/files/{one['id']}")
            self.assertEqual(status, 200)

    def test_zip_limits(self):
        with ClockDrive(share_max_zip_files=1) as drive:
            upload(drive, name="a.txt", folder="C", content=b"a")
            upload(drive, name="b.txt", folder="C", content=b"b")
            conn = db(drive)
            folder_id = conn.execute(
                "SELECT id FROM folders WHERE path='C'").fetchone()[0]
            conn.close()
            status, _h, _b, body = create_share(drive, "folder", folder_id)
            self.assertEqual((status, body["code"]), (413, "share_too_large"))

    def test_zip_units(self):
        self.assertEqual(safe_zip_segment("../../etc/passwd"), "passwd")
        self.assertEqual(safe_zip_segment(".."), "archivo")
        self.assertEqual(safe_zip_segment("a/b\\c:d.txt"), "c_d.txt")
        self.assertEqual(dedupe_arcnames(["a.txt", "A.txt", "a.txt"]),
                         ["a.txt", "A (2).txt", "a (3).txt"])
        empty = b"".join(stream_zip([]))
        with zipfile.ZipFile(io.BytesIO(empty)) as archive:
            self.assertEqual(archive.namelist(), [])


class ShareSecurityTests(unittest.TestCase):
    def test_invalid_token_rate_limit_and_redaction(self):
        with ClockDrive(share_max_failures=3,
                        share_block_base_seconds=60) as drive:
            file = upload(drive, name="a.txt", content=b"a")
            _s, _h, _b, payload = create_share(drive, "file", file["id"])
            share = payload["share"]
            bad = "x" * 43
            for _ in range(3):
                status, _h, _b, _p = full_request(
                    drive, "GET", f"/s/{bad}", token=None)
                self.assertEqual(status, 404)
            status, headers, _b, body = full_request(
                drive, "GET", f"/s/{bad}", token=None)
            self.assertEqual(status, 429)
            self.assertIn("Retry-After", headers)
            # Ni siquiera el token bueno pasa durante el bloqueo.
            status, _h, _b, _p = full_request(
                drive, "GET", share["path"], token=None)
            self.assertEqual(status, 429)
            drive.now[0] += 61
            status, _h, _b, _p = full_request(
                drive, "GET", share["path"], token=None)
            self.assertEqual(status, 200)
            line = redact_log(f'"GET /s/{share["token"]}/download HTTP/1.1"')
            self.assertNotIn(share["token"], line)
            self.assertIn("/s/<redacted>/download", line)

    def test_backup_and_restore_never_carry_shares(self):
        with TempDrive() as drive:
            file, _ = drive.upload(name="a.txt", content=b"a")
            _s, _h, _b, payload = create_share(drive, "file", file["id"])
            token = payload["share"]["token"]
            status, _h, _b, backup = full_request(
                drive, "POST", "/api/backups", payload={})
            self.assertEqual(status, 201, backup)
            package = Path(drive.config.backups_dir) / backup["filename"]
            self.assertNotIn(token.encode(), package.read_bytes())
            with tarfile.open(package) as tar:
                catalog = tar.extractfile("catalog.sqlite3").read()
            tmp_catalog = Path(drive.tmp.name) / "catalog-check.sqlite3"
            tmp_catalog.write_bytes(catalog)
            conn = sqlite3.connect(tmp_catalog)
            tables = {r[0] for r in conn.execute(
                "SELECT name FROM sqlite_master WHERE type='table'")}
            conn.close()
            self.assertNotIn("shares", tables)
            dest = Path(drive.tmp.name) / "restored"
            stats = restore_packages([package], dest=dest)
            self.assertEqual(stats["shares_removed"], 0)
            conn = sqlite3.connect(dest / "catalog.sqlite3")
            tables = {r[0] for r in conn.execute(
                "SELECT name FROM sqlite_master WHERE type='table'")}
            conn.close()
            self.assertNotIn("shares", tables)


if __name__ == "__main__":
    unittest.main()
