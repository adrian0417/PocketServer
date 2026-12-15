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

from redmi_drive.app import create_server
from redmi_drive.config import Config
from redmi_drive.services.family import (at_least, is_vpn_ip,
                                        parse_invite_qr,
                                        personal_space_id)

MASTER = "frase-maestra-familia"


class Node:
    def __init__(self, name="nodo"):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.config = Config(
            root=Path(__file__).resolve().parent.parent,
            data_dir=root / "data", host="127.0.0.1", port=0,
            token=MASTER, quota_bytes=10**9,
            backup_threshold_bytes=10**9, discovery_udp_port=0,
            cluster_sync_seconds=0, cluster_node_name=name,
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
            f"{self.url}{path}", data=data, method=method, headers=hdrs)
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

    def upload_legacy(self, name, content):
        sha = hashlib.sha256(content).hexdigest()
        status, init = self.request("POST", "/api/uploads", {
            "name": name, "mime": "text/plain", "size": len(content),
            "sha256": sha})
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
    def test_permissions_and_qr(self):
        self.assertTrue(at_least("edit", "upload"))
        self.assertFalse(at_least("view", "upload"))
        self.assertFalse(at_least("none", "view"))
        parsed = parse_invite_qr(
            "neststore://invite?url=http%3A%2F%2F192.168.1.5%3A8765"
            "&code=abc123")
        self.assertEqual(parsed["code"], "abc123")
        self.assertEqual(personal_space_id("user-xyz"),
                         "space-personal-xyz")
        self.assertTrue(is_vpn_ip("100.64.0.1"))
        self.assertFalse(is_vpn_ip("192.168.1.5"))


