"""v1.14.0: Inicio/búsqueda avanzada/actividad/detalles (schema v8)."""
from __future__ import annotations

import struct
import sys
import unittest
import zlib
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from test_server import TempDrive  # noqa: E402
from test_albums_timeline import make_album, set_times, upload_taken  # noqa: E402

from redmi_drive.media_info import extract_media_info  # noqa: E402


def png_bytes(width=4, height=3):
    def chunk(kind, data):
        raw = kind + data
        return struct.pack(">I", len(data)) + raw + struct.pack(
            ">I", zlib.crc32(raw) & 0xFFFFFFFF)
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    raw = b"".join(b"\x00" + b"\x10\x20\x30" * width
                   for _ in range(height))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr)
            + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b""))


def mp4_bytes():
    def box(kind, payload):
        return struct.pack(">I4s", 8 + len(payload), kind) + payload
    mvhd = box(b"mvhd", b"\x00\x00\x00\x00" + struct.pack(
        ">IIII", 0, 0, 1000, 5500) + b"\x00" * 80)
    tkhd = box(b"tkhd", b"\x00\x00\x00\x00" + b"\x00" * 52
               + struct.pack(">II", 1920 << 16, 1080 << 16))
    stsd = box(b"stsd", b"\x00\x00\x00\x00" + struct.pack(">I", 1)
               + struct.pack(">I4s", 16, b"avc1") + b"\x00" * 8)
    trak = box(b"trak", tkhd + box(b"mdia", box(
        b"minf", box(b"stbl", stsd))))
    return box(b"ftyp", b"isom\x00\x00\x00\x00isom") + box(
        b"moov", mvhd + trak)


class SearchTests(unittest.TestCase):
    def test_filters_sort_and_cursor(self):
        with TempDrive() as d:
            a, _ = upload_taken(d, "playa.jpg", "Pictures", b"a" * 100,
                                "image/jpeg", taken_at=1700000000)
            b, _ = upload_taken(d, "playa-notas.txt", "Docs", b"b" * 5000,
                                "text/plain", taken_at=1710000000)
            c, _ = upload_taken(d, "montana.mp4", "Videos", b"c" * 9000,
                                "video/mp4", taken_at=1720000000)
            set_times(d, a["id"], created_at=1800000000)
            set_times(d, b["id"], created_at=1800000100)
            set_times(d, c["id"], created_at=1800000200)
            d.request("PATCH", f"/api/files/{a['id']}",
                      {"favorite": True})
            album = make_album(d, "Verano")
            d.request("POST", f"/api/albums/{album['id']}/files",
                      {"file_ids": [a["id"], c["id"]]})

            def search(query):
                status, page = d.request("GET", f"/api/search?{query}")
                self.assertEqual(status, 200, page)
                return page

            self.assertEqual(
                [f["name"] for f in search("q=playa")["files"]],
                ["playa-notas.txt", "playa.jpg"])  # subida desc
            self.assertEqual(search("type=image")["total"], 1)
            self.assertEqual(search("type=document")["total"], 1)
            self.assertEqual(search("favorite=true")["total"], 1)
            self.assertEqual(
                search(f"album_id={album['id']}")["total"], 2)
            self.assertEqual(
                search("taken_from=1715000000&taken_to=1730000000")
                ["total"], 1)
            self.assertEqual(
                search("uploaded_from=1800000150")["total"], 1)
            self.assertEqual(
                search("min_size=1000&max_size=6000")["total"], 1)
            folder_id = a["folder_id"]
            self.assertEqual(
                search(f"folder_id={folder_id}")["total"], 1)
            self.assertEqual(search("folder_id=root")["total"], 0)
            # Ordenaciones asc/desc estables.
            self.assertEqual(
                [f["name"] for f in search(
                    "sort=name&direction=asc")["files"]],
                ["montana.mp4", "playa-notas.txt", "playa.jpg"])
            self.assertEqual(
                [f["name"] for f in search(
                    "sort=size&direction=desc")["files"]],
                ["montana.mp4", "playa-notas.txt", "playa.jpg"])
            self.assertEqual(
                [f["name"] for f in search(
                    "sort=taken&direction=asc")["files"]],
                ["playa.jpg", "playa-notas.txt", "montana.mp4"])
            # Cursor ligado a filtros/orden.
            page1 = search("sort=name&direction=asc&limit=2")
            self.assertIsNotNone(page1["next_cursor"])
            page2 = search(
                "sort=name&direction=asc&limit=2&cursor="
                + page1["next_cursor"])
            self.assertEqual([f["name"] for f in page2["files"]],
                             ["playa.jpg"])
            status, _ = d.request(
                "GET", "/api/search?sort=size&direction=asc&cursor="
                + page1["next_cursor"])
            self.assertEqual(status, 400)
            status, _ = d.request(
                "GET", "/api/search?taken_from=200&taken_to=100")
            self.assertEqual(status, 400)
            status, _ = d.request("GET", "/api/search?sort=evil")
            self.assertEqual(status, 400)
            # LIKE escapado: % no es comodín del usuario.
            self.assertEqual(search("q=%25")["total"], 0)
            self.assertEqual(
                d.request("GET", "/api/search", auth=False)[0], 401)


