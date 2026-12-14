"""Bloque D fase 4 (1.32.0): experiencia con permisos familiares."""
from __future__ import annotations

import hashlib
import io
import json
import sqlite3
import struct
import tarfile
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
import zipfile
from datetime import datetime
from pathlib import Path

from redmi_drive.app import create_server
from redmi_drive.config import Config
from redmi_drive.media_tags import (extract_document_text,
                                    read_audio_tags)
from redmi_drive.services.block_d import (memory_definitions,
                                          node_health_label,
                                          validate_rule)

MASTER = "frase-maestra-bloque-d"
BASE = "/api/family/experience"


def id3_mp3(title="Canción", artist="Artista", album="Álbum"):
    def frame(fid, payload):
        return fid + struct.pack(">I", len(payload)) + b"\x00\x00" \
            + payload

    def text(value):
        return b"\x03" + value.encode()

    frames = frame(b"TIT2", text(title)) + frame(b"TPE1", text(artist)) \
        + frame(b"TALB", text(album)) + frame(b"TRCK", text("2/8")) \
        + frame(b"APIC", b"\x03image/jpeg\x00\x03\x00"
                b"\xff\xd8\xff\xe0cover\xff\xd9")
    size = len(frames)
    sync = bytes([(size >> 21) & 0x7F, (size >> 14) & 0x7F,
                  (size >> 7) & 0x7F, size & 0x7F])
    return b"ID3\x03\x00\x00" + sync + frames + b"\xff\xfb" \
        + b"\x00" * 1500


def docx_bytes(text="Hola desde DOCX"):
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as archive:
        archive.writestr(
            "word/document.xml",
            '<?xml version="1.0"?><w:document '
            'xmlns:w="urn:x"><w:body><w:p><w:r><w:t>'
            + text + "</w:t></w:r></w:p></w:body></w:document>")
    return buffer.getvalue()


