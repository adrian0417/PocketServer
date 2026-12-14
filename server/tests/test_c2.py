"""Bloque C2 (1.20.0): lugares, editor, sync selectiva, invitados."""
from __future__ import annotations

import sqlite3
import sys
import tarfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_server import TempDrive  # noqa: E402

from redmi_drive.services.c2 import (cluster_key, round_coord,  # noqa: E402
                                    validate_recipe)
from redmi_drive.errors import ValidationError  # noqa: E402


class PureC2Tests(unittest.TestCase):
    def test_precision_cluster_recipe(self):
        self.assertEqual(round_coord(40.416775), 40.417)
        self.assertEqual(cluster_key(40.417, -3.704),
                         cluster_key(40.42, -3.71))
        r = validate_recipe({"rotate_degrees": 90, "brightness": 0.1,
                             "crop": {"left": 0.1, "right": 0.9}})
        self.assertEqual(r["rotate_degrees"], 90)
        with self.assertRaises(ValidationError):
            validate_recipe({"brightness": 9})
        with self.assertRaises(ValidationError):
            validate_recipe({"crop": {"left": 0.9, "right": 0.91}})


class C2HttpTests(unittest.TestCase):
    def test_location_opt_in_clusters_delete_and_backup_scrub(self):
        with TempDrive() as d:
            f, _ = d.upload(name="a.jpg", content=b"a" * 300,
                            mime="image/jpeg")
            for path in ("/api/locations/status",
                         "/api/locations/clusters", "/api/guests",
                         "/api/sync/selective/manifest"):
                self.assertEqual(d.request("GET", path, auth=False)[0],
                                 401, path)
            # Sin opt-in: ingesta rechazada, clusters vacíos.
            status, out = d.request("POST", "/api/locations/ingest",
                                    {"items": [{"file_id": f["id"],
                                                "lat": 40.416775,
                                                "lon": -3.70379}]})
            self.assertEqual(status, 403, out)
            status, out = d.request("GET", "/api/locations/clusters")
            self.assertFalse(out["enabled"])
            d.request("POST", "/api/locations/settings",
                      {"enabled": True})
            status, out = d.request("POST", "/api/locations/ingest",
                                    {"items": [{"file_id": f["id"],
                                                "lat": 40.416775,
                                                "lon": -3.70379}]})
            self.assertEqual(out["stored"], 1)
            status, out = d.request("GET", "/api/locations/clusters")
            self.assertEqual(out["clusters"][0]["lat"], 40.417)
            self.assertIsNone(out["tiles"])
            # El archivo serializado nunca lleva ubicación.
            status, got = d.request("GET", f"/api/files/{f['id']}")
            self.assertNotIn("lat", str(got))
            # Backup: sin tablas de ubicación/invitados en snapshot.
            status, backup = d.request("POST", "/api/backups", {})
            self.assertEqual(status, 201, backup)
            status, raw = d.request(
                "GET", f"/api/backups/{backup['id']}/download")
            pkg = Path(d.tmp.name) / "pkg.tar.gz"
            pkg.write_bytes(raw)
            with tarfile.open(pkg) as tar:
                snap = tar.extractfile("catalog.sqlite3").read()
            snap_path = Path(d.tmp.name) / "snap.sqlite3"
            snap_path.write_bytes(snap)
            tables = {r[0] for r in sqlite3.connect(snap_path).execute(
                "SELECT name FROM sqlite_master WHERE type='table'")}
            self.assertNotIn("file_locations", tables)
            self.assertNotIn("guests", tables)
            # Desactivar borra todo.
            status, out = d.request("POST", "/api/locations/settings",
                                    {"enabled": False})
            self.assertEqual(out["deleted_locations"], 1)
            self.assertEqual(out["located_files"], 0)

    def test_recipe_and_selective_sync_quota(self):
        with TempDrive() as d:
            f, _ = d.upload(name="a.jpg", content=b"a" * 300,
                            mime="image/jpeg")
            status, out = d.request(
                "POST", f"/api/files/{f['id']}/edit-recipe",
                {"mode": "copy", "recipe": {"rotate_degrees": 90,
                                            "contrast": 1.2}})
            self.assertEqual(status, 201, out)
            self.assertFalse(out["original_touched"])
            status, out = d.request(
                "GET", f"/api/files/{f['id']}/edit-recipes")
            self.assertEqual(len(out["recipes"]), 1)
            status, album = d.request("POST", "/api/albums",
                                      {"name": "Viaje"})
            album = album.get("album", album)
            d.request("POST", f"/api/albums/{album['id']}/files",
                      {"file_ids": [f["id"]]})
            status, out = d.request("PUT", "/api/sync/selective/pins", {
                "target_type": "album", "target_id": album["id"],
                "quota_bytes": 10 * 1024 * 1024, "wifi_only": True})
            self.assertEqual(status, 200, out)
            status, man = d.request("GET",
                                    "/api/sync/selective/manifest")
            self.assertEqual(len(man["files"]), 1)
            self.assertTrue(man["wifi_only"])
            self.assertEqual(man["direction"], "download_only")
            status, out = d.request(
                "DELETE",
                f"/api/sync/selective/pins/album/{album['id']}")
            self.assertEqual(out["deleted"], 1)

    def test_guests_permissions_scope_revoke_audit(self):
        with TempDrive() as d:
            inside, _ = d.upload(name="dentro.jpg", folder="Casa",
                                 content=b"i" * 200, mime="image/jpeg")
            outside, _ = d.upload(name="fuera.jpg", folder="Privado",
                                  content=b"o" * 200, mime="image/jpeg")
            status, folders = d.request("GET", "/api/folders")
            casa = next(f for f in folders["folders"]
                        if f["path"] == "Casa")
            status, created = d.request("POST", "/api/guests", {
                "name": "Familia", "target_type": "folder",
                "target_id": casa["id"], "permission": "view",
                "expires_days": 7})
            self.assertEqual(status, 201, created)
            token = created["token"]
            hdr = {"Authorization": f"Bearer {token}"}
            status, out = d.request("GET", "/api/guest/files",
                                    auth=False, headers=hdr)
            self.assertEqual([f["id"] for f in out["files"]],
                             [inside["id"]])
            # Fuera de alcance: 404, y subir con view: 403.
            self.assertEqual(d.request(
                "GET", f"/api/guest/files/{outside['id']}/download",
                auth=False, headers=hdr)[0], 404)
            self.assertEqual(d.request(
                "POST", "/api/guest/upload?name=x.jpg", auth=False,
                raw=b"x" * 10, headers=hdr)[0], 403)
            self.assertEqual(d.request(
                "GET", "/api/guest/files", auth=False)[0], 401)
            # El token de invitado no abre la API normal.
            self.assertEqual(d.request(
                "GET", "/api/files", auth=False, headers=hdr)[0], 401)
            # Colaborador: sube a la carpeta y edita solo dentro.
            status, created2 = d.request("POST", "/api/guests", {
                "name": "Colabora", "target_type": "folder",
                "target_id": casa["id"], "permission": "edit",
                "expires_days": 1})
            hdr2 = {"Authorization": f"Bearer {created2['token']}"}
            status, up = d.request(
                "POST", "/api/guest/upload?name=nueva.jpg", auth=False,
                raw=b"n" * 123, headers={**hdr2,
                                        "Content-Type": "image/jpeg"})
            self.assertEqual(status, 201, up)
            status, edited = d.request(
                "PATCH", f"/api/guest/files/{up['file']['id']}",
                {"favorite": True}, auth=False, headers=hdr2)
            self.assertEqual(status, 200, edited)
            self.assertTrue(edited["file"]["favorite"])
            # Revocar corta al instante; auditoría sin token.
            gid = created2["guest"]["id"]
            d.request("POST", f"/api/guests/{gid}/revoke", {})
            self.assertEqual(d.request(
                "GET", "/api/guest/files", auth=False,
                headers=hdr2)[0], 401)
            status, listing = d.request("GET", "/api/guests")
            self.assertTrue(any(a["event"] == "guest_upload"
                                for a in listing["audit"]))
            self.assertNotIn(created2["token"], str(listing))


if __name__ == "__main__":
    unittest.main()
