"""v1.10.1: taken_source (schema v5), reconcile y backfill taken_at.

Contrato: prioridades exif/mediastore 100 > container/pdf 90 >
date_modified 50 > filename 20 > upload/none 0; nunca se sobrescribe
una fuente >=. POST /api/files/taken-at/reconcile (scope drive, máx
500, {matched,updated,skipped,unknown}). Backfill local por lotes con
cursor, dry-run e informe JSON, sin modificar originales. Rango válido
1990..ahora+48h en todas las vías.
"""
from __future__ import annotations

import hashlib
import io
import json
import os
import sqlite3
import struct
import subprocess
import sys
import tempfile
import time
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from test_server import TempDrive  # noqa: E402

from redmi_drive.config import Config  # noqa: E402
from redmi_drive.db import Database  # noqa: E402
from redmi_drive.http.serializers import file_to_dict  # noqa: E402
from redmi_drive.repositories import FileRepository  # noqa: E402
from redmi_drive.services.taken_at import TakenAtService  # noqa: E402
from redmi_drive.taken_at import (extract_container_taken_at,  # noqa: E402
                                  extract_exif_taken_at,
                                  extract_filename_taken_at,
                                  extract_pdf_taken_at, parse_exif_datetime,
                                  should_replace)
from redmi_drive.validation import is_valid_taken_at  # noqa: E402

try:
    from PIL import Image
except Exception:  # Pillow opcional
    Image = None

EPOCH_2024 = int(datetime(2024, 1, 1, 12, 0, 0,
                          tzinfo=timezone.utc).timestamp())


def local_epoch(text):
    return int(time.mktime(time.strptime(text, "%Y-%m-%d %H:%M:%S")))


def jpeg_with_exif(color="red", tags=None):
    buffer = io.BytesIO()
    exif = Image.Exif()
    for tag, value in (tags or {36867: "2021:03:04 05:06:07"}).items():
        exif[tag] = value
    Image.new("RGB", (16, 16), color).save(
        buffer, "JPEG", exif=exif.tobytes())
    return buffer.getvalue()


def mp4_box(box_type: bytes, payload: bytes) -> bytes:
    return struct.pack(">I4s", 8 + len(payload), box_type) + payload


def mvhd_payload(epoch, version=0):
    created = epoch + 2082844800  # desde 1904-01-01 UTC
    if version == 1:
        return b"\x01\x00\x00\x00" + struct.pack(">QQ", created, created)
    return b"\x00\x00\x00\x00" + struct.pack(">II", created, created)


def make_mp4(epoch=EPOCH_2024, *, mvhd=True, tkhd_epoch=None, version=0):
    children = b""
    if mvhd:
        children += mp4_box(b"mvhd", mvhd_payload(epoch, version))
    if tkhd_epoch is not None:
        children += mp4_box(b"trak", mp4_box(
            b"tkhd", mvhd_payload(tkhd_epoch, version)))
    return (mp4_box(b"ftyp", b"isom\x00\x00\x00\x00isomiso2")
            + mp4_box(b"mdat", b"\x00" * 64)
            + mp4_box(b"moov", children))


def make_pdf(creation=b"D:20240101120000+01'00'"):
    return (b"%PDF-1.4\n1 0 obj<</Type/Catalog>>endobj\n"
            b"trailer<</Info 2 0 R>>\n2 0 obj<</CreationDate(" + creation
            + b")>>endobj\n%%EOF\n")


