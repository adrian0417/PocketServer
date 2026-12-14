"""v1.7.0: tokens por dispositivo, scopes, rate limit y cabeceras.

Contrato: frase maestra = admin+drive (sigue válida en API/web durante
la transición); token de dispositivo rd1.<id>.<secreto> = solo drive,
guardado como SHA-256 del token completo. Auth solo por
Authorization: Bearer; ?token= y X-Drive-Token ya no se aceptan.
"""
from __future__ import annotations

import base64
import hashlib
import io
import json
import sqlite3
import sys
import tarfile
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "tools"))

from test_server import TempDrive  # noqa: E402
from restore_backup import restore_packages  # noqa: E402

from redmi_drive.app import create_server  # noqa: E402
from redmi_drive.auth import hash_device_token, redact_log  # noqa: E402
from redmi_drive.config import Config  # noqa: E402
from redmi_drive.db import Database  # noqa: E402
from redmi_drive.http.web import INDEX_HTML  # noqa: E402

MASTER = "test-token"


def full_request(drive, method, path, *, token=None, payload=None,
                 headers=None, raw=None):
    """Return (status, headers, body_bytes, json_or_None)."""
    data = raw
    hdrs = dict(headers or {})
    if payload is not None:
        data = json.dumps(payload).encode()
        hdrs["Content-Type"] = "application/json"
    if token is not None:
        hdrs["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(
        f"http://127.0.0.1:{drive.port}{path}", data=data,
        method=method, headers=hdrs)
    try:
        with urllib.request.urlopen(req, timeout=5) as resp:
            body = resp.read()
            status, resp_headers = resp.status, resp.headers
    except urllib.error.HTTPError as exc:
        body, status, resp_headers = exc.read(), exc.code, exc.headers
    try:
        parsed = json.loads(body) if body else None
    except Exception:
        parsed = None
    return status, resp_headers, body, parsed


def pair(drive, name="realme"):
    status, _h, _b, payload = full_request(
        drive, "POST", "/api/devices/pair", token=MASTER,
        payload={"name": name})
    assert status == 201, payload
    return payload