class Node:
    def __init__(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.config = Config(
            root=Path(__file__).resolve().parent.parent,
            data_dir=root / "data", host="127.0.0.1", port=0,
            token=MASTER, backup_threshold_bytes=10**9,
            discovery_udp_port=0, cluster_sync_seconds=0,
            compute_poll_seconds=0)
        self.server = create_server(self.config)
        self.port = self.server.server_address[1]
        self.url = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(
            target=self.server.serve_forever, daemon=True)
        self.thread.start()

    @property
    def app(self):
        return self.server.drive_app

    def cleanup(self):
        try:
            self.app.runtime.shutdown()
        except Exception:
            pass
        self.server.shutdown()
        self.server.server_close()
        self.tmp.cleanup()

    def request(self, method, path, payload=None, *, token=MASTER,
                raw=None, headers=None):
        data = raw
        hdrs = dict(headers or {})
        if payload is not None:
            data = json.dumps(payload).encode()
            hdrs["Content-Type"] = "application/json"
        if token:
            hdrs["Authorization"] = f"Bearer {token}"
        req = urllib.request.Request(
            f"{self.url}{path}", data=data, method=method,
            headers=hdrs)
        try:
            with urllib.request.urlopen(req, timeout=15) as resp:
                body = resp.read()
                if body and resp.headers.get_content_type() == \
                        "application/json":
                    return resp.status, json.loads(body)
                return resp.status, body
        except urllib.error.HTTPError as exc:
            body = exc.read()
            try:
                return exc.code, json.loads(body)
            except Exception:
                return exc.code, body

    def upload(self, name, content, mime, taken_at=None):
        sha = hashlib.sha256(content).hexdigest()
        payload = {"name": name, "mime": mime, "size": len(content),
                   "sha256": sha}
        if taken_at:
            payload["taken_at"] = taken_at
        status, init = self.request("POST", "/api/uploads", payload)
        assert status == 201, init
        if init.get("deduplicated"):
            return init["file"]
        uid = init["upload_id"]
        status, _ = self.request(
            "PATCH", f"/api/uploads/{uid}", raw=content,
            headers={"Upload-Offset": "0"})
        assert status == 200
        status, done = self.request(
            "POST", f"/api/uploads/{uid}/complete", {})
        assert status in (200, 201), done
        return done["file"]


class PureTests(unittest.TestCase):
    def test_rule_validation_and_memories(self):
        rule = validate_rule({"kind": "month", "year": 2025,
                              "month": 6, "media_type": "image"})
        self.assertEqual(rule["month"], 6)
        with self.assertRaises(Exception):
            validate_rule({"kind": "sql", "where": "1=1"})
        with self.assertRaises(Exception):
            validate_rule({"kind": "month", "year": 2025,
                           "month": 13})
        keys = [d["key"] for d in memory_definitions(
            datetime(2026, 12, 13))]
        self.assertIn("on_this_day", keys)
        self.assertEqual(node_health_label(
            {"online": True, "free_bytes": 1, "total_bytes": 100}),
            "casi lleno")
        self.assertEqual(node_health_label({"online": False}),
                         "sin conexión")

    def test_media_tags_and_document_text(self):
        with tempfile.TemporaryDirectory() as tmp:
            mp3 = Path(tmp) / "a.mp3"
            mp3.write_bytes(id3_mp3())
            tags, cover = read_audio_tags(mp3, name="a.mp3",
                                          mime="audio/mpeg")
            self.assertEqual(tags["artist"], "Artista")
            self.assertEqual(tags["track_no"], 2)
            self.assertTrue(cover)
            docx = Path(tmp) / "a.docx"
            docx.write_bytes(docx_bytes())
            out = extract_document_text(docx, name="a.docx")
            self.assertIn("Hola desde DOCX", out["text"])
            self.assertFalse(out["editable"])


class BlockDFlowTests(unittest.TestCase):
    def setUp(self):
        self.node = Node()
        self.addCleanup(self.node.cleanup)

    def make_member(self, name="Lucía"):
        status, out = self.node.request(
            "POST", "/api/family/users", {"name": name})
        assert status == 201, out
        user = out["user"]
        status, invite = self.node.request(
            "POST", "/api/family/invitations",
            {"user_id": user["id"]})
        assert status == 201, invite
        status, accepted = self.node.request(
            "POST", "/api/family/invite/accept",
            {"qr_text": invite["qr_text"], "device_name": "móvil"},
            token=None)
        assert status == 201, accepted
        return user, accepted["token"]

    def test_memories_smart_albums_editable(self):
        n = self.node
        now = int(datetime.now().timestamp())
        photo = n.upload("fav.jpg", b"\xff\xd8fav" + b"x" * 100,
                         "image/jpeg", taken_at=now - 86400)
        other = n.upload("otra.jpg", b"\xff\xd8otra" + b"y" * 100,
                         "image/jpeg", taken_at=now - 2 * 86400)
        status, _ = n.request("PATCH", f"/api/files/{photo['id']}",
                              {"favorite": True})
        self.assertEqual(status, 200)
        status, out = n.request("GET", f"{BASE}/memories")
        self.assertEqual(status, 200, out)
        favorites = next(m for m in out["memories"]
                         if m["key"] == "favorites")
        self.assertEqual(favorites["file_count"], 1)
        # Ocultar y volver a mostrar el recuerdo.
        status, _ = n.request("POST", f"{BASE}/memories/preference",
                              {"key": "favorites",
                               "state": "hidden"})
        self.assertEqual(status, 200)
        _, out = n.request("GET", f"{BASE}/memories")
        self.assertNotIn("favorites",
                         [m["key"] for m in out["memories"]])
        n.request("POST", f"{BASE}/memories/preference",
                  {"key": "favorites", "state": "pinned"})
        # Álbum inteligente editable + override + materializar.
        status, out = n.request("POST", f"{BASE}/smart-albums", {
            "name": "Favoritas", "rule": {"kind": "favorites"}})
        self.assertEqual(status, 201, out)
        album = out["smart_album"]
        self.assertEqual(album["file_count"], 1)
        status, out = n.request(
            "POST", f"{BASE}/smart-albums/{album['id']}/override",
            {"file_id": other["id"], "action": "include"})
        self.assertEqual(out["smart_album"]["file_count"], 2)
        status, out = n.request(
            "POST", f"{BASE}/smart-albums/{album['id']}/override",
            {"file_id": photo["id"], "action": "exclude"})
        self.assertEqual(out["smart_album"]["file_count"], 1)
        status, out = n.request(
            "PATCH", f"{BASE}/smart-albums/{album['id']}",
            {"name": "Favoritas editadas",
             "rule": {"kind": "recent", "days": 30,
                      "media_type": "image"}})
        self.assertEqual(out["smart_album"]["name"],
                         "Favoritas editadas")
        status, out = n.request(
            "POST", f"{BASE}/smart-albums/{album['id']}/materialize",
            {})
        self.assertEqual(status, 201, out)
        self.assertGreaterEqual(out["file_count"], 1)
        status, out = n.request(
            "DELETE", f"{BASE}/smart-albums/{album['id']}")
        self.assertTrue(out["deleted"])
        # Los archivos siguen vivos.
        status, _ = n.request("GET", f"/api/files/{photo['id']}")
        self.assertEqual(status, 200)

    def test_people_opt_in_local_no_templates(self):
        n = self.node
        photo = n.upload("p.jpg", b"\xff\xd8p" + b"z" * 50,
                         "image/jpeg")
        status, out = n.request("GET", f"{BASE}/people/status")
        self.assertFalse(out["enabled"])
        self.assertEqual(out["templates_stored"], 0)
        self.assertFalse(out["biometric_upload"])
        status, out = n.request("POST", f"{BASE}/people",
                                {"name": "Lucía"})
        self.assertEqual(status, 409, out)
        status, out = n.request("POST", f"{BASE}/people/enable",
                                {"consent": True})
        self.assertEqual(status, 400, out)
        status, out = n.request(
            "POST", f"{BASE}/people/enable",
            {"consent": True, "local_only": True})
        self.assertEqual(status, 200, out)
        self.assertTrue(out["enabled"])
        status, out = n.request(
            "POST", f"{BASE}/people",
            {"name": "X", "embedding": [0.1, 0.2]})
        self.assertEqual(status, 400, out)
        status, out = n.request("POST", f"{BASE}/people",
                                {"name": "Lucía"})
        self.assertEqual(status, 201, out)
        person = out["person"]
        status, out = n.request(
            "POST", f"{BASE}/people/{person['id']}/files",
            {"file_id": photo["id"], "source": "manual",
             "box": {"x": 0.1, "y": 0.1, "w": 0.3, "h": 0.3}})
        self.assertEqual(out["person"]["file_count"], 1)
        # Sin columnas biométricas en el esquema.
        with n.app.db.connect() as conn:
            cols = {r[1] for r in conn.execute(
                "PRAGMA table_info(person_files)")}
            self.assertFalse(cols & {"embedding", "template",
                                     "face_vector"})
        # Desactivar oculta; borrar es total e idempotente.
        n.request("POST", f"{BASE}/people/disable", {})
        status, _ = n.request("GET", f"{BASE}/people")
        self.assertEqual(status, 409)
        status, out = n.request("POST", f"{BASE}/people/erase",
                                {"scope": "all"})
        self.assertTrue(out["erased"])
        self.assertEqual(out["people_deleted"], 1)
        status, out = n.request("POST", f"{BASE}/people/erase",
                                {"scope": "all"})
        self.assertEqual(out["people_deleted"], 0)

    def test_music_library_playlist_queue_offline(self):
        n = self.node
        song = n.upload("cancion.mp3", id3_mp3(), "audio/mpeg")
        status, out = n.request("GET", f"{BASE}/music")
        self.assertEqual(status, 200, out)
        track = out["tracks"][0]
        self.assertEqual(track["title"], "Canción")
        self.assertEqual(track["artist"], "Artista")
        self.assertTrue(track["has_cover"])
        status, cover = n.request(
            "GET", f"{BASE}/music/tracks/{song['id']}/cover")
        self.assertEqual(status, 200)
        self.assertTrue(cover.startswith(b"\xff\xd8"))
        status, out = n.request("POST", f"{BASE}/music/playlists",
                                {"name": "Viaje"})
        playlist = out["playlist"]
        status, out = n.request(
            "POST", f"{BASE}/music/playlists/{playlist['id']}/items",
            {"file_ids": [song["id"]]})
        self.assertEqual(out["added"], 1)
        self.assertEqual(out["playlist"]["track_count"], 1)
        status, out = n.request("PUT", f"{BASE}/music/queue", {
            "file_ids": [song["id"]], "current_index": 0,
            "position_ms": 1234, "shuffle": True,
            "repeat_mode": "all"})
        self.assertEqual(out["queue"]["position_ms"], 1234)
        self.assertTrue(out["queue"]["shuffle"])
        status, out = n.request("POST", f"{BASE}/music/played",
                                {"file_id": song["id"],
                                 "position_ms": 5000})
        self.assertEqual(out["play_count"], 1)
        status, out = n.request(
            "GET", f"{BASE}/music/offline-manifest"
                   f"?playlist_id={playlist['id']}")
        self.assertEqual(out["count"], 1)
        self.assertGreater(out["total_bytes"], 0)

    def test_documents_preview_edit_versions_bookmark(self):
        n = self.node
        doc = n.upload("nota.txt", "Hola\nmundo".encode(),
                       "text/plain")
        docx = n.upload("informe.docx", docx_bytes(),
                        "application/vnd.openxmlformats-"
                        "officedocument.wordprocessingml.document")
        status, out = n.request("GET", f"{BASE}/documents")
        self.assertEqual(out["total"], 2)
        status, out = n.request(
            "GET", f"{BASE}/documents/{docx['id']}/preview")
        self.assertIn("Hola desde DOCX", out["text"])
        self.assertFalse(out["can_edit"])
        status, out = n.request(
            "GET", f"{BASE}/documents/{doc['id']}/preview")
        self.assertTrue(out["can_edit"])
        base = out["base_sha256"]
        status, out = n.request(
            "PUT", f"{BASE}/documents/{doc['id']}/content",
            {"content": "Editado", "base_sha256": "0" * 64})
        self.assertEqual(status, 409, out)
        status, out = n.request(
            "PUT", f"{BASE}/documents/{doc['id']}/content",
            {"content": "Editado", "base_sha256": base})
        self.assertEqual(status, 200, out)
        self.assertTrue(out["changed"])
        self.assertEqual(out["version_no"], 2)
        status, out = n.request(
            "GET", f"/api/files/{doc['id']}/versions")
        self.assertGreaterEqual(len(out["versions"]), 2)
        status, out = n.request(
            "POST", f"{BASE}/documents/{doc['id']}/bookmark",
            {"page": 1, "note": "revisar"})
        self.assertEqual(out["document"]["bookmarks"][0]["note"],
                         "revisar")

    def test_family_permissions_and_node_map_redaction(self):
        n = self.node
        song = n.upload("privada.mp3", id3_mp3(), "audio/mpeg")
        doc = n.upload("privado.txt", b"secreto", "text/plain")
        user, token = self.make_member()
        # Sin servicio concedido: música/documentos 403.
        status, _ = n.request("GET", f"{BASE}/music", token=token)
        self.assertEqual(status, 403)
        status, _ = n.request("GET", f"{BASE}/documents",
                              token=token)
        self.assertEqual(status, 403)
        # Mapa de nodos: resumen simple sin URLs ni ids.
        status, out = n.request("GET", f"{BASE}/node-map",
                                token=token)
        self.assertEqual(status, 200, out)
        self.assertNotIn("base_url", out["nodes"][0])
        self.assertNotIn("node_id", out["nodes"][0])
        self.assertIn("headline", out["summary"])
        # Conceder servicios: ve la biblioteca pero no lo privado.
        for service in ("musica", "documentos"):
            status, _ = n.request("POST", "/api/family/permissions", {
                "user_id": user["id"], "target_type": "service",
                "target_id": service, "permission": "edit"})
            self.assertEqual(status, 200)
        status, out = n.request("GET", f"{BASE}/music", token=token)
        self.assertEqual(out["total"], 0)
        status, out = n.request("GET", f"{BASE}/documents",
                                token=token)
        self.assertEqual(out["total"], 0)
        status, _ = n.request(
            "GET", f"{BASE}/documents/{doc['id']}/preview",
            token=token)
        self.assertEqual(status, 404)
        # Compartir la canción en el espacio Familia: ahora sí.
        n.request("POST", "/api/family/spaces/space-family/members",
                  {"user_id": user["id"], "permission": "view"})
        with n.app.db.connect() as conn:
            conn.execute(
                "UPDATE files SET space_id='space-family' WHERE id=?",
                (song["id"],))
        status, out = n.request("GET", f"{BASE}/music", token=token)
        self.assertEqual(out["total"], 1)
        # Álbum inteligente del miembro solo ve lo visible.
        status, out = n.request(
            "POST", f"{BASE}/smart-albums",
            {"name": "Todo", "rule": {"kind": "all"}},
            token=token)
        self.assertEqual(status, 201, out)
        ids = [f["id"] for f in
               n.request("GET",
                         f"{BASE}/smart-albums/"
                         f"{out['smart_album']['id']}",
                         token=token)[1]["smart_album"]["files"]]
        self.assertIn(song["id"], ids)
        self.assertNotIn(doc["id"], ids)
        # Sin auth: 401 en todo el bloque.
        for path in (BASE, f"{BASE}/music", f"{BASE}/people",
                     f"{BASE}/node-map", f"{BASE}/documents"):
            status, _ = n.request("GET", path, token=None)
            self.assertEqual(status, 401, path)

    def test_backup_scrubs_people_and_personal_state(self):
        n = self.node
        n.upload("a.txt", b"hola", "text/plain")
        n.request("POST", f"{BASE}/smart-albums",
                  {"name": "Docs", "rule": {"kind": "media_type",
                                            "media_type":
                                            "document"}})
        n.request("POST", f"{BASE}/people/enable",
                  {"consent": True, "local_only": True})
        n.request("POST", f"{BASE}/people", {"name": "Lucía"})
        status, backup = n.request("POST", "/api/backups", {})
        self.assertEqual(status, 201, backup)
        status, raw = n.request(
            "GET", f"/api/backups/{backup['id']}/download")
        self.assertEqual(status, 200)
        with tarfile.open(fileobj=io.BytesIO(raw), mode="r:gz") as tar:
            snapshot = tar.extractfile("catalog.sqlite3").read()
        with tempfile.NamedTemporaryFile(suffix=".sqlite3") as tmp:
            tmp.write(snapshot)
            tmp.flush()
            conn = sqlite3.connect(tmp.name)
            tables = {r[0] for r in conn.execute(
                "SELECT name FROM sqlite_master WHERE type='table'")}
            conn.close()
        self.assertIn("smart_albums", tables)
        for absent in ("people", "person_files", "people_settings",
                       "music_queue_state", "music_plays",
                       "media_metadata", "document_bookmarks"):
            self.assertNotIn(absent, tables)


if __name__ == "__main__":
    unittest.main()
