"""v1.6.0: derivados suministrados por el cliente (vídeo/PDF/imagen)."""
from __future__ import annotations

import binascii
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
import zlib
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "tools"))

from test_server import TempDrive  # noqa: E402
from restore_backup import restore_packages  # noqa: E402
from redmi_drive.image_info import ImageParseError, parse_image_info, sniff_format  # noqa: E402

try:
    from PIL import Image
except Exception:
    Image = None


def _png_chunk(chunk_type: bytes, payload: bytes) -> bytes:
    return (struct.pack(">I", len(payload)) + chunk_type + payload
            + struct.pack(">I", binascii.crc32(chunk_type + payload) & 0xFFFFFFFF))


def make_png(width=64, height=48, rgb=(200, 30, 30)) -> bytes:
    """PNG real generado con stdlib (válido también para Pillow)."""
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    raw = b"".join(b"\x00" + bytes(rgb) * width for _ in range(height))
    return (b"\x89PNG\r\n\x1a\n" + _png_chunk(b"IHDR", ihdr)
            + _png_chunk(b"IDAT", zlib.compress(raw)) + _png_chunk(b"IEND", b""))


def make_image(fmt="jpeg", width=64, height=48, color=(30, 120, 200)) -> bytes:
    if Image is not None:
        buffer = io.BytesIO()
        Image.new("RGB", (width, height), color).save(buffer, fmt.upper())
        return buffer.getvalue()
    # Sin Pillow el servidor valida cabeceras con stdlib: PNG real y
    # cabeceras JPEG/WebP mínimas parseables bastan como fixture.
    if fmt == "png":
        return make_png(width, height, color)
    if fmt == "jpeg":
        sof = struct.pack(">HBHHB", 8 + 3, 8, height, width, 1) + b"\x01\x11\x00"
        sos = struct.pack(">HB", 6, 1) + b"\x01\x00\x00\x3f\x00"
        return (b"\xff\xd8\xff\xe0" + struct.pack(">H", 16)
                + b"JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00"
                + b"\xff\xc0" + sof + b"\xff\xda" + sos + b"\x00\xff\xd9")
    if fmt == "webp":  # VP8L: firma 0x2f + dimensiones empaquetadas 14 bits
        bits = (width - 1) | ((height - 1) << 14)
        payload = b"\x2f" + bits.to_bytes(4, "little")
        chunk = b"VP8L" + struct.pack("<I", len(payload)) + payload
        if len(payload) % 2:
            chunk += b"\x00"
        return b"RIFF" + struct.pack("<I", 4 + len(chunk)) + b"WEBP" + chunk
    raise ValueError(fmt)


MIME = {"jpeg": "image/jpeg", "png": "image/png", "webp": "image/webp"}


def put_derivative(drive, file_id, kind, data, fmt="jpeg", *, auth=True, headers=None):
    hdrs = {"Content-Type": MIME[fmt]}
    hdrs.update(headers or {})
    return drive.request("PUT", f"/api/files/{file_id}/derivatives/{kind}",
                         raw=data, auth=auth, headers=hdrs)


def get_with_headers(drive, path):
    req = urllib.request.Request(
        f"http://127.0.0.1:{drive.port}{path}",
        headers={"Authorization": "Bearer test-token"})
    try:
        with urllib.request.urlopen(req, timeout=5) as resp:
            return resp.status, resp.headers, resp.read()
    except urllib.error.HTTPError as exc:
        return exc.code, exc.headers, exc.read()


def file_row(drive, file_id):
    app = drive.server.drive_app
    with app.db.connect() as conn:
        return dict(conn.execute(
            "SELECT * FROM files WHERE id=?", (file_id,)).fetchone())


VIDEO = bytes(range(256)) * 40
PDF = b"%PDF-1.7\n" + b"contenido-pdf" * 50