class ClockDrive:
    """TempDrive variant with injectable clock + custom auth limits."""

    def __init__(self, **config_kwargs):
        self.config_kwargs = config_kwargs
        self.now = [1_700_000_000.0]

    def __enter__(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.config = Config(
            root=root, data_dir=root / "data", host="127.0.0.1", port=0,
            token=MASTER, quota_bytes=10**9, backup_threshold_bytes=10**9,
            discovery_udp_port=0, **self.config_kwargs)
        self.server = create_server(self.config, clock=lambda: self.now[0])
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(
            target=self.server.serve_forever, daemon=True)
        self.thread.start()
        return self

    def __exit__(self, *exc):
        self.server.shutdown()
        self.server.server_close()
        self.tmp.cleanup()


class DevicePairingTests(unittest.TestCase):
    def test_pair_use_rename_me_revoke_and_401(self):
        with TempDrive() as d:
            # Pairing requires a name and the master passphrase.
            status, _h, _b, err = full_request(
                d, "POST", "/api/devices/pair", token=MASTER, payload={})
            self.assertEqual(status, 400)
            self.assertEqual(err["code"], "invalid_device_name")
            self.assertEqual(full_request(
                d, "POST", "/api/devices/pair", payload={"name": "x"})[0], 401)

            paired = pair(d)
            token = paired["token"]
            device = paired["device"]
            self.assertEqual(paired["token_type"], "Bearer")
            self.assertEqual(
                set(device),
                {"id", "name", "scopes", "created_at", "last_used_at",
                 "revoked_at", "user_id"})
            self.assertEqual(device["name"], "realme")
            self.assertEqual(device["scopes"], ["drive"])
            self.assertIsNone(device["last_used_at"])
            self.assertIsNone(device["revoked_at"])
            prefix, device_id, secret = token.split(".")
            self.assertEqual(prefix, "rd1")
            self.assertEqual(device_id, device["id"])
            raw_secret = base64.urlsafe_b64decode(
                secret + "=" * (-len(secret) % 4))
            self.assertGreaterEqual(len(raw_secret), 32)

            # The device token works on the normal API; master still does.
            self.assertEqual(full_request(d, "GET", "/api/stats", token=token)[0], 200)
            self.assertEqual(full_request(d, "GET", "/api/files", token=token)[0], 200)
            self.assertEqual(full_request(d, "GET", "/api/stats", token=MASTER)[0], 200)

            # /me for device and master.
            status, _h, _b, me = full_request(d, "GET", "/api/devices/me", token=token)
            self.assertEqual(status, 200)
            self.assertEqual(me["auth_kind"], "device")
            self.assertEqual(me["device"]["id"], device_id)
            self.assertIsNotNone(me["device"]["last_used_at"])
            status, _h, _b, me = full_request(d, "GET", "/api/devices/me", token=MASTER)
            self.assertEqual(me, {"device": None, "auth_kind": "master"})

            # Rename self; master has no device to rename/revoke (clear no-op).
            status, _h, _b, renamed = full_request(
                d, "PATCH", "/api/devices/me", token=token,
                payload={"name": "realme 14 Pro"})
            self.assertEqual(status, 200)
            self.assertEqual(renamed["device"]["name"], "realme 14 Pro")
            status, _h, _b, err = full_request(
                d, "PATCH", "/api/devices/me", token=MASTER,
                payload={"name": "x"})
            self.assertEqual((status, err["code"]), (400, "master_has_no_device"))
            status, _h, _b, noop = full_request(
                d, "POST", "/api/devices/me/revoke", token=MASTER, raw=b"")
            self.assertEqual(status, 200)
            self.assertFalse(noop["revoked"])
            self.assertIsNone(noop["device"])
            self.assertEqual(full_request(d, "GET", "/api/stats", token=MASTER)[0], 200)

            # Self-revoke is immediate: next use is 401 everywhere.
            status, _h, _b, revoked = full_request(
                d, "POST", "/api/devices/me/revoke", token=token, raw=b"")
            self.assertEqual(status, 200)
            self.assertTrue(revoked["revoked"])
            self.assertFalse(revoked["already_revoked"])
            self.assertIsNotNone(revoked["device"]["revoked_at"])
            self.assertEqual(full_request(d, "GET", "/api/stats", token=token)[0], 401)
            self.assertEqual(full_request(d, "GET", "/api/devices/me", token=token)[0], 401)

            # Admin revoke is idempotent and keeps the first timestamp.
            status, _h, _b, again = full_request(
                d, "POST", f"/api/devices/{device_id}/revoke",
                token=MASTER, raw=b"")
            self.assertEqual(status, 200)
            self.assertTrue(again["already_revoked"])
            self.assertEqual(again["device"]["revoked_at"],
                             revoked["device"]["revoked_at"])
            status, _h, _b, err = full_request(
                d, "POST", "/api/devices/no-existe/revoke",
                token=MASTER, raw=b"")
            self.assertEqual((status, err["code"]), (404, "device_not_found"))

    def test_scope_403_and_list_without_hash(self):
        with TempDrive() as d:
            first = pair(d, "uno")
            second = pair(d, "dos")
            token = first["token"]
            other_id = second["device"]["id"]
            for method, path, payload in (
                ("POST", "/api/devices/pair", {"name": "tres"}),
                ("GET", "/api/devices", None),
                ("PATCH", f"/api/devices/{other_id}", {"name": "hack"}),
                ("POST", f"/api/devices/{other_id}/revoke", None),
            ):
                status, _h, _b, err = full_request(
                    d, method, path, token=token, payload=payload,
                    raw=b"" if payload is None and method == "POST" else None)
                self.assertEqual(status, 403, (method, path, err))
                self.assertEqual(err["code"], "insufficient_scope")
            # The other device was not renamed or revoked.
            status, _h, _b, listed = full_request(
                d, "GET", "/api/devices", token=MASTER)
            self.assertEqual(status, 200)
            self.assertEqual([dev["name"] for dev in listed["devices"]],
                             ["uno", "dos"])
            for dev in listed["devices"]:
                self.assertNotIn("token_hash", dev)
                self.assertNotIn("token", dev)
            self.assertEqual(full_request(
                d, "GET", "/api/stats", token=second["token"])[0], 200)
            # Admin rename works.
            status, _h, _b, renamed = full_request(
                d, "PATCH", f"/api/devices/{other_id}", token=MASTER,
                payload={"name": "dos renombrado"})
            self.assertEqual(renamed["device"]["name"], "dos renombrado")

    def test_only_hash_stored_and_audit_has_no_secrets(self):
        with TempDrive() as d:
            paired = pair(d)
            token = paired["token"]
            secret = token.split(".")[2]
            token_hash = hash_device_token(token)
            app = d.server.drive_app
            with app.db.connect() as conn:
                row = conn.execute("SELECT * FROM devices").fetchone()
                self.assertEqual(row["token_hash"], token_hash)
                self.assertEqual(
                    row["token_hash"],
                    hashlib.sha256(token.encode()).hexdigest())
            # Clear token/secret nowhere in the catalog files.
            for suffix in ("", "-wal", "-shm"):
                path = Path(str(d.config.db_path) + suffix)
                if path.exists():
                    data = path.read_bytes()
                    self.assertNotIn(token.encode(), data)
                    self.assertNotIn(secret.encode(), data)
            # A failed auth + revoke leave audit rows without secrets.
            full_request(d, "GET", "/api/stats", token="rd1." + "x" * 36 + "." + "y" * 43)
            full_request(d, "POST",
                         f"/api/devices/{paired['device']['id']}/revoke",
                         token=MASTER, raw=b"")
            with app.db.connect() as conn:
                rows = [dict(r) for r in conn.execute(
                    "SELECT event,device_id,ip,detail FROM audit_log")]
            events = {r["event"] for r in rows}
            self.assertTrue(
                {"device_paired", "auth_failed", "device_revoked"} <= events)
            blob = json.dumps(rows)
            self.assertNotIn(token, blob)
            self.assertNotIn(secret, blob)
            self.assertNotIn(token_hash, blob)

    def test_last_used_throttle(self):
        with ClockDrive() as d:
            paired = pair(d)
            token, device_id = paired["token"], paired["device"]["id"]
            app = d.server.drive_app

            def last_used():
                with app.db.connect() as conn:
                    return conn.execute(
                        "SELECT last_used_at FROM devices WHERE id=?",
                        (device_id,)).fetchone()[0]

            self.assertIsNone(last_used())
            full_request(d, "GET", "/api/stats", token=token)
            first = last_used()
            self.assertEqual(first, int(d.now[0]))
            d.now[0] += 10  # inside the 60 s throttle window
            full_request(d, "GET", "/api/stats", token=token)
            self.assertEqual(last_used(), first)
            d.now[0] += 61
            full_request(d, "GET", "/api/stats", token=token)
            self.assertEqual(last_used(), int(d.now[0]))


class BearerOnlyTests(unittest.TestCase):
    def test_query_and_header_tokens_rejected(self):
        with TempDrive() as d:
            token = pair(d)["token"]
            for path, headers in (
                (f"/api/stats?token={MASTER}", None),
                (f"/api/stats?token={token}", None),
                ("/api/stats", {"X-Drive-Token": MASTER}),
                ("/api/stats", {"X-Drive-Token": token}),
                ("/api/stats", {"Authorization": MASTER}),
                ("/api/stats", {"Authorization": "Bearer"}),
                ("/api/stats", {"Authorization": f"Basic {MASTER}"}),
            ):
                status, _h, _b, err = full_request(
                    d, "GET", path, headers=headers)
                self.assertEqual(status, 401, (path, headers, err))
                self.assertEqual(err["code"], "unauthorized")
            # Bearer still works (a stray query param is simply ignored).
            self.assertEqual(full_request(
                d, "GET", "/api/stats?token=basura", token=MASTER)[0], 200)
            self.assertEqual(full_request(
                d, "GET", "/api/stats", token=token)[0], 200)

    def test_only_root_and_health_are_public(self):
        with TempDrive() as d:
            self.assertEqual(full_request(d, "GET", "/")[0], 200)
            self.assertEqual(full_request(d, "GET", "/health")[0], 200)
            for path in ("/api/stats", "/api/files", "/api/devices",
                         "/api/no-existe", "/favicon.ico", "/health/extra"):
                self.assertEqual(full_request(d, "GET", path)[0], 401, path)
            # Authenticated unknown route is a plain 404.
            status, _h, _b, err = full_request(
                d, "GET", "/api/no-existe", token=MASTER)
            self.assertEqual((status, err["code"]), (404, "not_found"))

    def test_web_uses_session_storage_and_blob_urls(self):
        self.assertNotIn("?token=", INDEX_HTML)
        self.assertNotIn("localStorage.setItem", INDEX_HTML)
        self.assertNotIn("localStorage.getItem", INDEX_HTML)
        self.assertIn("sessionStorage", INDEX_HTML)
        self.assertIn("createObjectURL", INDEX_HTML)
        self.assertIn("'Authorization':'Bearer '", INDEX_HTML)
        self.assertIn("/api/devices/pair", INDEX_HTML)

    def test_redact_log(self):
        token = "rd1." + "a" * 36 + "." + "b" * 43
        line = redact_log(
            f'"GET /api/files/x/download?token={MASTER}&limit=1 HTTP/1.1" 200')
        self.assertNotIn(MASTER, line)
        self.assertIn("token=<redacted>", line)
        self.assertIn("limit=1", line)
        self.assertNotIn(token, redact_log(f"Authorization: Bearer {token}"))
        self.assertNotIn(token, redact_log(f"path /{token}/x"))


class SecurityHeaderTests(unittest.TestCase):
    def assert_security_headers(self, headers, *, no_store=True):
        self.assertEqual(headers.get("X-Content-Type-Options"), "nosniff")
        self.assertEqual(headers.get("X-Frame-Options"), "DENY")
        self.assertEqual(headers.get("Referrer-Policy"), "no-referrer")
        self.assertIn("frame-ancestors 'none'",
                      headers.get("Content-Security-Policy", ""))
        if no_store:
            self.assertEqual(headers.get("Cache-Control"), "no-store")
        self.assertNotIn("1.7.0", headers.get("Server", ""))

    def test_headers_on_success_error_head_and_files(self):
        with TempDrive() as d:
            file, _ = d.upload("a.txt", "", b"contenido")
            cases = [
                ("GET", "/", None, 200),
                ("GET", "/health", None, 200),
                ("GET", "/api/stats", MASTER, 200),
                ("GET", "/api/stats", None, 401),
                ("GET", "/api/no-existe", MASTER, 404),
                ("GET", f"/api/files/{file['id']}/download", MASTER, 200),
                ("HEAD", "/", None, 200),
                ("HEAD", "/health", None, 200),
                ("HEAD", "/api/stats", MASTER, 200),
                ("HEAD", "/api/stats", None, 401),
                ("HEAD", f"/api/files/{file['id']}/download", MASTER, 200),
            ]
            for method, path, token, expected in cases:
                status, headers, body, _p = full_request(
                    d, method, path, token=token)
                self.assertEqual(status, expected, (method, path))
                self.assert_security_headers(headers)
                if method == "HEAD":
                    self.assertEqual(body, b"")
                    self.assertGreater(
                        int(headers.get("Content-Length", "0")), 0)
            # 403 and 416 also carry the headers.
            token = pair(d)["token"]
            status, headers, _b, _p = full_request(
                d, "GET", "/api/devices", token=token)
            self.assertEqual(status, 403)
            self.assert_security_headers(headers)
            status, headers, _b, _p = full_request(
                d, "GET", f"/api/files/{file['id']}/download", token=MASTER,
                headers={"Range": "bytes=9999-"})
            self.assertEqual(status, 416)
            self.assert_security_headers(headers)
            # The web shell gets the inline-capable CSP, the API deny-all.
            _s, headers, _b, _p = full_request(d, "GET", "/")
            self.assertIn("script-src 'unsafe-inline'",
                          headers["Content-Security-Policy"])
            _s, headers, _b, _p = full_request(
                d, "GET", "/api/stats", token=MASTER)
            self.assertIn("default-src 'none'",
                          headers["Content-Security-Policy"])


class RateLimitTests(unittest.TestCase):
    def test_block_escalation_and_success_clears(self):
        with ClockDrive(auth_max_failures=3, admin_max_failures=2,
                        auth_window_seconds=300, auth_block_base_seconds=60,
                        auth_block_max_seconds=120) as d:
            for _ in range(3):
                self.assertEqual(full_request(
                    d, "GET", "/api/stats", token="malo")[0], 401)
            # Blocked: even the correct master gets 429 + Retry-After.
            status, headers, _b, err = full_request(
                d, "GET", "/api/stats", token=MASTER)
            self.assertEqual(status, 429)
            self.assertEqual(err["code"], "rate_limited")
            self.assertEqual(headers.get("Retry-After"), "60")
            self.assertEqual(err["retry_after"], 60)
            d.now[0] += 61
            self.assertEqual(full_request(
                d, "GET", "/api/stats", token=MASTER)[0], 200)
            # Success cleared the counter: 2 failures do not block.
            for _ in range(2):
                full_request(d, "GET", "/api/stats", token="malo")
            self.assertEqual(full_request(
                d, "GET", "/api/stats", token=MASTER)[0], 200)
            # Next block escalates (success reset escalation, so this is
            # a fresh first block of 60 s again).
            for _ in range(3):
                full_request(d, "GET", "/api/stats", token="malo")
            status, headers, _b, _e = full_request(
                d, "GET", "/api/stats", token=MASTER)
            self.assertEqual((status, headers.get("Retry-After")), (429, "60"))
            # Without an intervening success, the following block doubles
            # (capped at 120 s).
            d.now[0] += 61
            for _ in range(3):
                full_request(d, "GET", "/api/stats", token="malo")
            status, headers, _b, _e = full_request(
                d, "GET", "/api/stats", token=MASTER)
            self.assertEqual((status, headers.get("Retry-After")), (429, "120"))
            # Audit recorded the blocks without secrets.
            app = d.server.drive_app
            with app.db.connect() as conn:
                blocked = conn.execute(
                    "SELECT COUNT(*) FROM audit_log WHERE event='auth_blocked'"
                ).fetchone()[0]
            self.assertGreaterEqual(blocked, 3)

    def test_admin_bucket_is_stricter(self):
        with ClockDrive(auth_max_failures=20, admin_max_failures=2) as d:
            token = pair(d)["token"]
            # Valid device token on an admin route: 403 twice, then 429.
            for _ in range(2):
                self.assertEqual(full_request(
                    d, "POST", "/api/devices/pair", token=token,
                    payload={"name": "x"})[0], 403)
            status, headers, _b, err = full_request(
                d, "POST", "/api/devices/pair", token=MASTER,
                payload={"name": "x"})
            self.assertEqual(status, 429)
            self.assertEqual(err["code"], "rate_limited")
            self.assertTrue(headers.get("Retry-After"))
            # Normal drive use from the same IP is unaffected.
            self.assertEqual(full_request(
                d, "GET", "/api/stats", token=token)[0], 200)
            self.assertEqual(full_request(
                d, "GET", "/api/stats", token=MASTER)[0], 200)

    def test_limiter_buckets_are_bounded(self):
        from redmi_drive.auth import RateLimiter, _Bucket
        now = [1_700_000_000.0]
        config = Config(root=Path("/tmp"), data_dir=Path("/tmp/data"))
        limiter = RateLimiter(config, clock=lambda: now[0])
        for i in range(5000):
            limiter._buckets[(f"10.0.0.{i}", "drive")] = _Bucket()
        limiter.check("127.0.0.1", admin=False)
        self.assertLessEqual(len(limiter._buckets), 2)

    def test_admin_auth_failures_block_admin_first(self):
        with ClockDrive(auth_max_failures=20, admin_max_failures=2) as d:
            for _ in range(2):
                self.assertEqual(full_request(
                    d, "GET", "/api/devices", token="malo")[0], 401)
            self.assertEqual(full_request(
                d, "GET", "/api/devices", token=MASTER)[0], 429)
            self.assertEqual(full_request(
                d, "GET", "/api/stats", token=MASTER)[0], 200)


class MigrationV3Tests(unittest.TestCase):
    def test_migration_repeated_and_preserves_devices(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            config = Config(root=root, data_dir=root / "data", token="t")
            config.ensure_layout()
            # Legacy (pre-folders, pre-devices) catalog.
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
            conn.commit(); conn.close()
            db = Database(config)
            db.migrate(); db.migrate()
            with db.connect() as c:
                tables = {r[0] for r in c.execute(
                    "SELECT name FROM sqlite_master WHERE type='table'")}
                self.assertTrue({"devices", "audit_log"} <= tables)
                versions = {r[0] for r in c.execute(
                    "SELECT version FROM schema_migrations")}
                self.assertIn(3, versions)
                cols = {r[1] for r in c.execute("PRAGMA table_info(devices)")}
                self.assertEqual(
                    cols, {"id", "name", "token_hash", "scopes", "created_at",
                           "last_used_at", "revoked_at", "user_id"})
                c.execute(
                    "INSERT INTO devices(id,name,token_hash,scopes,created_at) "
                    "VALUES('d1','x',?,'drive',1)", ("a" * 64,))
            db.migrate()  # again: idempotent, data preserved
            with db.connect() as c:
                self.assertEqual(
                    c.execute("SELECT COUNT(*) FROM devices").fetchone()[0], 1)


class BackupSecurityTests(unittest.TestCase):
    def test_backup_package_has_no_token_or_hash_and_restore_drops_devices(self):
        with TempDrive() as d:
            paired = pair(d)
            token = paired["token"]
            secret = token.split(".")[2]
            token_hash = hash_device_token(token)
            d.upload("a.txt", "Docs", b"contenido-backup")
            status, backup = d.request("POST", "/api/backups", raw=b"")
            self.assertEqual(status, 201, backup)
            status, _h, package, _p = full_request(
                d, "GET", f"/api/backups/{backup['id']}/download", token=MASTER)
            self.assertEqual(status, 200)
            for needle in (token, secret, token_hash, MASTER):
                self.assertNotIn(needle.encode(), package)
            with tarfile.open(fileobj=io.BytesIO(package), mode="r:gz") as tar:
                catalog = tar.extractfile("catalog.sqlite3").read()
                manifest = tar.extractfile("manifest.json").read()
            for needle in (token, secret, token_hash):
                self.assertNotIn(needle.encode(), catalog)
                self.assertNotIn(needle.encode(), manifest)
            with tempfile.TemporaryDirectory() as tmp:
                tmp = Path(tmp)
                catalog_path = tmp / "catalog.sqlite3"
                catalog_path.write_bytes(catalog)
                conn = sqlite3.connect(catalog_path)
                tables = {r[0] for r in conn.execute(
                    "SELECT name FROM sqlite_master WHERE type='table'")}
                conn.close()
                self.assertNotIn("devices", tables)
                self.assertNotIn("audit_log", tables)

                # Craft an "old/foreign" package whose catalog DOES carry
                # a revoked device + audit rows; restore must drop them.
                conn = sqlite3.connect(catalog_path)
                conn.executescript("""
                    CREATE TABLE devices(id TEXT PRIMARY KEY,name TEXT,
                        token_hash TEXT UNIQUE,scopes TEXT,created_at INTEGER,
                        last_used_at INTEGER,revoked_at INTEGER);
                    CREATE TABLE audit_log(id INTEGER PRIMARY KEY,
                        event TEXT,device_id TEXT,ip TEXT,detail TEXT,
                        created_at INTEGER);
                """)
                conn.execute(
                    "INSERT INTO devices VALUES(?,?,?,?,?,?,?)",
                    (paired["device"]["id"], "realme", token_hash, "drive",
                     1, 2, 3))
                conn.execute(
                    "INSERT INTO audit_log(event,device_id,ip,detail,created_at) "
                    "VALUES('device_revoked',?,'127.0.0.1',NULL,3)",
                    (paired["device"]["id"],))
                conn.commit(); conn.close()
                old_package = tmp / "old.tar.gz"
                with tarfile.open(fileobj=io.BytesIO(package), mode="r:gz") as src, \
                        tarfile.open(old_package, "w:gz") as dst:
                    for member in src.getmembers():
                        data = (catalog_path.read_bytes()
                                if member.name == "catalog.sqlite3"
                                else src.extractfile(member).read())
                        info = tarfile.TarInfo(member.name)
                        info.size = len(data)
                        dst.addfile(info, io.BytesIO(data))
                dest = tmp / "restored"
                summary = restore_packages([old_package], dest)
                self.assertEqual(summary["devices_removed"], 1)
                self.assertEqual(summary["audit_rows_removed"], 1)
                restored_catalog = (dest / "catalog.sqlite3").read_bytes()
                self.assertNotIn(token_hash.encode(), restored_catalog)
                conn = sqlite3.connect(dest / "catalog.sqlite3")
                tables = {r[0] for r in conn.execute(
                    "SELECT name FROM sqlite_master WHERE type='table'")}
                conn.close()
                self.assertNotIn("devices", tables)
                self.assertNotIn("audit_log", tables)


if __name__ == "__main__":
    unittest.main()