class ActivityHomeDetailTests(unittest.TestCase):
    def test_activity_home_and_details(self):
        with TempDrive() as d:
            img, _ = d.upload("foto.png", "Pictures", png_bytes(),
                              "image/png")
            vid, _ = d.upload("clip.mp4", "Videos", mp4_bytes(),
                              "video/mp4")
            d.request("PATCH", f"/api/files/{img['id']}",
                      {"favorite": True})
            d.request("PATCH", f"/api/files/{img['id']}",
                      {"name": "foto-renombrada.png"})
            album = make_album(d, "Inicio")
            d.request("POST", f"/api/albums/{album['id']}/files",
                      {"file_ids": [img["id"]]})
            status, share = d.request("POST", "/api/shares", {
                "target_type": "file", "target_id": vid["id"],
                "expires_in_seconds": 900, "max_downloads": 2})
            self.assertEqual(status, 201, share)
            d.request("DELETE", f"/api/files/{vid['id']}")
            d.request("POST", f"/api/files/{vid['id']}/restore", {})

            status, home = d.request("GET", "/api/home")
            self.assertEqual(status, 200, home)
            self.assertEqual(home["counts"]["live_files"], 2)
            self.assertEqual(home["counts"]["favorite_files"], 1)
            self.assertEqual(len(home["recent_files"]), 2)
            self.assertEqual(len(home["starred_files"]), 1)
            self.assertEqual(home["recent_albums"][0]["name"], "Inicio")
            self.assertTrue(home["recent_folders"])
            # El enlace se revocó al ir a papelera: no activo.
            self.assertEqual(home["active_share_count"], 0)
            self.assertIn("upload_status", home)
            self.assertEqual(
                d.request("GET", "/api/home", auth=False)[0], 401)

            status, page = d.request("GET", "/api/activity?limit=3")
            self.assertEqual(status, 200, page)
            events = [a["event"] for a in page["activity"]]
            self.assertEqual(events[0], "restore")
            self.assertIsNotNone(page["next_cursor"])
            status, page2 = d.request(
                "GET", "/api/activity?limit=50&cursor="
                + page["next_cursor"])
            all_events = events + [a["event"]
                                   for a in page2["activity"]]
            for expected in ("upload", "favorite", "rename",
                             "album_create", "album_add",
                             "share_create", "trash"):
                self.assertIn(expected, all_events)
            # Sin secretos/IP en la actividad.
            blob = str(page) + str(page2)
            self.assertNotIn("token", blob.lower())
            status, uploads = d.request(
                "GET", "/api/activity?category=uploads")
            self.assertTrue(all(a["event"] == "upload"
                                for a in uploads["activity"]))
            self.assertEqual(
                d.request("GET", "/api/activity", auth=False)[0], 401)

            status, detail = d.request(
                "GET", f"/api/files/{img['id']}")
            self.assertEqual(status, 200, detail)
            self.assertEqual(detail["file"]["width"], 4)
            self.assertEqual(detail["file"]["height"], 3)
            self.assertNotIn("location", detail["file"])
            status, detail = d.request(
                "GET", f"/api/files/{img['id']}?include_location=true")
            self.assertIsNone(detail["file"]["location"])
            status, detail = d.request(
                "GET", f"/api/files/{vid['id']}")
            self.assertEqual(detail["file"]["width"], 1920)
            self.assertEqual(detail["file"]["height"], 1080)
            self.assertEqual(detail["file"]["duration_ms"], 5500)
            self.assertEqual(detail["file"]["codec"], "H.264")

    def test_media_info_audio_codec(self):
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "a.mp3"
            path.write_bytes(b"ID3" + b"\x00" * 100)
            info = extract_media_info(path, name="a.mp3",
                                      mime="audio/mpeg")
            self.assertEqual(info["codec"], "MP3")
            self.assertIsNone(info["duration_ms"])


if __name__ == "__main__":
    unittest.main()