class FamilyFlowTests(unittest.TestCase):
    def setUp(self):
        self.node = Node()
        self.addCleanup(self.node.cleanup)

    def make_member(self, name="Lucía", quota=None):
        payload = {"name": name}
        if quota is not None:
            payload["quota_bytes"] = quota
        status, created = self.node.request(
            "POST", "/api/family/users", payload)
        self.assertEqual(status, 201, created)
        user = created["user"]
        status, invite = self.node.request(
            "POST", "/api/family/invitations",
            {"user_id": user["id"], "ttl_hours": 24})
        self.assertEqual(status, 201, invite)
        self.assertIn("neststore://invite?", invite["qr_text"])
        status, accepted = self.node.request(
            "POST", "/api/family/invite/accept",
            {"qr_text": invite["qr_text"], "device_name": "Móvil Lucía"},
            token=None)
        self.assertEqual(status, 201, accepted)
        return user, invite, accepted["token"]

    def test_adrian_admin_and_legacy_intact(self):
        status, overview = self.node.request("GET", "/api/family")
        self.assertEqual(status, 200)
        self.assertTrue(overview["admin"])
        self.assertEqual(overview["principal"]["user_id"], "user-adrian")
        names = {u["name"] for u in overview["users"]}
        self.assertIn("Adrian", names)
        spaces = {s["id"] for s in overview["spaces"]}
        self.assertIn("space-personal-adrian", spaces)
        self.assertIn("space-family", spaces)
        file = self.node.upload_legacy("de-adrian.txt", b"secreto")
        self.assertEqual(file["owner_user_id"], "user-adrian")
        status, files = self.node.request("GET", "/api/files")
        self.assertEqual(status, 200)
        self.assertEqual(len(files["files"]), 1)

    def test_member_gate_shared_album_and_permissions(self):
        private = self.node.upload_legacy("privado.txt", b"privado")
        user, invite, token = self.make_member()
        # Invitación de un solo uso.
        status, _ = self.node.request(
            "POST", "/api/family/invite/accept",
            {"code": invite["code"], "device_name": "Otro"},
            token=None)
        self.assertEqual(status, 401)
        # Gate central: rutas legacy denegadas, API familiar OK.
        for path in ("/api/files", "/api/stats", "/api/albums",
                     "/api/cluster", "/api/backups"):
            status, body = self.node.request("GET", path, token=token)
            self.assertEqual(status, 403, (path, body))
        status, me = self.node.request("GET", "/api/family/me",
                                       token=token)
        self.assertEqual(status, 200)
        self.assertEqual(me["user"]["name"], "Lucía")
        status, files = self.node.request("GET", "/api/family/files",
                                          token=token)
        self.assertEqual(files["count"], 0)  # no ve lo de Adrian
        status, _ = self.node.request(
            "GET", f"/api/family/files/{private['id']}", token=token)
        self.assertEqual(status, 404)  # ni su existencia
        # Álbum compartido + subida de la miembro al álbum.
        status, album = self.node.request(
            "POST", "/api/family/shared-album",
            {"name": "Familia 2026", "user_ids": [user["id"]],
             "permission": "edit"})
        self.assertEqual(status, 201, album)
        status, uploaded = self.node.request(
            "POST",
            f"/api/family/upload?name=foto.txt&album_id="
            f"{album['album_id']}&space_id=space-family",
            raw=b"foto-familiar", token=token,
            headers={"Content-Type": "text/plain"})
        self.assertEqual(status, 201, uploaded)
        self.assertEqual(uploaded["file"]["owner_user_id"], user["id"])
        status, files = self.node.request(
            "GET", f"/api/family/files?album_id={album['album_id']}",
            token=token)
        self.assertEqual(files["count"], 1)
        status, body = self.node.request(
            "GET",
            f"/api/family/files/{uploaded['file']['id']}/download",
            token=token)
        self.assertEqual(status, 200)
        self.assertEqual(body, b"foto-familiar")
        # Denegación explícita gana al álbum.
        self.node.request("POST", "/api/family/permissions", {
            "user_id": user["id"], "target_type": "file",
            "target_id": uploaded["file"]["id"], "permission": "none"})
        status, _ = self.node.request(
            "GET", f"/api/family/files/{uploaded['file']['id']}",
            token=token)
        self.assertEqual(status, 404)
        # Servicio sin concesión: proxy denegado; con concesión pasa
        # la puerta (el servicio puede no existir -> no 403 familiar).
        status, body = self.node.request("GET", "/svc/notas/",
                                         token=token)
        self.assertEqual(status, 403)
        self.node.request("POST", "/api/family/permissions", {
            "user_id": user["id"], "target_type": "service",
            "target_id": "notas", "permission": "edit"})
        status, me = self.node.request("GET", "/api/family/me",
                                       token=token)
        services = {s["id"]: s["permission"] for s in me["services"]}
        self.assertEqual(services["notas"], "edit")
        self.assertEqual(services["voz"], "none")

    def test_quota_disable_revoke_and_audit(self):
        user, _invite, token = self.make_member(quota=10)
        status, body = self.node.request(
            "POST", "/api/family/upload?name=grande.txt",
            raw=b"x" * 11, token=token,
            headers={"Content-Type": "text/plain"})
        self.assertEqual(status, 413, body)
        status, _ = self.node.request(
            "POST", "/api/family/upload?name=ok.txt",
            raw=b"x" * 10, token=token,
            headers={"Content-Type": "text/plain"})
        self.assertEqual(status, 201)
        # Deshabilitar corta el acceso ya (403), sin borrar datos.
        self.node.request("PATCH", f"/api/family/users/{user['id']}",
                          {"disabled": True})
        status, body = self.node.request("GET", "/api/family/me",
                                         token=token)
        self.assertEqual(status, 403)
        self.assertEqual(body.get("code"), "user_disabled")
        self.node.request("PATCH", f"/api/family/users/{user['id']}",
                          {"disabled": False})
        status, _ = self.node.request("GET", "/api/family/me",
                                      token=token)
        self.assertEqual(status, 200)
        # Revocar dispositivos del usuario: 401 en adelante.
        status, revoked = self.node.request(
            "POST", f"/api/family/users/{user['id']}/revoke-devices", {})
        self.assertEqual(revoked["revoked_devices"], 1)
        status, _ = self.node.request("GET", "/api/family/me",
                                      token=token)
        self.assertEqual(status, 401)
        # Adrian protegido.
        status, _ = self.node.request(
            "PATCH", "/api/family/users/user-adrian", {"disabled": True})
        self.assertEqual(status, 409)
        # Auditoría sin códigos de invitación.
        status, audit = self.node.request("GET", "/api/family/audit")
        events = {row["event"] for row in audit["audit"]}
        self.assertIn("family_invite_accept", events)
        self.assertIn("family_devices_revoke", events)
        self.assertNotIn("code=", json.dumps(audit))

    def test_remote_honest_limits(self):
        status, body = self.node.request(
            "PUT", "/api/family/remote", {"mode": "relay"})
        self.assertEqual(status, 409)
        status, body = self.node.request(
            "PUT", "/api/family/remote",
            {"mode": "tailscale", "endpoint_label": "redmi.tailnet.ts.net"})
        self.assertEqual(status, 200, body)
        remote = body["remote"]
        self.assertFalse(remote["relay_available"])
        self.assertEqual([o["id"] for o in remote["options"]],
                         ["tailscale", "wireguard"])
        self.assertNotIn("future_optional", json.dumps(remote))
        self.assertFalse(remote["router_opening_required"])
        self.assertEqual(remote["mode"], "tailscale")

    def test_backup_scrubs_invitations_keeps_users(self):
        user, _invite, _token = self.make_member()
        self.node.upload_legacy("para-backup.txt", b"datos")
        status, backup = self.node.request("POST", "/api/backups", {})
        self.assertIn(status, (200, 201), backup)
        # El snapshot dentro del paquete no lleva invitaciones.
        import tarfile
        packages = list(Path(self.node.config.data_dir).rglob("*.tar.gz"))
        self.assertTrue(packages)
        with tarfile.open(packages[0]) as tar:
            names = [n for n in tar.getnames() if n.endswith(".db")
                     or "catalog" in n or "snapshot" in n]
            self.assertTrue(names, tar.getnames())
            member = tar.extractfile(names[0])
            data = member.read()
        tmp = Path(self.node.tmp.name) / "snap.db"
        tmp.write_bytes(data)
        conn = sqlite3.connect(tmp)
        tables = {r[0] for r in conn.execute(
            "SELECT name FROM sqlite_master WHERE type='table'")}
        conn.close()
        self.assertNotIn("invitations", tables)
        self.assertNotIn("remote_access_settings", tables)
        self.assertNotIn("devices", tables)
        self.assertIn("users", tables)
        self.assertIn("permissions", tables)