class ParserTests(unittest.TestCase):
    def test_range_1990_to_now_plus_48h(self):
        now = EPOCH_2024
        self.assertFalse(is_valid_taken_at(631151999, now=now))
        self.assertTrue(is_valid_taken_at(631152000, now=now))
        self.assertTrue(is_valid_taken_at(now + 48 * 3600, now=now))
        self.assertFalse(is_valid_taken_at(now + 48 * 3600 + 1, now=now))
        self.assertFalse(is_valid_taken_at(True, now=now))
        self.assertFalse(is_valid_taken_at("2024", now=now))

    def test_priority_rule(self):
        self.assertTrue(should_replace(None, None, EPOCH_2024, "filename"))
        self.assertTrue(should_replace(EPOCH_2024, "filename",
                                       EPOCH_2024 + 1, "date_modified"))
        self.assertTrue(should_replace(EPOCH_2024, "date_modified",
                                       EPOCH_2024 + 1, "exif"))
        self.assertTrue(should_replace(EPOCH_2024, "container",
                                       EPOCH_2024 + 1, "mediastore"))
        # Nunca sobrescribir fuente >=, tampoco capture legacy.
        self.assertFalse(should_replace(EPOCH_2024, "mediastore",
                                        EPOCH_2024 + 1, "exif"))
        self.assertFalse(should_replace(EPOCH_2024, None,
                                        EPOCH_2024 + 1, "mediastore"))
        self.assertFalse(should_replace(EPOCH_2024, "exif",
                                        EPOCH_2024 + 1, "filename"))
        # Fecha legacy corrupta (fuera de rango): no bloquea.
        self.assertTrue(should_replace(0, None, EPOCH_2024, "filename"))
        self.assertTrue(should_replace(100000000, "mediastore",
                                       EPOCH_2024, "filename"))
        # Mismo instante legacy: solo se rellena la procedencia.
        self.assertTrue(should_replace(EPOCH_2024, None,
                                       EPOCH_2024, "mediastore"))

    def test_filename_variants_and_rejects(self):
        expected = local_epoch("2024-01-01 12:00:00")
        for name in (
                "IMG_20240101_120000.jpg", "VID_20240101_120000.mp4",
                "PXL_20240101_120000123.jpg",
                "PXL_20240101_120000123.MP.jpg",
                "Screenshot_20240101-120000.png",
                "Screenshot-2024-01-01-12-00-00.png",
                "Screenshot_20240101_120000_com.app.png",
                "MVIMG_20240101_120000.jpg", "IMG20240101120000.jpg",
                "img_2024-01-01_12-00-00.jpg",
                "IMG_20240101_120000 (1).jpg",
                "IMG_20240101_120000-edited.jpg"):
            self.assertEqual(extract_filename_taken_at(name), expected, name)
        for name in (
                "foto_20240101_120000.jpg", "IMG_20240101.jpg",
                "IMG_20240101_1200.jpg", "IMG_20241301_120000.jpg",
                "IMG_20240101_250000.jpg", "IMG_19890101_120000.jpg",
                "20240101_120000.jpg", "IMG_12345678_123456.jpg"):
            self.assertIsNone(extract_filename_taken_at(name), name)

    def test_exif_offset_and_local(self):
        with_offset = parse_exif_datetime("2021:03:04 05:06:07", "+02:00")
        expected = int(datetime(2021, 3, 4, 5, 6, 7,
                                tzinfo=timezone(timedelta(hours=2)))
                       .timestamp())
        self.assertEqual(with_offset, expected)
        self.assertEqual(parse_exif_datetime("2021:03:04 05:06:07"),
                         local_epoch("2021-03-04 05:06:07"))
        self.assertIsNone(parse_exif_datetime("0000:00:00 00:00:00"))
        self.assertIsNone(parse_exif_datetime("1989:03:04 05:06:07"))

    @unittest.skipIf(Image is None, "Pillow no disponible")
    def test_exif_tags_create_date_and_webp(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            # Solo CreateDate (36868) + OffsetTimeDigitized (36882).
            path = tmp / "a.jpg"
            path.write_bytes(jpeg_with_exif(tags={
                36868: "2022:06:07 08:09:10", 36882: "-05:00"}))
            self.assertEqual(
                extract_exif_taken_at(path),
                int(datetime(2022, 6, 7, 8, 9, 10,
                             tzinfo=timezone(timedelta(hours=-5)))
                    .timestamp()))
            # DateTimeOriginal manda sobre DateTime (306).
            path.write_bytes(jpeg_with_exif(tags={
                306: "2020:01:01 00:00:00",
                36867: "2021:03:04 05:06:07", 36881: "+02:00"}))
            self.assertEqual(
                extract_exif_taken_at(path),
                parse_exif_datetime("2021:03:04 05:06:07", "+02:00"))
            # WebP con EXIF según Pillow.
            buffer = io.BytesIO()
            exif = Image.Exif()
            exif[36867] = "2021:03:04 05:06:07"
            exif[36881] = "+02:00"
            try:
                Image.new("RGB", (16, 16)).save(
                    buffer, "WEBP", exif=exif.tobytes())
            except Exception:
                self.skipTest("Pillow sin soporte WebP")
            webp = tmp / "a.webp"
            webp.write_bytes(buffer.getvalue())
            self.assertEqual(
                extract_exif_taken_at(webp),
                parse_exif_datetime("2021:03:04 05:06:07", "+02:00"))
            # HEIC sin plugin: None, sin explotar.
            heic = tmp / "a.heic"
            heic.write_bytes(b"\x00\x00\x00\x18ftypheic" + b"\x00" * 32)
            self.assertIsNone(extract_exif_taken_at(heic))

    def test_container_mvhd_tkhd_versions_and_corrupt(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            for kwargs in ({}, {"version": 1},
                           {"mvhd": False, "tkhd_epoch": EPOCH_2024}):
                path = tmp / "v.mp4"
                path.write_bytes(make_mp4(**kwargs))
                self.assertEqual(extract_container_taken_at(path),
                                 EPOCH_2024, kwargs)
            # mvhd manda sobre tkhd.
            path.write_bytes(make_mp4(tkhd_epoch=EPOCH_2024 + 9999))
            self.assertEqual(extract_container_taken_at(path), EPOCH_2024)
            # mvhd a cero (sin rellenar) -> tkhd; corrupto -> None.
            path.write_bytes(make_mp4(epoch=-2082844800,
                                      tkhd_epoch=EPOCH_2024))
            self.assertEqual(extract_container_taken_at(path), EPOCH_2024)
            path.write_bytes(b"\xff\xff\xff\xffmoov" + b"\x00" * 16)
            self.assertIsNone(extract_container_taken_at(path))
            path.write_bytes(b"no es un mp4")
            self.assertIsNone(extract_container_taken_at(path))

    def test_pdf_creation_date_variants_and_bounded(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            path = tmp / "a.pdf"
            path.write_bytes(make_pdf())
            self.assertEqual(
                extract_pdf_taken_at(path),
                int(datetime(2024, 1, 1, 12, 0, 0,
                             tzinfo=timezone(timedelta(hours=1)))
                    .timestamp()))
            path.write_bytes(make_pdf(b"D:20240101120000Z"))
            self.assertEqual(extract_pdf_taken_at(path), EPOCH_2024)
            path.write_bytes(make_pdf(b"D:20240101120000"))
            self.assertEqual(extract_pdf_taken_at(path),
                             local_epoch("2024-01-01 12:00:00"))
            path.write_bytes(
                b"%PDF-1.4\n<x:xmpmeta><rdf:RDF><rdf:Description>"
                b"<xmp:CreateDate>2024-01-01T12:00:00Z</xmp:CreateDate>"
                b"</rdf:Description></rdf:RDF></x:xmpmeta>\n%%EOF")
            self.assertEqual(extract_pdf_taken_at(path), EPOCH_2024)
            # Acotado: CreationDate en mitad de un PDF grande no se ve;
            # en la cola (trailer) sí.
            middle = (b"%PDF-1.4\n" + b"x" * (1536 * 1024) + make_pdf()
                      + b"y" * (1536 * 1024))
            path.write_bytes(middle)
            self.assertIsNone(extract_pdf_taken_at(path))
            path.write_bytes(b"%PDF-1.4\n" + b"x" * (3 * 1024 * 1024)
                             + make_pdf())
            self.assertIsNotNone(extract_pdf_taken_at(path))


class MigrationV5Tests(unittest.TestCase):
    def test_migration_from_v4_idempotent_legacy_capture(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            config = Config(root=root, data_dir=root / "data",
                            token="test-token")
            config.ensure_layout()
            conn = sqlite3.connect(config.db_path)
            conn.executescript("""
                CREATE TABLE files(id TEXT PRIMARY KEY,name TEXT,folder TEXT,
                    folder_id TEXT,mime TEXT,size INTEGER,sha256 TEXT,
                    object_path TEXT,thumb_path TEXT,preview_path TEXT,
                    status TEXT,derivative_error TEXT,created_at INTEGER,
                    updated_at INTEGER,favorite INTEGER NOT NULL DEFAULT 0,
                    backup_ready_at INTEGER,backed_up_at INTEGER,
                    deleted_at INTEGER,taken_at INTEGER);
                CREATE TABLE uploads(id TEXT PRIMARY KEY,name TEXT,folder TEXT,
                    folder_id TEXT,mime TEXT,expected_size INTEGER,
                    expected_sha256 TEXT,offset INTEGER,temp_path TEXT,
                    status TEXT,file_id TEXT,created_at INTEGER,
                    updated_at INTEGER,taken_at INTEGER);
                CREATE TABLE backups(id TEXT PRIMARY KEY,filename TEXT UNIQUE,
                    package_path TEXT,package_sha256 TEXT,size INTEGER,
                    file_count INTEGER,created_at INTEGER,confirmed_at INTEGER);
                CREATE TABLE backup_items(backup_id TEXT,file_id TEXT,
                    PRIMARY KEY(backup_id,file_id));
                CREATE TABLE folders(id TEXT PRIMARY KEY,parent_id TEXT,
                    name TEXT,path TEXT,created_at INTEGER,
                    updated_at INTEGER,deleted_at INTEGER);
                CREATE TABLE albums(id TEXT PRIMARY KEY,name TEXT,
                    created_at INTEGER,updated_at INTEGER);
                CREATE TABLE album_files(album_id TEXT,file_id TEXT,
                    added_at INTEGER,PRIMARY KEY(album_id,file_id));
                CREATE TABLE devices(id TEXT PRIMARY KEY,name TEXT,
                    token_hash TEXT UNIQUE,scopes TEXT,created_at INTEGER,
                    last_used_at INTEGER,revoked_at INTEGER);
                CREATE TABLE audit_log(id INTEGER PRIMARY KEY AUTOINCREMENT,
                    event TEXT,device_id TEXT,ip TEXT,detail TEXT,
                    created_at INTEGER);
                CREATE TABLE schema_migrations(version INTEGER PRIMARY KEY,
                    applied_at INTEGER);
                INSERT INTO schema_migrations VALUES(2,1),(3,1),(4,1);
            """)
            conn.execute(
                "INSERT INTO files(id,name,folder,mime,size,sha256,"
                "object_path,status,created_at,updated_at,taken_at) VALUES"
                "('f1','a.jpg','Cam','image/jpeg',3,?,?,'stored',10,10,?)",
                ("a" * 64, "/tmp/obj", EPOCH_2024))
            conn.commit(); conn.close()

            database = Database(config)
            database.migrate(); database.migrate()  # idempotente
            with database.connect() as c:
                file_cols = {r[1] for r in c.execute(
                    "PRAGMA table_info(files)")}
                upload_cols = {r[1] for r in c.execute(
                    "PRAGMA table_info(uploads)")}
                self.assertIn("taken_source", file_cols)
                self.assertIn("taken_source", upload_cols)
                versions = {r[0] for r in c.execute(
                    "SELECT version FROM schema_migrations")}
                self.assertEqual(versions, {2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19})
                row = c.execute(
                    "SELECT * FROM files WHERE id='f1'").fetchone()
                self.assertEqual(row["taken_at"], EPOCH_2024)
                self.assertIsNone(row["taken_source"])
                # Legacy con fecha sin fuente -> capture; sin fecha -> upload.
                self.assertEqual(file_to_dict(row)["taken_source"],
                                 "capture")
                c.execute("UPDATE files SET taken_at=NULL WHERE id='f1'")
                row = c.execute(
                    "SELECT * FROM files WHERE id='f1'").fetchone()
                self.assertEqual(file_to_dict(row)["taken_source"],
                                 "upload")


def upload_taken(drive, name, folder, content, mime, taken_at):
    sha = hashlib.sha256(content).hexdigest()
    status, init = drive.request("POST", "/api/uploads", {
        "name": name, "folder": folder, "mime": mime,
        "size": len(content), "sha256": sha, "taken_at": taken_at})
    assert status == 201, init
    if init.get("deduplicated"):
        return init["file"]
    upload_id = init["upload_id"]
    assert init["taken_source"] in ("mediastore", "upload"), init
    drive.request("PATCH", f"/api/uploads/{upload_id}", raw=content,
                  headers={"Upload-Offset": "0"})
    status, done = drive.request(
        "POST", f"/api/uploads/{upload_id}/complete", raw=b"")
    assert status == 201, done
    return done["file"]


def set_taken(drive, file_id, taken_at, source):
    with drive.server.drive_app.db.connect() as conn:
        conn.execute(
            "UPDATE files SET taken_at=?, taken_source=? WHERE id=?",
            (taken_at, source, file_id))


def get_file(drive, file_id):
    status, payload = drive.request("GET", f"/api/files/{file_id}")
    assert status == 200, payload
    return payload["file"]


class UploadSourceTests(unittest.TestCase):
    def test_upload_dedup_and_timeline_source(self):
        with TempDrive() as d:
            now = int(time.time())
            record = upload_taken(d, "a.jpg", "Cam", b"a" * 50,
                                  "image/jpeg", now - 3600)
            self.assertEqual(record["taken_source"], "mediastore")
            # Dedup sin declarar hereda fecha y fuente.
            copy, dedup = d.upload("copia.jpg", "Otra", b"a" * 50,
                                   "image/jpeg")
            self.assertTrue(dedup)
            self.assertEqual(copy["taken_at"], now - 3600)
            self.assertEqual(copy["taken_source"], "mediastore")
            # Sin fecha: upload.
            plain, _ = d.upload("viejo.txt", "", b"v" * 10)
            self.assertEqual(plain["taken_source"], "upload")
            # Fecha anterior a 1990 se ignora como fuera de rango.
            old = upload_taken(d, "antiguo.txt", "", b"o" * 10,
                               "text/plain", 100000000)
            self.assertIsNone(old["taken_at"])
            self.assertEqual(old["taken_source"], "upload")
            # Timeline serializa la misma fuente real.
            status, timeline = d.request("GET", "/api/timeline")
            self.assertEqual(status, 200)
            by_name = {f["name"]: f for f in timeline["files"]}
            self.assertEqual(by_name["a.jpg"]["taken_source"],
                             "mediastore")
            self.assertEqual(by_name["viejo.txt"]["taken_source"],
                             "upload")


class ReconcileTests(unittest.TestCase):
    def test_counts_priorities_and_validation(self):
        with TempDrive() as d:
            now = int(time.time())
            a, _ = d.upload("a.jpg", "Cam", b"a" * 50, "image/jpeg")
            sha_a = hashlib.sha256(b"a" * 50).hexdigest()
            # Copia deduplicada del mismo contenido + una en papelera.
            copy, _ = d.upload("copia.jpg", "Otra", b"a" * 50,
                               "image/jpeg")
            set_taken(d, a["id"], now - 9000, "filename")
            set_taken(d, copy["id"], now - 9000, "filename")
            d.request("DELETE", f"/api/files/{copy['id']}")

            def reconcile(items):
                return d.request(
                    "POST", "/api/files/taken-at/reconcile",
                    {"items": items})

            # Sin auth -> 401 (scope drive).
            self.assertEqual(d.request(
                "POST", "/api/files/taken-at/reconcile",
                {"items": []}, auth=False)[0], 401)
            # Validación estructural -> 400 sin efecto.
            for bad in (
                    {"items": [{"sha256": "zz", "taken_at": now,
                                "source": "mediastore"}]},
                    {"items": [{"sha256": sha_a, "taken_at": "ayer",
                                "source": "mediastore"}]},
                    {"items": [{"sha256": sha_a, "taken_at": now,
                                "source": "exif"}]},
                    {"items": [{"sha256": sha_a, "taken_at": now,
                                "source": "mediastore"}] * 501},
                    {"items": "no"}, {}):
                self.assertEqual(d.request(
                    "POST", "/api/files/taken-at/reconcile", bad)[0],
                    400, bad)
            self.assertEqual(get_file(d, a["id"])["taken_source"],
                             "filename")

            # date_modified mejora filename en ambas copias (item=1).
            status, result = reconcile([{
                "sha256": sha_a.upper(), "taken_at": now - 8000,
                "source": "date_modified"}])
            self.assertEqual(status, 200)
            self.assertEqual(result, {"matched": 1, "updated": 1,
                                      "skipped": 0, "unknown": 0})
            self.assertEqual(get_file(d, a["id"])["taken_source"],
                             "date_modified")
            # mediastore mejora date_modified; repetir es idempotente.
            item = {"sha256": sha_a, "taken_at": now - 7000,
                    "source": "mediastore"}
            self.assertEqual(reconcile([item])[1]["updated"], 1)
            self.assertEqual(reconcile([item])[1],
                             {"matched": 1, "updated": 0,
                              "skipped": 1, "unknown": 0})
            # date_modified y mediastore distinto no pisan mediastore.
            for source, taken in (("date_modified", now - 6000),
                                  ("mediastore", now - 6000)):
                result = reconcile([{"sha256": sha_a, "taken_at": taken,
                                     "source": source}])[1]
                self.assertEqual(result["skipped"], 1, source)
            self.assertEqual(get_file(d, a["id"])["taken_at"], now - 7000)
            # Desconocido y fecha fuera de rango.
            result = reconcile([
                {"sha256": "b" * 64, "taken_at": now,
                 "source": "mediastore"},
                {"sha256": sha_a, "taken_at": 100000000,
                 "source": "mediastore"}])[1]
            self.assertEqual(result, {"matched": 1, "updated": 0,
                                      "skipped": 1, "unknown": 1})
            # Legacy capture no se sobrescribe.
            legacy, _ = d.upload("legacy.jpg", "Cam", b"l" * 50,
                                 "image/jpeg")
            set_taken(d, legacy["id"], now - 5000, None)
            result = reconcile([{
                "sha256": hashlib.sha256(b"l" * 50).hexdigest(),
                "taken_at": now - 4000, "source": "mediastore"}])[1]
            self.assertEqual(result["skipped"], 1)
            self.assertEqual(get_file(d, legacy["id"])["taken_at"],
                             now - 5000)
            # Auditoría con conteos.
            with d.server.drive_app.db.connect() as conn:
                events = [r[0] for r in conn.execute(
                    "SELECT event FROM audit_log")]
            self.assertIn("taken_at_reconcile", events)


class BackfillFixture:
    """Catálogo temporal con objetos reales, sin servidor HTTP."""

    def __init__(self, tmp):
        self.root = Path(tmp)
        self.config = Config(root=self.root,
                             data_dir=self.root / "data",
                             token="test-token")
        self.config.ensure_layout()
        self.db = Database(self.config)
        self.db.migrate()
        self.service = TakenAtService(self.db, FileRepository(self.db))
        self.objects = self.root / "objects"
        self.objects.mkdir()
        self.counter = 0

    def add(self, name, content, mime, *, taken_at=None, source=None,
            file_id=None, missing=False):
        self.counter += 1
        file_id = file_id or f"f{self.counter:03d}"
        sha = hashlib.sha256(content).hexdigest()
        path = self.objects / sha
        if not missing and not path.exists():
            path.write_bytes(content)
        with self.db.connect() as conn:
            conn.execute(
                """INSERT INTO files(id,name,folder,mime,size,sha256,
                       object_path,status,created_at,updated_at,
                       taken_at,taken_source)
                   VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""",
                (file_id, name, "", mime, len(content), sha, str(path),
                 "stored", EPOCH_2024, EPOCH_2024, taken_at, source))
        return file_id, sha, path

    def row(self, file_id):
        with self.db.connect() as conn:
            return conn.execute(
                "SELECT * FROM files WHERE id=?", (file_id,)).fetchone()


@unittest.skipIf(Image is None, "Pillow no disponible")
class BackfillTests(unittest.TestCase):
    def test_backfill_sources_dry_run_idempotent_and_report(self):
        with tempfile.TemporaryDirectory() as tmp:
            fx = BackfillFixture(tmp)
            exif_id, _, exif_path = fx.add(
                "sin-nombre.jpg", jpeg_with_exif("red"), "image/jpeg")
            video_id, _, _ = fx.add(
                "VID_20200101_000000.mp4", make_mp4(), "video/mp4")
            pdf_id, _, _ = fx.add("doc.pdf", make_pdf(),
                                  "application/pdf")
            name_id, _, _ = fx.add(
                "IMG_20240101_120000.txt", b"texto", "text/plain")
            plain_id, _, _ = fx.add("notas.txt", b"sin fecha",
                                    "text/plain")
            # mediastore no se pisa con filename aunque el nombre grite.
            keep_id, _, _ = fx.add(
                "IMG_20200101_000000.txt", b"mediastore", "text/plain",
                taken_at=EPOCH_2024 - 1000, source="mediastore")
            # filename mejora a exif al parsear el objeto.
            upgrade_id, _, _ = fx.add(
                "IMG_20200101_000000.jpg", jpeg_with_exif("blue"),
                "image/jpeg", taken_at=local_epoch("2020-01-01 00:00:00"),
                source="filename")
            # Duplicados por SHA: un solo parseo, ambas copias reciben
            # la fecha del nombre de una de ellas.
            dup_a, _, _ = fx.add("Screenshot_20240101-120000.png",
                                 b"dup", "image/png")
            dup_b, _, _ = fx.add("renombrada.png", b"dup", "image/png")
            missing_id, _, _ = fx.add(
                "IMG_20240101_120000.bin", b"ausente",
                "application/octet-stream", missing=True)

            before = {p: (hashlib.sha256(p.read_bytes()).hexdigest(),
                          p.stat().st_mtime_ns)
                      for p in fx.objects.iterdir()}

            dry = fx.service.backfill(dry_run=True)
            self.assertTrue(dry["dry_run"])
            self.assertEqual(dry["total"], 10)
            self.assertGreater(dry["would_update"], 0)
            self.assertIsNone(fx.row(exif_id)["taken_at"])  # no escribió
            self.assertEqual(dry["without_date"], 1)  # solo notas.txt
            self.assertEqual(dry["missing_objects"], 1)
            self.assertTrue(dry["examples"])

            report = fx.service.backfill()
            self.assertEqual(report["updated"], dry["would_update"])
            self.assertEqual(report["by_source"], dry["by_source"])
            self.assertEqual(report["range"], dry["range"])
            self.assertEqual(
                report["with_date"] + report["without_date"],
                report["total"])
            self.assertEqual(fx.row(exif_id)["taken_source"], "exif")
            self.assertEqual(fx.row(video_id)["taken_source"],
                             "container")
            self.assertEqual(fx.row(video_id)["taken_at"], EPOCH_2024)
            self.assertEqual(fx.row(pdf_id)["taken_source"], "pdf")
            self.assertEqual(fx.row(name_id)["taken_source"], "filename")
            self.assertIsNone(fx.row(plain_id)["taken_at"])
            self.assertEqual(fx.row(keep_id)["taken_at"],
                             EPOCH_2024 - 1000)
            self.assertEqual(fx.row(keep_id)["taken_source"],
                             "mediastore")
            self.assertEqual(fx.row(upgrade_id)["taken_source"], "exif")
            for dup in (dup_a, dup_b):
                self.assertEqual(fx.row(dup)["taken_source"], "filename")
                self.assertEqual(fx.row(dup)["taken_at"],
                                 local_epoch("2024-01-01 12:00:00"))
            self.assertEqual(fx.row(missing_id)["taken_source"],
                             "filename")
            # Originales intactos (contenido y mtime).
            after = {p: (hashlib.sha256(p.read_bytes()).hexdigest(),
                         p.stat().st_mtime_ns)
                     for p in fx.objects.iterdir()}
            self.assertEqual(before, after)
            self.assertTrue(exif_path.exists())
            # Idempotente: segunda pasada no actualiza nada.
            again = fx.service.backfill()
            self.assertEqual(again["updated"], 0)
            self.assertEqual(again["skipped"], again["total"])

    def test_backfill_limit_cursor_resume(self):
        with tempfile.TemporaryDirectory() as tmp:
            fx = BackfillFixture(tmp)
            ids = []
            for i in range(5):
                file_id, _, _ = fx.add(
                    f"IMG_2024010{i + 1}_120000.txt",
                    f"contenido-{i}".encode(), "text/plain",
                    file_id=f"id-{i}")
                ids.append(file_id)
            first = fx.service.backfill(limit=2, batch_size=1)
            self.assertEqual((first["total"], first["updated"]), (2, 2))
            self.assertTrue(first["has_more"])
            self.assertEqual(first["next_after_id"], "id-1")
            self.assertIsNone(fx.row("id-2")["taken_at"])
            second = fx.service.backfill(
                limit=2, after_id=first["next_after_id"])
            self.assertEqual((second["total"], second["updated"]), (2, 2))
            third = fx.service.backfill(
                after_id=second["next_after_id"])
            self.assertEqual((third["total"], third["updated"]), (1, 1))
            self.assertFalse(third["has_more"])
            for file_id in ids:
                self.assertEqual(fx.row(file_id)["taken_source"],
                                 "filename")

    def test_tool_cli_json_dry_run_and_real(self):
        with tempfile.TemporaryDirectory() as tmp:
            fx = BackfillFixture(tmp)
            file_id, _, _ = fx.add("IMG_20240101_120000.txt", b"tool",
                                   "text/plain")
            tool = (Path(__file__).resolve().parent.parent
                    / "tools" / "backfill_taken_at.py")
            env = {k: v for k, v in os.environ.items()
                   if k != "DRIVE_DATA_DIR"}
            for extra, expect_updated in ((["--dry-run"], 1), ([], 1),
                                          ([], 0)):
                proc = subprocess.run(
                    [sys.executable, str(tool), "--data-dir",
                     str(fx.config.data_dir), *extra],
                    capture_output=True, text=True, timeout=30, env=env)
                self.assertEqual(proc.returncode, 0, proc.stderr)
                report = json.loads(proc.stdout)
                self.assertEqual(report["total"], 1)
                self.assertEqual(report["updated"], expect_updated)
                self.assertEqual(report["by_source"], {"filename": 1})
            self.assertEqual(fx.row(file_id)["taken_source"], "filename")
            # Catálogo ausente -> error JSON y código 2.
            proc = subprocess.run(
                [sys.executable, str(tool), "--data-dir",
                 str(Path(tmp) / "nada")],
                capture_output=True, text=True, timeout=30, env=env)
            self.assertEqual(proc.returncode, 2)
            self.assertEqual(json.loads(proc.stdout)["code"],
                             "catalog_not_found")


if __name__ == "__main__":
    unittest.main()