class ImageInfoTests(unittest.TestCase):
    def test_parse_dimensions_all_formats(self):
        for fmt in ("jpeg", "png", "webp"):
            info = parse_image_info(make_image(fmt, 320, 240))
            self.assertEqual((info.format, info.width, info.height), (fmt, 320, 240))
            self.assertEqual(info.mime, MIME[fmt])
        self.assertEqual(parse_image_info(make_png(17, 9)).width, 17)

    def test_webp_vp8_and_vp8x_headers(self):
        def webp(chunk_type, payload):
            chunk = chunk_type + struct.pack("<I", len(payload)) + payload
            if len(payload) % 2:
                chunk += b"\x00"
            return b"RIFF" + struct.pack("<I", 4 + len(chunk)) + b"WEBP" + chunk

        vp8x = webp(b"VP8X", b"\x00\x00\x00\x00"
                    + (639).to_bytes(3, "little") + (479).to_bytes(3, "little"))
        self.assertEqual((parse_image_info(vp8x).width,
                          parse_image_info(vp8x).height), (640, 480))
        vp8 = webp(b"VP8 ", b"\x00\x00\x00\x9d\x01\x2a"
                   + struct.pack("<HH", 320, 200))
        self.assertEqual((parse_image_info(vp8).width,
                          parse_image_info(vp8).height), (320, 200))

    def test_corrupt_and_unknown(self):
        self.assertIsNone(sniff_format(b"GIF89a...."))
        with self.assertRaises(ImageParseError):
            parse_image_info(b"GIF89a....")
        with self.assertRaises(ImageParseError):  # PNG truncado
            parse_image_info(make_png()[:20])
        corrupted = bytearray(make_png())
        corrupted[45] ^= 0xFF  # dentro de IDAT: CRC no coincide
        with self.assertRaises(ImageParseError):
            parse_image_info(bytes(corrupted))
        with self.assertRaises(ImageParseError):  # JPEG sin SOF
            parse_image_info(b"\xff\xd8\xff\xd9")