class ClusterFamilyTests(unittest.TestCase):
    def test_users_permissions_replicate_invitations_do_not(self):
        a, b = Node("a"), Node("b")
        self.addCleanup(a.cleanup)
        self.addCleanup(b.cleanup)
        status, created = a.request("POST", "/api/family/users",
                                    {"name": "Marco",
                                     "quota_bytes": 12345})
        user_id = created["user"]["id"]
        a.request("POST", "/api/family/permissions", {
            "user_id": user_id, "target_type": "service",
            "target_id": "notas", "permission": "view"})
        a.request("POST", "/api/family/invitations",
                  {"user_id": user_id})
        a.app.cluster.scan_catalog()
        entries = a.app.cluster.catalog_entries()
        types = {e["entity_type"] for e in entries}
        self.assertIn("user", types)
        self.assertIn("permission", types)
        self.assertNotIn("invitation", types)
        result = b.app.cluster.apply_entries(entries, from_node="a")
        self.assertGreaterEqual(result["applied"], 3)
        status, overview = b.request("GET", "/api/family")
        users = {u["id"]: u for u in overview["users"]}
        self.assertIn(user_id, users)
        self.assertEqual(users[user_id]["quota_bytes"], 12345)
        # Siembra Adrian convergente: sin conflicto por timestamps.
        conflicts = b.app.cluster.conflicts()
        self.assertEqual(
            [c for c in conflicts if c["entity_id"] == "user-adrian"],
            [])


if __name__ == "__main__":
    unittest.main()
