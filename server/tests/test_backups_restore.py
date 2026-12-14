from __future__ import annotations

import hashlib
import io
import json
import sqlite3
import subprocess
import sys
import tarfile
import tempfile
import unittest
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "tools"))

from test_server import TempDrive  # noqa: E402
import restore_backup  # noqa: E402
from restore_backup import RestoreError, restore_packages  # noqa: E402


def request_with_headers(drive, method, path):
    req = urllib.request.Request(
        f"http://127.0.0.1:{drive.port}{path}", method=method,
        headers={"Authorization": "Bearer test-token"},
        data=b"" if method == "POST" else None)
    try:
        with urllib.request.urlopen(req, timeout=5) as resp:
            return resp.status, resp.headers, resp.read()
    except urllib.error.HTTPError as exc:
        return exc.code, exc.headers, exc.read()


def file_row(drive, file_id):
    app = drive.server.drive_app
    with app.db.connect() as conn:
        return dict(conn.execute("SELECT * FROM files WHERE id=?", (file_id,)).fetchone())


class BackupApiTests(unittest.TestCase):
    def test_create_ready_duplicate_download_headers_and_idempotent_confirm(self):
        with TempDrive() as d:
            status, err = d.request("POST", "/api/backups", raw=b"")
            self.assertEqual(status, 409)
            self.assertEqual(err["code"], "no_unbacked_files")

            file, _ = d.upload("a.txt", "Docs", b"contenido-a")
            status, backup = d.request("POST", "/api/backups", raw=b"")
            self.assertEqual(status, 201)
            self.assertEqual(backup["status"], "ready")
            self.assertFalse(backup["confirmed"])
            self.assertTrue(backup["package_available"])
            self.assertIsNone(backup["confirmed_at"])
            row = file_row(d, file["id"])
            self.assertIsNone(row["backed_up_at"])  # create never marks backed up
            self.assertIsNotNone(row["backup_ready_at"])

            # Exact duplicate creation is refused with the existing package.
            status, err = d.request("POST", "/api/backups", raw=b"")
            self.assertEqual(status, 409)
            self.assertEqual(err["code"], "backup_already_ready")
            self.assertEqual(err["backup"]["id"], backup["id"])
            self.assertEqual(err["backup"]["status"], "ready")

            status, headers, body = request_with_headers(
                d, "GET", f"/api/backups/{backup['id']}/download")
            self.assertEqual(status, 200)
            self.assertEqual(headers["X-Backup-SHA256"], backup["sha256"])
            self.assertEqual(int(headers["X-Backup-Size"]), backup["size"])
            self.assertEqual(headers["X-Backup-Id"], backup["id"])
            self.assertEqual(hashlib.sha256(body).hexdigest(), backup["sha256"])
            self.assertEqual(len(body), backup["size"])

            status, confirmed = d.request("POST", f"/api/backups/{backup['id']}/confirm", {"evidence": {"type": "verified_download", "sha256": backup["sha256"], "size": backup["size"], "external_copy_ack": True}})
            self.assertEqual(status, 200)
            self.assertTrue(confirmed["confirmed"])
            self.assertFalse(confirmed["already_confirmed"])
            self.assertEqual(confirmed["status"], "confirmed")
            first_ts = confirmed["confirmed_at"]
            self.assertEqual(file_row(d, file["id"])["backed_up_at"], first_ts)

            status, again = d.request("POST", f"/api/backups/{backup['id']}/confirm", {"evidence": {"type": "verified_download", "sha256": backup["sha256"], "size": backup["size"], "external_copy_ack": True}})
            self.assertEqual(status, 200)
            self.assertTrue(again["already_confirmed"])
            self.assertEqual(again["confirmed_at"], first_ts)  # unchanged

            status, listed = d.request("GET", "/api/backups")
            self.assertEqual(listed["backups"][0]["status"], "confirmed")
            self.assertTrue(listed["backups"][0]["confirmed"])
            self.assertTrue(listed["backups"][0]["package_available"])

            # Nothing pending now: no empty package.
            status, err = d.request("POST", "/api/backups", raw=b"")
            self.assertEqual((status, err["code"]), (409, "no_unbacked_files"))

            # Deleting a confirmed package locally is fine and idempotent
            # confirm still succeeds with the original timestamp.
            (d.config.backups_dir / backup["filename"]).unlink()
            status, got = d.request("GET", f"/api/backups/{backup['id']}")
            self.assertEqual(got["backup"]["status"], "confirmed")
            self.assertFalse(got["backup"]["package_available"])
            status, again = d.request("POST", f"/api/backups/{backup['id']}/confirm", {"evidence": {"type": "verified_download", "sha256": backup["sha256"], "size": backup["size"], "external_copy_ack": True}})
            self.assertEqual(status, 200)
            self.assertEqual(again["confirmed_at"], first_ts)
            status, err = d.request("GET", f"/api/backups/{backup['id']}/download")
            self.assertEqual((status, err["code"]), (409, "backup_package_missing"))

    def test_missing_or_corrupt_package_never_marks_files_and_can_regenerate(self):
        with TempDrive() as d:
            file, _ = d.upload("b.txt", "", b"contenido-b")
            _, backup = d.request("POST", "/api/backups", raw=b"")
            package = d.config.backups_dir / backup["filename"]
            package.unlink()

            status, got = d.request("GET", f"/api/backups/{backup['id']}")
            self.assertEqual(got["backup"]["status"], "missing")
            self.assertFalse(got["backup"]["package_available"])
            self.assertFalse(got["backup"]["confirmed"])

            status, err = d.request("GET", f"/api/backups/{backup['id']}/download")
            self.assertEqual((status, err["code"]), (409, "backup_package_missing"))
            status, err = d.request("POST", f"/api/backups/{backup['id']}/confirm", {"evidence": {"type": "verified_download", "sha256": backup["sha256"], "size": backup["size"], "external_copy_ack": True}})
            self.assertEqual((status, err["code"]), (409, "backup_package_missing"))
            self.assertIsNone(file_row(d, file["id"])["backed_up_at"])

            # A missing ready package does not block regenerating it.
            status, regenerated = d.request("POST", "/api/backups", raw=b"")
            self.assertEqual(status, 201)
            self.assertNotEqual(regenerated["id"], backup["id"])

            # Corrupt it in place (same size, wrong hash): confirm rejected.
            package2 = d.config.backups_dir / regenerated["filename"]
            data = bytearray(package2.read_bytes())
            data[len(data) // 2] ^= 0xFF
            package2.write_bytes(bytes(data))
            status, err = d.request(
                "POST", f"/api/backups/{regenerated['id']}/confirm", {"evidence": {"type": "verified_download", "sha256": regenerated["sha256"], "size": regenerated["size"], "external_copy_ack": True}})
            self.assertEqual((status, err["code"]), (422, "backup_package_corrupt"))
            self.assertEqual(err["expected_sha256"], regenerated["sha256"])
            self.assertIsNone(file_row(d, file["id"])["backed_up_at"])

            # Corrupt ready package can also be regenerated and confirmed.
            status, third = d.request("POST", "/api/backups", raw=b"")
            self.assertEqual(status, 201)
            status, confirmed = d.request("POST", f"/api/backups/{third['id']}/confirm", {"evidence": {"type": "verified_download", "sha256": third["sha256"], "size": third["size"], "external_copy_ack": True}})
            self.assertEqual(status, 200)
            self.assertIsNotNone(file_row(d, file["id"])["backed_up_at"])

    def test_new_file_after_ready_creates_superset_package(self):
        with TempDrive() as d:
            first, _ = d.upload("1.txt", "", b"uno")
            _, pkg_a = d.request("POST", "/api/backups", raw=b"")
            second, _ = d.upload("2.txt", "", b"dos")
            status, pkg_b = d.request("POST", "/api/backups", raw=b"")
            self.assertEqual(status, 201)
            self.assertEqual(pkg_b["file_count"], 2)  # superset, no hidden dependency
            status, confirmed = d.request("POST", f"/api/backups/{pkg_b['id']}/confirm", {"evidence": {"type": "verified_download", "sha256": pkg_b["sha256"], "size": pkg_b["size"], "external_copy_ack": True}})
            self.assertEqual(status, 200)
            backed = file_row(d, first["id"])["backed_up_at"]
            self.assertIsNotNone(backed)
            self.assertIsNotNone(file_row(d, second["id"])["backed_up_at"])
            # Confirming the older package afterwards keeps backed_up_at.
            status, _ = d.request("POST", f"/api/backups/{pkg_a['id']}/confirm", {"evidence": {"type": "verified_download", "sha256": pkg_a["sha256"], "size": pkg_a["size"], "external_copy_ack": True}})
            self.assertEqual(status, 200)
            self.assertEqual(file_row(d, first["id"])["backed_up_at"], backed)


class RestoreTests(unittest.TestCase):
    def _make_two_packages(self, d, external: Path):
        """file1 -> pkg1 (confirmed) -> file2 + incomplete upload -> pkg2."""
        file1, _ = d.upload("uno.txt", "Docs", b"contenido-uno")
        _, pkg1 = d.request("POST", "/api/backups", raw=b"")
        d.request("POST", f"/api/backups/{pkg1['id']}/confirm", {"evidence": {"type": "verified_download", "sha256": pkg1["sha256"], "size": pkg1["size"], "external_copy_ack": True}})
        file2, _ = d.upload("dos.txt", "Docs", b"contenido-dos")
        # Simulate derivatives that are not in the package and an
        # incomplete upload present in the catalog snapshot.
        app = d.server.drive_app
        with app.db.connect() as conn:
            conn.execute(
                "UPDATE files SET thumb_path='/old/x-thumb.webp',"
                " preview_path='/old/x-preview.webp', status='processed' WHERE id=?",
                (file2["id"],))
        status, init = d.request("POST", "/api/uploads", {
            "name": "incompleta.txt", "folder": "", "mime": "text/plain",
            "size": 10, "sha256": ""})
        self.assertEqual(status, 201)
        _, pkg2 = d.request("POST", "/api/backups", raw=b"")
        d.request("POST", f"/api/backups/{pkg2['id']}/confirm", {"evidence": {"type": "verified_download", "sha256": pkg2["sha256"], "size": pkg2["size"], "external_copy_ack": True}})
        paths = []
        for pkg in (pkg1, pkg2):
            src = d.config.backups_dir / pkg["filename"]
            dst = external / pkg["filename"]
            dst.write_bytes(src.read_bytes())
            (external / f"{pkg['filename']}.sha256").write_text(
                f"{pkg['sha256']}  {pkg['filename']}\n")
            paths.append(dst)
        return (file1, file2), (pkg1, pkg2), paths

    def test_restore_two_incremental_packages(self):
        with TempDrive() as d, tempfile.TemporaryDirectory() as tmp:
            external = Path(tmp) / "external"; external.mkdir()
            (file1, file2), (pkg1, pkg2), paths = self._make_two_packages(d, external)

            summary = restore_packages(paths, verify_only=True)
            self.assertTrue(summary["ok"])
            self.assertEqual(summary["catalog_files_live"], 2)
            self.assertEqual(summary["missing_live_count"], 0)

            dest = Path(tmp) / "restored"
            summary = restore_packages(paths, dest)
            self.assertTrue(summary["ok"])
            self.assertEqual(summary["objects_extracted"], 2)
            self.assertEqual(summary["uploads_cleaned"], 1)
            self.assertEqual(summary["derivatives_nulled"], 1)
            for name in ("objects", "derivatives", "uploads", "backups", "updates"):
                self.assertTrue((dest / name).is_dir(), name)
            self.assertFalse((dest / "token.txt").exists())
            self.assertFalse((dest / "server-id.txt").exists())

            conn = sqlite3.connect(dest / "catalog.sqlite3")
            conn.row_factory = sqlite3.Row
            rows = {r["id"]: dict(r) for r in conn.execute("SELECT * FROM files")}
            self.assertEqual(set(rows), {file1["id"], file2["id"]})
            for file_id, content in ((file1["id"], b"contenido-uno"),
                                     (file2["id"], b"contenido-dos")):
                row = rows[file_id]
                self.assertTrue(row["object_path"].startswith(str(dest / "objects")))
                self.assertEqual(Path(row["object_path"]).read_bytes(), content)
                self.assertIsNotNone(row["backed_up_at"])
            self.assertIsNone(rows[file2["id"]]["thumb_path"])
            self.assertIsNone(rows[file2["id"]]["preview_path"])
            self.assertEqual(rows[file2["id"]]["status"], "stored")
            self.assertEqual(
                conn.execute("SELECT COUNT(*) FROM uploads WHERE status='uploading'")
                .fetchone()[0], 0)
            backups = {r["id"]: dict(r) for r in conn.execute("SELECT * FROM backups")}
            self.assertEqual(set(backups), {pkg1["id"], pkg2["id"]})
            for pkg in (pkg1, pkg2):
                row = backups[pkg["id"]]
                self.assertEqual(row["package_path"],
                                 str(dest / "backups" / pkg["filename"]))
                self.assertIsNotNone(row["confirmed_at"])
            conn.close()

            # Non-empty dest is refused without --force, allowed with it.
            with self.assertRaises(RestoreError):
                restore_packages(paths, dest)
            summary = restore_packages(paths, dest, force=True, copy_packages=True)
            self.assertTrue(summary["ok"])
            self.assertTrue((dest / "backups" / pkg2["filename"]).is_file())

    def test_restore_incomplete_and_wrong_order_rejected(self):
        with TempDrive() as d, tempfile.TemporaryDirectory() as tmp:
            external = Path(tmp) / "external"; external.mkdir()
            _, _, paths = self._make_two_packages(d, external)
            dest = Path(tmp) / "restored"
            # Only the second incremental: file1's object is missing.
            with self.assertRaises(RestoreError) as ctx:
                restore_packages([paths[1]], dest)
            self.assertIn("paquete incremental anterior", str(ctx.exception))
            self.assertFalse(dest.exists())  # nothing written on failure
            summary = restore_packages([paths[1]], verify_only=True)
            self.assertFalse(summary["ok"])
            self.assertEqual(summary["missing_live_count"], 1)
            summary = restore_packages([paths[1]], dest, allow_incomplete=True)
            self.assertTrue(summary["ok"])
            self.assertEqual(summary["missing_live_count"], 1)
            # Wrong order and duplicates are rejected.
            with self.assertRaises(RestoreError):
                restore_packages([paths[1], paths[0]], verify_only=True)
            with self.assertRaises(RestoreError):
                restore_packages([paths[0], paths[0]], verify_only=True)

    def test_restore_rejects_traversal_symlink_and_corrupt_object(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)

            def make_package(name, members):
                path = tmp / name
                with tarfile.open(path, "w:gz") as tar:
                    for arcname, payload in members:
                        if payload == "SYMLINK":
                            info = tarfile.TarInfo(arcname)
                            info.type = tarfile.SYMTYPE
                            info.linkname = "/etc/passwd"
                            tar.addfile(info)
                        else:
                            info = tarfile.TarInfo(arcname)
                            info.size = len(payload)
                            tar.addfile(info, io.BytesIO(payload))
                return path

            traversal = make_package("evil.tar.gz", [("../escape.txt", b"x")])
            with self.assertRaises(RestoreError):
                restore_packages([traversal], tmp / "out1")
            self.assertFalse((tmp / "escape.txt").exists())

            symlink = make_package("link.tar.gz", [("objects/aa/bb/" + "a" * 64, "SYMLINK")])
            with self.assertRaises(RestoreError):
                restore_packages([symlink], tmp / "out2")

            sha = hashlib.sha256(b"real").hexdigest()
            corrupt = make_package("corrupt.tar.gz", [
                (f"objects/{sha[:2]}/{sha[2:4]}/{sha}", b"falso"),
                ("manifest.json", json.dumps({
                    "format": "redmi-drive-backup-v1", "backup_id": "x",
                    "created_at": 1, "files": []}).encode()),
            ])
            with self.assertRaises(RestoreError) as ctx:
                restore_packages([corrupt], tmp / "out3")
            self.assertIn("corrupto", str(ctx.exception))

            bad_format = make_package("bad.tar.gz", [
                ("manifest.json", json.dumps({"format": "otro", "files": []}).encode()),
            ])
            with self.assertRaises(RestoreError):
                restore_packages([bad_format], tmp / "out4")

    def test_cli_verify_only(self):
        with TempDrive() as d, tempfile.TemporaryDirectory() as tmp:
            external = Path(tmp) / "external"; external.mkdir()
            _, _, paths = self._make_two_packages(d, external)
            tool = Path(restore_backup.__file__)
            result = subprocess.run(
                [sys.executable, str(tool), str(paths[0]), str(paths[1]), "--verify-only"],
                capture_output=True, text=True, timeout=30)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertTrue(json.loads(result.stdout)["ok"])
            result = subprocess.run(
                [sys.executable, str(tool), str(paths[1]), "--verify-only"],
                capture_output=True, text=True, timeout=30)
            self.assertEqual(result.returncode, 1)


if __name__ == "__main__":
    unittest.main()