class PutDerivativeTests(unittest.TestCase):
    def test_video_thumbnail_and_preview_roundtrip(self):
        with TempDrive() as d:
            record, _ = d.upload("clip.mp4", "", VIDEO, "video/mp4")
            self.assertFalse(record["has_thumbnail"])
            self.assertEqual(
                d.request("GET", f"/api/files/{record['id']}/thumbnail")[0], 404)

            thumb = make_image("jpeg", 320, 180)
            status, payload = put_derivative(
                d, record["id"], "thumbnail", thumb,
                headers={"X-Derivative-Sha256": hashlib.sha256(thumb).hexdigest()})
            self.assertEqual(status, 200, payload)
            self.assertTrue(payload["file"]["has_thumbnail"])
            self.assertFalse(payload["file"]["has_preview"])
            self.assertIsNone(payload["file"]["derivative_error"])

            status, headers, body = get_with_headers(
                d, f"/api/files/{record['id']}/thumbnail")
            self.assertEqual((status, body), (200, thumb))
            self.assertEqual(headers.get_content_type(), "image/jpeg")
            self.assertEqual(
                d.request("GET", f"/api/files/{record['id']}/preview")[0], 404)

            preview = make_image("webp", 1280, 720)
            status, payload = put_derivative(d, record["id"], "preview",
                                             preview, "webp")
            self.assertEqual(status, 200, payload)
            self.assertTrue(payload["file"]["has_preview"])
            self.assertEqual(payload["file"]["status"], "processed")
            status, headers, body = get_with_headers(
                d, f"/api/files/{record['id']}/preview")
            self.assertEqual((status, body), (200, preview))
            self.assertEqual(headers.get_content_type(), "image/webp")

            # Ruta content-addressed bajo derivatives/client/
            row = file_row(d, record["id"])
            expected = (d.config.client_derivatives_dir
                        / f"{record['sha256']}-thumbnail-"
                          f"{hashlib.sha256(thumb).hexdigest()}.jpg")
            self.assertEqual(row["thumb_path"], str(expected))
            self.assertTrue(expected.is_file())

            status, listed = d.request("GET", "/api/files")
            listed_file = next(f for f in listed["files"]
                               if f["id"] == record["id"])
            self.assertTrue(listed_file["has_thumbnail"])

    def test_pdf_and_image_backfill(self):
        with TempDrive() as d:
            pdf, _ = d.upload("informe.pdf", "", PDF, "application/pdf")
            thumb = make_png(200, 280)
            status, payload = put_derivative(d, pdf["id"], "thumbnail",
                                             thumb, "png")
            self.assertEqual(status, 200, payload)
            status, headers, body = get_with_headers(
                d, f"/api/files/{pdf['id']}/thumbnail")
            self.assertEqual((status, body), (200, thumb))
            self.assertEqual(headers.get_content_type(), "image/png")

            # Imagen cuyo derivado del servidor no existe (contenido no
            # procesable): backfill del cliente permitido.
            image, _ = d.upload("foto.jpg", "", b"no-es-un-jpeg-real",
                                "image/jpeg")
            status, payload = put_derivative(
                d, image["id"], "thumbnail", make_image("jpeg", 100, 100))
            self.assertEqual(status, 200, payload)
            self.assertTrue(payload["file"]["has_thumbnail"])
            # Preview de imagen sin derivado: sigue sirviendo el original.
            status, body = d.request("GET", f"/api/files/{image['id']}/preview")
            self.assertEqual((status, body), (200, b"no-es-un-jpeg-real"))

    def test_auth_not_found_trashed_and_source_type(self):
        with TempDrive() as d:
            record, _ = d.upload("clip.mp4", "", VIDEO, "video/mp4")
            thumb = make_image("jpeg")
            status, _ = put_derivative(d, record["id"], "thumbnail", thumb,
                                       auth=False)
            self.assertEqual(status, 401)
            status, err = put_derivative(d, "no-existe", "thumbnail", thumb)
            self.assertEqual((status, err["code"]), (404, "file_not_found"))

            text, _ = d.upload("nota.txt", "", b"hola", "text/plain")
            status, err = put_derivative(d, text["id"], "thumbnail", thumb)
            self.assertEqual((status, err["code"]),
                             (415, "derivative_not_allowed_for_type"))
            archive, _ = d.upload("copia.zip", "", b"PK\x03\x04zip",
                                  "application/zip")
            self.assertEqual(
                put_derivative(d, archive["id"], "preview", thumb)[0], 415)

            d.request("DELETE", f"/api/files/{record['id']}")
            status, _ = put_derivative(d, record["id"], "thumbnail", thumb)
            self.assertEqual(status, 404)

    def test_type_magic_hash_and_corrupt_validation(self):
        with TempDrive() as d:
            record, _ = d.upload("clip.mp4", "", VIDEO, "video/mp4")
            # Content-Type no soportado
            status, err = d.request(
                "PUT", f"/api/files/{record['id']}/derivatives/thumbnail",
                raw=b"GIF89a" + b"\x00" * 20,
                headers={"Content-Type": "image/gif"})
            self.assertEqual((status, err["code"]),
                             (415, "unsupported_derivative_type"))
            # Magic bytes no coinciden con el Content-Type
            status, err = put_derivative(d, record["id"], "thumbnail",
                                         make_png(), "jpeg")
            self.assertEqual((status, err["code"]),
                             (415, "derivative_type_mismatch"))
            status, err = d.request(
                "PUT", f"/api/files/{record['id']}/derivatives/thumbnail",
                raw=b"esto no es una imagen",
                headers={"Content-Type": "image/png"})
            self.assertEqual(status, 415)
            # Hash declarado no coincide
            status, err = put_derivative(
                d, record["id"], "thumbnail", make_image("jpeg"),
                headers={"X-Derivative-Sha256": "0" * 64})
            self.assertEqual((status, err["code"]),
                             (422, "derivative_hash_mismatch"))
            # Imagen corrupta/no parseable (magic correcto, cuerpo truncado)
            status, err = put_derivative(d, record["id"], "thumbnail",
                                         make_png()[:20], "png")
            self.assertEqual((status, err["code"]), (422, "derivative_corrupt"))
            status, err = put_derivative(d, record["id"], "thumbnail",
                                         b"\xff\xd8\xff\xd9", "jpeg")
            self.assertEqual(status, 422)
            # Cuerpo vacío
            status, err = put_derivative(d, record["id"], "thumbnail", b"",
                                         "jpeg")
            self.assertEqual(status, 422)
            # Nada de lo anterior dejó derivado
            self.assertFalse(file_row(d, record["id"])["thumb_path"])

    def test_size_and_dimension_limits(self):
        with TempDrive() as d:
            record, _ = d.upload("clip.mp4", "", VIDEO, "video/mp4")
            # Tamaño: thumbnail > 512 KiB, preview > 2 MiB
            big_thumb = make_image("jpeg") + b"\x00" * (512 * 1024)
            status, err = put_derivative(d, record["id"], "thumbnail", big_thumb)
            self.assertEqual((status, err["code"]), (413, "derivative_too_large"))
            big_preview = make_image("jpeg") + b"\x00" * (2 * 1024 * 1024)
            status, err = put_derivative(d, record["id"], "preview", big_preview)
            self.assertEqual((status, err["code"]), (413, "derivative_too_large"))
            # Dimensiones: thumbnail máx 1024, preview máx 2048
            status, err = put_derivative(
                d, record["id"], "thumbnail", make_image("jpeg", 1025, 10))
            self.assertEqual((status, err["code"]),
                             (413, "derivative_dimensions_too_large"))
            status, err = put_derivative(
                d, record["id"], "thumbnail", make_image("png", 10, 2000), "png")
            self.assertEqual(status, 413)
            status, err = put_derivative(
                d, record["id"], "preview", make_image("webp", 2049, 10), "webp")
            self.assertEqual(status, 413)
            # En el límite exacto sí entra
            status, _ = put_derivative(
                d, record["id"], "thumbnail", make_image("jpeg", 1024, 1024))
            self.assertEqual(status, 200)
            status, _ = put_derivative(
                d, record["id"], "preview", make_image("jpeg", 2048, 16))
            self.assertEqual(status, 200)

    def test_shared_between_rows_replacement_and_orphan_cleanup(self):
        with TempDrive() as d:
            first, _ = d.upload("clip.mp4", "", VIDEO, "video/mp4")
            second, dedup = d.upload("copia.mp4", "Otra", VIDEO, "video/mp4")
            self.assertTrue(dedup)

            thumb_a = make_image("jpeg", 320, 180, (255, 0, 0))
            status, _ = put_derivative(d, first["id"], "thumbnail", thumb_a)
            self.assertEqual(status, 200)
            # La otra fila viva con el mismo SHA comparte el derivado
            status, got = d.request("GET", f"/api/files/{second['id']}")
            self.assertTrue(got["file"]["has_thumbnail"])
            path_a = file_row(d, first["id"])["thumb_path"]
            self.assertEqual(path_a, file_row(d, second["id"])["thumb_path"])

            # Re-PUT idéntico: misma ruta, sigue existiendo
            put_derivative(d, second["id"], "thumbnail", thumb_a)
            self.assertEqual(file_row(d, first["id"])["thumb_path"], path_a)
            self.assertTrue(Path(path_a).is_file())

            # Reemplazo por otro derivado: el anterior queda huérfano y se borra
            thumb_b = make_image("jpeg", 320, 180, (0, 0, 255))
            put_derivative(d, second["id"], "thumbnail", thumb_b)
            path_b = file_row(d, first["id"])["thumb_path"]
            self.assertNotEqual(path_a, path_b)
            self.assertFalse(Path(path_a).exists())
            self.assertTrue(Path(path_b).is_file())
            status, body = d.request(
                "GET", f"/api/files/{first['id']}/thumbnail")
            self.assertEqual(body, thumb_b)

    def test_replacement_keeps_derivative_referenced_by_trashed_row(self):
        with TempDrive() as d:
            first, _ = d.upload("clip.mp4", "", VIDEO, "video/mp4")
            second, _ = d.upload("copia.mp4", "", VIDEO, "video/mp4")
            put_derivative(d, first["id"], "thumbnail",
                           make_image("jpeg", color=(255, 0, 0)))
            path_a = file_row(d, first["id"])["thumb_path"]
            d.request("DELETE", f"/api/files/{second['id']}")  # a papelera
            # Solo las filas vivas se actualizan; la de papelera sigue
            # referenciando el derivado anterior, que no se borra.
            put_derivative(d, first["id"], "thumbnail",
                           make_image("jpeg", color=(0, 255, 0)))
            self.assertTrue(Path(path_a).is_file())
            self.assertEqual(file_row(d, second["id"])["thumb_path"], path_a)
            # Al purgar la fila de papelera, su derivado se libera.
            status, purged = d.request(
                "DELETE", f"/api/files/{second['id']}/purge")
            self.assertEqual(status, 200)
            self.assertIn("thumbnail", purged["derivatives_deleted"])
            self.assertFalse(Path(path_a).exists())

    def test_purge_refcount_shared_client_derivative(self):
        with TempDrive() as d:
            first, _ = d.upload("clip.mp4", "", VIDEO, "video/mp4")
            second, _ = d.upload("copia.mp4", "", VIDEO, "video/mp4")
            thumb = make_image("jpeg")
            put_derivative(d, first["id"], "thumbnail", thumb)
            path = Path(file_row(d, first["id"])["thumb_path"])

            d.request("DELETE", f"/api/files/{first['id']}")
            status, purged = d.request("DELETE", f"/api/files/{first['id']}/purge")
            self.assertEqual(status, 200)
            self.assertNotIn("thumbnail", purged["derivatives_deleted"])
            self.assertTrue(path.is_file())  # la otra fila lo sigue usando
            status, body = d.request(
                "GET", f"/api/files/{second['id']}/thumbnail")
            self.assertEqual((status, body), (200, thumb))

            d.request("DELETE", f"/api/files/{second['id']}")
            status, purged = d.request(
                "DELETE", f"/api/files/{second['id']}/purge")
            self.assertIn("thumbnail", purged["derivatives_deleted"])
            self.assertFalse(path.exists())


