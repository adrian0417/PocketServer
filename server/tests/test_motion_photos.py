"""Fotos en movimiento (1.27.0, schema v15).

Detector sintético (GCamera contenedor/MicroVideo, Samsung SEF,
Oppo/realme), backfill idempotente sobre BD temporal legacy,
endpoint /motion con Range sobre el slice MP4, filtros
motion=1 y término de búsqueda, backup con columnas y web.
"""
from __future__ import annotations

import hashlib
import io
import json
import sqlite3
import struct
import sys
import tarfile
import tempfile
import unittest
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from test_server import TempDrive  # noqa: E402

from redmi_drive.config import Config  # noqa: E402
from redmi_drive.db import Database  # noqa: E402
from redmi_drive.http.web import INDEX_HTML  # noqa: E402
from redmi_drive.motion import (backfill_motion, detect_motion,  # noqa: E402
                                is_motion_search_term)
from redmi_drive.services.motion import MotionService  # noqa: E402


def box(kind: bytes, payload: bytes) -> bytes:
    return struct.pack(">I", 8 + len(payload)) + kind + payload


def make_mp4(duration_ms: int = 1500, timescale: int = 1000,
             mvhd_version: int = 0, mdat_bytes: int = 500) -> bytes:
    if mvhd_version == 1:
        mvhd_payload = (b"\x01\x00\x00\x00"
                        + struct.pack(">QQIQ", 0, 0, timescale,
                                      duration_ms * timescale // 1000)
                        + b"\x00" * 80)
    else:
        mvhd_payload = (b"\x00\x00\x00\x00"
                        + struct.pack(">IIII", 0, 0, timescale,
                                      duration_ms * timescale // 1000)
                        + b"\x00" * 80)
    return (box(b"ftyp", b"isom" + struct.pack(">I", 512)
                + b"isomiso2avc1mp41")
            + box(b"mdat", b"\x00" * mdat_bytes)
            + box(b"moov", box(b"mvhd", mvhd_payload)))


def make_jpeg(xmp: bytes = b"", extra: bytes = b"",
              image_bytes: int = 2000) -> bytes:
    data = b"\xff\xd8"
    if xmp:
        payload = b"http://ns.adobe.com/xap/1.0/\x00" + xmp
        data += b"\xff\xe1" + struct.pack(">H", len(payload) + 2) + payload
    data += b"\xff\xda" + struct.pack(">H", 8) + b"\x01\x01\x00\x00\x3f\x00"
    data += b"\x11" * image_bytes + b"\xff\xd9"
    return data + extra


def gcam_xmp(video_len: int) -> bytes:
    return (
        b'<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF>'
        b'<rdf:Description '
        b'xmlns:GCamera="http://ns.google.com/photos/1.0/camera/" '
        b'GCamera:MotionPhoto="1" GCamera:MotionPhotoVersion="1" '
        b'GCamera:MotionPhotoPresentationTimestampUs="500000"/>'
        b'<rdf:Description '
        b'xmlns:Container="http://ns.google.com/photos/1.0/container/" '
        b'xmlns:Item="http://ns.google.com/photos/1.0/container/item/">'
        b'<Container:Directory><rdf:Seq>'
        b'<rdf:li rdf:parseType="Resource"><Item:Mime>image/jpeg'
        b'</Item:Mime><Item:Semantic>Primary</Item:Semantic>'
        b'<Item:Length>0</Item:Length></rdf:li>'
        b'<rdf:li rdf:parseType="Resource"><Item:Mime>video/mp4'
        b'</Item:Mime><Item:Semantic>MotionPhoto</Item:Semantic>'
        b'<Item:Length>' + str(video_len).encode() + b'</Item:Length>'
        b'</rdf:li></rdf:Seq></Container:Directory>'
        b'</rdf:Description></rdf:RDF></x:xmpmeta>')


class DetectorTests(unittest.TestCase):
    def detect(self, data: bytes, mime="image/jpeg"):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "foto.jpg"
            path.write_bytes(data)
            return detect_motion(path, mime=mime)

    def test_gcamera_container(self):
        video = make_mp4()
        data = make_jpeg(gcam_xmp(len(video)), video)
        info = self.detect(data)
        self.assertIsNotNone(info)
        self.assertEqual(info.offset, len(data) - len(video))
        self.assertEqual(info.length, len(video))
        self.assertEqual(info.duration_ms, 1500)
        self.assertEqual(info.source, "container")

    def test_container_attribute_form_and_gainmap_after(self):
        video = make_mp4(duration_ms=2000, mvhd_version=1)
        gainmap = b"G" * 300
        xmp = (
            b'<rdf:Description GCamera:MotionPhoto="1"/>'
            b'<Container:Directory><rdf:Seq>'
            b'<rdf:li Item:Mime="image/jpeg" Item:Semantic="Primary" '
            b'Item:Length="0"/>'
            b'<rdf:li Item:Mime="video/mp4" '
            b'Item:Semantic="MotionPhoto" Item:Length="'
            + str(len(video)).encode() + b'"/>'
            b'<rdf:li Item:Mime="image/jpeg" '
            b'Item:Semantic="GainMap" Item:Length="300"/>'
            b'</rdf:Seq></Container:Directory>')
        data = make_jpeg(xmp, video + gainmap)
        info = self.detect(data)
        self.assertIsNotNone(info)
        self.assertEqual(info.offset, len(data) - len(video) - 300)
        self.assertEqual(info.length, len(video))
        self.assertEqual(info.duration_ms, 2000)

    def test_microvideo_offset_from_end(self):
        video = make_mp4()
        xmp = (b'<rdf:Description GCamera:MicroVideo="1" '
               b'GCamera:MicroVideoVersion="1" '
               b'GCamera:MicroVideoOffset="'
               + str(len(video)).encode() + b'"/>')
        data = make_jpeg(xmp, video)
        info = self.detect(data)
        self.assertIsNotNone(info)
        self.assertEqual((info.offset, info.length),
                         (len(data) - len(video), len(video)))

    def test_samsung_sef_trailer_scan_trims_trailer(self):
        video = make_mp4()
        sef = b"SEFT" + b"\x00" * 100 + b"MotionPhoto_Data" + b"\x00" * 50
        data = make_jpeg(b"", video + sef)
        info = self.detect(data)
        self.assertIsNotNone(info)
        self.assertEqual(info.offset, len(data) - len(video) - len(sef))
        self.assertEqual(info.length, len(video))
        self.assertEqual(info.source, "scan")

    def test_oppo_realme_variants(self):
        video = make_mp4()
        for xmp in (
                b'<rdf:Description OpCamera:MotionPhoto="1" '
                b'OpCamera:MotionPhotoVideoLength="'
                + str(len(video)).encode() + b'"/>',
                b'<rdf:Description realme:MotionPhoto="1" '
                b'realme:MotionPhotoLength="'
                + str(len(video)).encode() + b'"/>',
                b'<rdf:Description vivo:LivePhoto="1"/>'):
            data = make_jpeg(xmp, video)
            info = self.detect(data)
            self.assertIsNotNone(info, xmp)
            self.assertEqual(info.length, len(video))

    def test_no_marker_or_no_mp4_or_disabled(self):
        video = make_mp4()
        self.assertIsNone(self.detect(make_jpeg(b"", video)))
        self.assertIsNone(self.detect(
            make_jpeg(gcam_xmp(600), b"no-es-mp4" * 100)))
        self.assertIsNone(self.detect(make_jpeg(
            b'<rdf:Description GCamera:MotionPhoto="0"/>', video)))
        self.assertIsNone(self.detect(make_jpeg(b"")))
        self.assertIsNone(self.detect(
            make_jpeg(gcam_xmp(len(video)), video), mime="video/mp4"))

    def test_wrong_explicit_length_falls_back_to_scan(self):
        video = make_mp4()
        xmp = (b'<rdf:Description GCamera:MotionPhoto="1" '
               b'GCamera:MotionPhotoVideoLength="12345"/>')
        data = make_jpeg(xmp, video)
        info = self.detect(data)
        self.assertIsNotNone(info)
        self.assertEqual((info.offset, info.length),
                         (len(data) - len(video), len(video)))

    def test_search_terms(self):
        for q in ("motion", "Motion Photo", "foto en movimiento",
                  "fotos en movimiento", "live photo"):
            self.assertTrue(is_motion_search_term(q), q)
        for q in ("playa", "movimiento", ""):
            self.assertFalse(is_motion_search_term(q), q)


class BackfillTests(unittest.TestCase):
    def test_backfill_temporal_idempotent_by_sha(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            config = Config(root=root, data_dir=root / "data",
                            token="x", discovery_udp_port=0)
            db = Database(config)
            db.migrate()
            video = make_mp4()
            motion = make_jpeg(gcam_xmp(len(video)), video)
            plain = make_jpeg(b"")
            objects = {}
            for name, content in (("motion", motion), ("plain", plain)):
                sha = hashlib.sha256(content).hexdigest()
                path = config.objects_dir / sha
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(content)
                objects[name] = (sha, path, len(content))
            with db.connect() as conn:
                # Dos filas del mismo motion (dedup) + una normal +
                # un no-imagen: un solo escaneo por SHA.
                rows = [
                    ("m1", "a.jpg", "image/jpeg", objects["motion"]),
                    ("m2", "b.jpg", "image/jpeg", objects["motion"]),
                    ("p1", "c.jpg", "image/jpeg", objects["plain"]),
                    ("t1", "d.txt", "text/plain", objects["plain"]),
                ]
                for fid, name, mime, (sha, path, size) in rows:
                    conn.execute(
                        """INSERT INTO files(id,name,folder,mime,size,
                               sha256,object_path,status,created_at,
                               updated_at)
                           VALUES(?,?,?, ?,?,?,?,'stored',1,1)""",
                        (fid, name, "", mime, size, sha, str(path)))
                versions = {r[0] for r in conn.execute(
                    "SELECT version FROM schema_migrations")}
                self.assertEqual(versions, set(range(2, 20)))
            service = MotionService(db)
            # SHA distintos pendientes: motion + plain (p1/t1 comparten)
            self.assertEqual(service.pending_objects(), 2)
            result = service.run_once()
            self.assertEqual(result["motion_objects"], 1)
            self.assertEqual(result["motion_files"], 2)
            self.assertEqual(result["remaining_objects"], 0)
            self.assertEqual(service.pending_objects(), 0)
            with db.connect() as conn:
                got = {r["id"]: dict(r) for r in conn.execute(
                    "SELECT id,is_motion,motion_offset,motion_length,"
                    "motion_duration_ms FROM files")}
            self.assertEqual(got["m1"]["is_motion"], 1)
            self.assertEqual(got["m2"]["is_motion"], 1)
            self.assertEqual(got["m1"]["motion_length"], len(video))
            self.assertEqual(got["m1"]["motion_duration_ms"], 1500)
            self.assertEqual(got["p1"]["is_motion"], 0)
            self.assertEqual(got["t1"]["is_motion"], 0)
            # Idempotente: segunda pasada no reescanea nada.
            again = service.run_once()
            self.assertEqual(again["scanned_objects"], 0)
            self.assertEqual(again["remaining_objects"], 0)
            # Acotado por limit: nueva fila NULL y limit=0 no toca.
            with db.connect() as conn:
                conn.execute(
                    "UPDATE files SET is_motion=NULL WHERE id='p1'")
                bounded = backfill_motion(conn, limit=0)
            self.assertEqual(bounded["scanned_objects"], 0)
            self.assertEqual(bounded["remaining_objects"], 1)


class MotionHttpTests(unittest.TestCase):
    def raw(self, drive, path, *, headers=None, auth=True,
            method="GET"):
        hdrs = dict(headers or {})
        if auth:
            hdrs["Authorization"] = f"Bearer {drive.config.token}"
        req = urllib.request.Request(
            f"http://127.0.0.1:{drive.port}{path}", method=method,
            headers=hdrs)
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, dict(resp.headers), resp.read()
        except urllib.error.HTTPError as exc:
            return exc.code, dict(exc.headers), exc.read()

    def upload_motion(self, drive, name="IMG_motion.jpg"):
        video = make_mp4()
        content = make_jpeg(gcam_xmp(len(video)), video)
        file_row, _ = drive.upload(name=name, content=content,
                                   mime="image/jpeg")
        return file_row, content, video

    def test_upload_detects_and_serializes(self):
        with TempDrive() as d:
            file_row, content, video = self.upload_motion(d)
            self.assertTrue(file_row["is_motion"])
            self.assertEqual(file_row["motion_offset"],
                             len(content) - len(video))
            self.assertEqual(file_row["motion_length"], len(video))
            self.assertEqual(file_row["motion_duration_ms"], 1500)
            plain, _ = d.upload(name="normal.jpg",
                                content=make_jpeg(b""),
                                mime="image/jpeg")
            self.assertFalse(plain["is_motion"])
            self.assertIsNone(plain["motion_offset"])
            self.assertIsNone(plain["motion_length"])
            self.assertIsNone(plain["motion_duration_ms"])
            # Dedup: la copia comparte resultado sin reescanear.
            dupe, deduplicated = d.upload(name="copia.jpg",
                                          content=content,
                                          mime="image/jpeg")
            self.assertTrue(deduplicated)
            self.assertTrue(dupe["is_motion"])

    def test_motion_endpoint_range_download_and_errors(self):
        with TempDrive() as d:
            file_row, _content, video = self.upload_motion(d)
            fid = file_row["id"]
            status, headers, body = self.raw(d, f"/api/files/{fid}/motion")
            self.assertEqual(status, 200)
            self.assertEqual(headers["Content-Type"], "video/mp4")
            self.assertEqual(int(headers["Content-Length"]), len(video))
            self.assertEqual(headers["Accept-Ranges"], "bytes")
            self.assertTrue(headers["Content-Disposition"].startswith(
                "inline;"))
            self.assertIn("IMG_motion-motion.mp4",
                          headers["Content-Disposition"])
            self.assertEqual(body, video)
            # Range sobre el slice, no sobre el original.
            status, headers, body = self.raw(
                d, f"/api/files/{fid}/motion",
                headers={"Range": "bytes=10-29"})
            self.assertEqual(status, 206)
            self.assertEqual(headers["Content-Range"],
                             f"bytes 10-29/{len(video)}")
            self.assertEqual(body, video[10:30])
            status, headers, body = self.raw(
                d, f"/api/files/{fid}/motion",
                headers={"Range": "bytes=-16"})
            self.assertEqual(status, 206)
            self.assertEqual(body, video[-16:])
            status, headers, _ = self.raw(
                d, f"/api/files/{fid}/motion",
                headers={"Range": f"bytes={len(video) + 5}-"})
            self.assertEqual(status, 416)
            self.assertEqual(headers["Content-Range"],
                             f"bytes */{len(video)}")
            # download=1 adjunto .mp4
            status, headers, body = self.raw(
                d, f"/api/files/{fid}/motion?download=1")
            self.assertEqual(status, 200)
            self.assertTrue(headers["Content-Disposition"].startswith(
                "attachment;"))
            self.assertEqual(body, video)
            # Sin autenticar 401; no-motion y papelera 404.
            status, _, _ = self.raw(d, f"/api/files/{fid}/motion",
                                    auth=False)
            self.assertEqual(status, 401)
            plain, _ = d.upload(name="normal.jpg",
                                content=make_jpeg(b""),
                                mime="image/jpeg")
            status, _, body = self.raw(
                d, f"/api/files/{plain['id']}/motion")
            self.assertEqual(status, 404)
            self.assertEqual(json.loads(body)["code"],
                             "motion_not_found")
            d.request("DELETE", f"/api/files/{fid}")
            status, _, _ = self.raw(d, f"/api/files/{fid}/motion")
            self.assertEqual(status, 404)

    def test_filters_list_timeline_search_and_terms(self):
        with TempDrive() as d:
            motion_file, _, _ = self.upload_motion(d, name="playa.jpg")
            d.upload(name="montana.jpg", content=make_jpeg(b""),
                     mime="image/jpeg")
            for path in ("/api/files?motion=1", "/api/files?q=motion",
                         "/api/timeline?motion=1",
                         "/api/search?motion=1",
                         "/api/search?q=foto%20en%20movimiento",
                         "/api/search?q=motion"):
                status, payload = d.request("GET", path)
                self.assertEqual(status, 200, path)
                ids = [f["id"] for f in payload["files"]]
                self.assertEqual(ids, [motion_file["id"]], path)
                self.assertTrue(payload["files"][0]["is_motion"])
            status, payload = d.request("GET", "/api/files?motion=0")
            self.assertEqual([f["name"] for f in payload["files"]],
                             ["montana.jpg"])
            status, _ = d.request("GET", "/api/files?motion=quizas")
            self.assertEqual(status, 400)

    def test_backup_keeps_original_and_motion_columns(self):
        with TempDrive() as d:
            file_row, content, video = self.upload_motion(d)
            status, backup = d.request("POST", "/api/backups", {})
            self.assertEqual(status, 201, backup)
            status, headers, body = self.raw(
                d, f"/api/backups/{backup['id']}/download")
            self.assertEqual(status, 200)
            with tarfile.open(fileobj=io.BytesIO(body),
                              mode="r:gz") as tar:
                manifest = json.loads(
                    tar.extractfile("manifest.json").read())
                entry = manifest["files"][0]
                self.assertTrue(entry["is_motion"])
                self.assertEqual(entry["motion_length"], len(video))
                self.assertEqual(entry["motion_duration_ms"], 1500)
                original = tar.extractfile(entry["object"]).read()
                self.assertEqual(original, content)
                catalog = tar.extractfile("catalog.sqlite3").read()
            with tempfile.TemporaryDirectory() as tmp:
                snap = Path(tmp) / "catalog.sqlite3"
                snap.write_bytes(catalog)
                conn = sqlite3.connect(snap)
                row = conn.execute(
                    "SELECT is_motion,motion_offset,motion_length,"
                    "motion_duration_ms FROM files WHERE id=?",
                    (file_row["id"],)).fetchone()
                conn.close()
            self.assertEqual(row, (1, len(content) - len(video),
                                   len(video), 1500))

    def test_web_badge_and_player(self):
        self.assertIn("motionBadge", INDEX_HTML)
        self.assertIn("data-motion", INDEX_HTML)
        self.assertIn("/motion", INDEX_HTML)
        self.assertIn("<video controls", INDEX_HTML)
        self.assertIn("Reproducir motion", INDEX_HTML)


if __name__ == "__main__":
    unittest.main()