class DerivativeBackupTests(unittest.TestCase):
    def _download_package(self, d, backup_id, dest_dir: Path) -> Path:
        status, package = d.request("GET", f"/api/backups/{backup_id}/download")
        self.assertEqual(status, 200)
        path = dest_dir / f"pkg-{backup_id[:8]}.tar.gz"
        path.write_bytes(package)
        return path

    def test_backup_includes_client_derivatives_and_restore(self):
        with TempDrive() as d, tempfile.TemporaryDirectory() as tmp:
            record, _ = d.upload("clip.mp4", "", VIDEO, "video/mp4")
            thumb = make_image("jpeg", 320, 180)
            preview = make_png(640, 360)
            put_derivative(d, record["id"], "thumbnail", thumb)
            put_derivative(d, record["id"], "preview", preview, "png")

            status, backup = d.request("POST", "/api/backups", raw=b"")
            self.assertEqual(status, 201, backup)
            external = Path(tmp) / "external"; external.mkdir()
            package = self._download_package(d, backup["id"], external)

            with tarfile.open(package, "r:gz") as tar:
                names = tar.getnames()
                manifest = json.loads(
                    tar.extractfile("manifest.json").read().decode())
            thumb_arc = (f"derivatives/client/{record['sha256']}-thumbnail-"
                         f"{hashlib.sha256(thumb).hexdigest()}.jpg")
            preview_arc = (f"derivatives/client/{record['sha256']}-preview-"
                           f"{hashlib.sha256(preview).hexdigest()}.png")
            self.assertIn(thumb_arc, names)
            self.assertIn(preview_arc, names)
            listed = {e["path"]: e for e in manifest["derivatives"]}
            self.assertEqual(listed[thumb_arc]["sha256"],
                             hashlib.sha256(thumb).hexdigest())
            self.assertEqual(listed[thumb_arc]["size"], len(thumb))
            self.assertEqual(manifest["files"][0]["thumbnail"], thumb_arc)
            self.assertEqual(manifest["files"][0]["preview"], preview_arc)

            dest = Path(tmp) / "restored"
            summary = restore_packages([package], dest)
            self.assertTrue(summary["ok"], summary)
            self.assertEqual(summary["derivatives_extracted"], 2)
            self.assertEqual(summary["derivatives_nulled"], 0)
            conn = sqlite3.connect(dest / "catalog.sqlite3")
            conn.row_factory = sqlite3.Row
            row = dict(conn.execute("SELECT * FROM files WHERE id=?",
                                    (record["id"],)).fetchone())
            conn.close()
            self.assertEqual(row["thumb_path"], str(dest / thumb_arc))
            self.assertEqual(Path(row["thumb_path"]).read_bytes(), thumb)
            self.assertEqual(Path(row["preview_path"]).read_bytes(), preview)
            self.assertEqual(row["status"], "processed")

    def test_derivative_added_after_confirm_caught_up_by_next_package(self):
        with TempDrive() as d, tempfile.TemporaryDirectory() as tmp:
            record, _ = d.upload("clip.mp4", "", VIDEO, "video/mp4")
            _, pkg1 = d.request("POST", "/api/backups", raw=b"")
            d.request("POST", f"/api/backups/{pkg1['id']}/confirm", {"evidence": {"type": "verified_download", "sha256": pkg1["sha256"], "size": pkg1["size"], "external_copy_ack": True}})
            # Derivado posterior a la confirmación del original
            thumb = make_image("jpeg", 320, 180)
            put_derivative(d, record["id"], "thumbnail", thumb)
            d.upload("nuevo.txt", "", b"nuevo", "text/plain")
            status, pkg2 = d.request("POST", "/api/backups", raw=b"")
            self.assertEqual(status, 201, pkg2)

            external = Path(tmp) / "external"; external.mkdir()
            paths = [self._download_package(d, pkg1["id"], external),
                     self._download_package(d, pkg2["id"], external)]
            with tarfile.open(paths[1], "r:gz") as tar:
                names = tar.getnames()
            self.assertTrue(any(n.startswith("derivatives/client/")
                                for n in names), names)
            dest = Path(tmp) / "restored"
            summary = restore_packages(paths, dest)
            self.assertTrue(summary["ok"], summary)
            self.assertEqual(summary["derivatives_nulled"], 0)
            conn = sqlite3.connect(dest / "catalog.sqlite3")
            conn.row_factory = sqlite3.Row
            row = dict(conn.execute("SELECT * FROM files WHERE id=?",
                                    (record["id"],)).fetchone())
            conn.close()
            self.assertEqual(Path(row["thumb_path"]).read_bytes(), thumb)

    def test_old_package_without_derivatives_still_restores(self):
        """Paquete formato pre-1.6.0: sin derivatives/ ni clave en el
        manifiesto; el catálogo referencia un derivado que no va en el
        paquete y debe quedar anulado, no romper la restauración."""
        with TempDrive() as d, tempfile.TemporaryDirectory() as tmp:
            record, _ = d.upload("clip.mp4", "", VIDEO, "video/mp4")
            put_derivative(d, record["id"], "thumbnail", make_image("jpeg"))
            _, backup = d.request("POST", "/api/backups", raw=b"")
            external = Path(tmp) / "external"; external.mkdir()
            package = self._download_package(d, backup["id"], external)

            old_package = external / "old-format.tar.gz"
            with tarfile.open(package, "r:gz") as src, \
                    tarfile.open(old_package, "w:gz") as dst:
                for member in src.getmembers():
                    if member.name.startswith("derivatives/"):
                        continue
                    payload = src.extractfile(member).read()
                    if member.name == "manifest.json":
                        manifest = json.loads(payload.decode())
                        manifest.pop("derivatives", None)
                        for entry in manifest["files"]:
                            entry.pop("thumbnail", None)
                            entry.pop("preview", None)
                        payload = json.dumps(manifest).encode()
                    info = tarfile.TarInfo(member.name)
                    info.size = len(payload)
                    dst.addfile(info, io.BytesIO(payload))

            dest = Path(tmp) / "restored"
            summary = restore_packages([old_package], dest)
            self.assertTrue(summary["ok"], summary)
            self.assertEqual(summary["derivatives_nulled"], 1)
            conn = sqlite3.connect(dest / "catalog.sqlite3")
            conn.row_factory = sqlite3.Row
            row = dict(conn.execute("SELECT * FROM files WHERE id=?",
                                    (record["id"],)).fetchone())
            conn.close()
            self.assertIsNone(row["thumb_path"])
            self.assertEqual(Path(row["object_path"]).read_bytes(), VIDEO)


if __name__ == "__main__":
    unittest.main()
