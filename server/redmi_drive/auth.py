"""Authentication, scopes and auth rate limiting.

Trust model (server 1.8.0, transition phase since 1.7.0):

- The master passphrase (``token.txt`` / ``DRIVE_TOKEN``) still works on
  the normal API and the web UI, with scopes ``admin`` + ``drive``. It
  is the only credential that can pair/list/rename/revoke devices.
- Each paired device gets its own token ``rd1.<device_id>.<secret>``
  where ``secret`` is urlsafe with >= 32 bytes of entropy. Only the
  SHA-256 of the full token is stored; the clear token is returned
  once by the pairing endpoint. Device scope is ``drive`` only.
- Credentials travel ONLY in ``Authorization: Bearer ...``. Tokens in
  the query string or ``X-Drive-Token`` are no longer accepted (they
  leak into logs/history); the web UI uses fetch + blob URLs instead.

Rate limiting is in-memory per source IP: generous for drive routes,
stricter for admin/pair routes, escalating blocks with a cap, cleared
by a successful authentication. The clock is injectable for tests.
"""
from __future__ import annotations

import hashlib
import hmac
import math
import re
import threading
import time
from collections import deque
from dataclasses import dataclass, field

from .config import Config
from .errors import RateLimitedError, UnauthorizedError
from .validation import parse_scopes

DEVICE_TOKEN_PREFIX = "rd1"
MASTER_SCOPES = frozenset({"admin", "drive"})
DEVICE_SCOPES = frozenset({"drive"})
# secrets.token_urlsafe(32) -> 43 chars; accept a little slack upwards.
_DEVICE_SECRET_RE = re.compile(r"^[A-Za-z0-9_-]{43,128}$")
_DEVICE_ID_RE = re.compile(r"^[A-Za-z0-9_-]{8,64}$")


def hash_device_token(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def parse_device_token(token: str) -> tuple[str, str] | None:
    """Return (device_id, secret) for a well-formed rd1 token, else None."""
    parts = token.split(".")
    if len(parts) != 3 or parts[0] != DEVICE_TOKEN_PREFIX:
        return None
    device_id, secret = parts[1], parts[2]
    if not _DEVICE_ID_RE.match(device_id) or not _DEVICE_SECRET_RE.match(secret):
        return None
    return device_id, secret


@dataclass(frozen=True)
class AuthContext:
    kind: str  # "master" | "device"
    scopes: frozenset
    device_id: str | None = None

    def has(self, scope: str) -> bool:
        return scope in self.scopes


@dataclass
class _Bucket:
    failures: deque = field(default_factory=deque)
    blocked_until: float = 0.0
    block_count: int = 0
    last_block_end: float = 0.0


class RateLimiter:
    """Per-IP auth failure limiter with escalating, capped blocks.

    Two buckets per IP: ``drive`` (normal API) and ``admin``
    (pair/list/rename/revoke other devices). A failure on an admin
    route counts in both, so the stricter admin limit trips first.
    Scope denials (valid device token on an admin route) count only
    in the admin bucket. Success clears the relevant bucket(s).
    """

    def __init__(self, config: Config, clock=time.time):
        self.clock = clock
        self.limits = {
            "drive": max(1, config.auth_max_failures),
            "admin": max(1, config.admin_max_failures),
        }
        self.window = max(1, config.auth_window_seconds)
        self.block_base = max(1, config.auth_block_base_seconds)
        self.block_max = max(self.block_base, config.auth_block_max_seconds)
        self._buckets: dict[tuple[str, str], _Bucket] = {}
        self._lock = threading.Lock()

    def _bucket(self, ip: str, kind: str) -> _Bucket:
        return self._buckets.setdefault((ip or "unknown", kind), _Bucket())

    def _prune(self, bucket: _Bucket, now: float) -> None:
        while bucket.failures and bucket.failures[0] <= now - self.window:
            bucket.failures.popleft()
        # Escalation memory fades once a block has been over for a
        # whole window without new failures.
        if (bucket.block_count and bucket.blocked_until <= now
                and bucket.last_block_end <= now - self.window
                and not bucket.failures):
            bucket.block_count = 0

    def _maybe_cleanup(self, now: float) -> None:
        """Bound memory: drop idle buckets once the table grows large."""
        if len(self._buckets) <= 4096:
            return
        idle = [key for key, bucket in self._buckets.items()
                if not bucket.failures and bucket.blocked_until <= now
                and bucket.last_block_end <= now - self.window]
        for key in idle:
            del self._buckets[key]

    def check(self, ip: str, *, admin: bool) -> None:
        """Raise RateLimitedError if this IP is currently blocked."""
        now = self.clock()
        retry = 0
        with self._lock:
            self._maybe_cleanup(now)
            for kind in ("drive", "admin") if admin else ("drive",):
                bucket = self._bucket(ip, kind)
                self._prune(bucket, now)
                if bucket.blocked_until > now:
                    retry = max(retry, math.ceil(bucket.blocked_until - now))
        if retry:
            raise RateLimitedError(
                "Demasiados intentos de autenticación; espera antes de reintentar",
                retry_after=retry,
            )

    def record_failure(self, ip: str, *, admin: bool,
                       admin_only: bool = False) -> int | None:
        """Count a failure; return block seconds if a block just started."""
        now = self.clock()
        kinds = ("admin",) if admin_only else (
            ("drive", "admin") if admin else ("drive",))
        started = None
        with self._lock:
            for kind in kinds:
                bucket = self._bucket(ip, kind)
                self._prune(bucket, now)
                if bucket.blocked_until > now:
                    continue
                bucket.failures.append(now)
                if len(bucket.failures) >= self.limits[kind]:
                    bucket.block_count += 1
                    block = min(
                        self.block_base * (2 ** (bucket.block_count - 1)),
                        self.block_max,
                    )
                    bucket.blocked_until = now + block
                    bucket.last_block_end = bucket.blocked_until
                    bucket.failures.clear()
                    started = max(started or 0, block)
        return started

    def record_success(self, ip: str, *, admin: bool) -> None:
        with self._lock:
            for kind in ("drive", "admin") if admin else ("drive",):
                self._buckets.pop((ip or "unknown", kind), None)


# --------------------------------------------------------------------------
# Log redaction: never let a credential reach stdout/logs, even if a
# client still sends ?token=... or echoes a device token in a path.
# --------------------------------------------------------------------------
_SENSITIVE_QUERY_RE = re.compile(
    r"([?&](?:token|access_token|auth|authorization|password|passphrase|code|"
    r"secret|api_key|apikey)=)[^&\s\"']+",
    re.IGNORECASE,
)
_BEARER_RE = re.compile(r"(Bearer\s+)[^\s\"']+", re.IGNORECASE)
_DEVICE_TOKEN_RE = re.compile(r"rd1\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+")
_GUEST_TOKEN_RE = re.compile(r"rg1\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+")
_SHARE_PATH_RE = re.compile(r"(/s/)[A-Za-z0-9_-]{20,}")


def redact_log(text: str) -> str:
    text = _SENSITIVE_QUERY_RE.sub(r"\1<redacted>", str(text))
    text = _BEARER_RE.sub(r"\1<redacted>", text)
    text = _DEVICE_TOKEN_RE.sub("rd1.<redacted>", text)
    text = _GUEST_TOKEN_RE.sub("rg1.<redacted>", text)
    text = _SHARE_PATH_RE.sub(r"\1<redacted>", text)
    return text


class Authenticator:
    def __init__(self, config: Config, db=None, devices=None, audit=None,
                 clock=time.time):
        self.config = config
        self.db = db
        self.devices = devices
        self.audit = audit
        self.clock = clock
        self.limiter = RateLimiter(config, clock=clock)

    # -- audit (best effort: auditing must never break authentication) --
    def _audit(self, event: str, *, device_id=None, ip=None, detail=None):
        if self.db is None or self.audit is None:
            return
        try:
            with self.db.connect() as conn:
                self.audit.record(
                    conn, event=event, device_id=device_id, ip=ip,
                    detail=detail, created_at=int(self.clock()),
                )
        except Exception:
            pass

    @staticmethod
    def bearer_token(headers) -> str:
        """Only ``Authorization: Bearer <token>`` is accepted."""
        auth = headers.get("Authorization", "") or ""
        scheme, sep, value = auth.partition(" ")
        if not sep or scheme.lower() != "bearer":
            return ""
        value = value.strip()
        # A token never contains whitespace; reject anything malformed
        # instead of guessing which part was meant.
        return value if value and not any(c.isspace() for c in value) else ""

    def authenticate(self, headers, *, ip: str = "", admin: bool = False) -> AuthContext:
        """Authenticate or raise 401/429. Scope checks live in dispatch,
        which calls record_success only once the scope also passes (so a
        valid device token hammering admin routes accumulates scope
        denials instead of clearing the admin bucket each time)."""
        self.limiter.check(ip, admin=admin)
        supplied = self.bearer_token(headers)
        context, reason, device_id = self._verify(supplied)
        if context is None:
            block = self.limiter.record_failure(ip, admin=admin)
            self._audit("auth_failed", device_id=device_id, ip=ip, detail=reason)
            if block:
                self._audit("auth_blocked", device_id=device_id, ip=ip,
                            detail=f"retry_after={block}")
            raise UnauthorizedError(
                "Token no válido", code="unauthorized",
                headers={"WWW-Authenticate": 'Bearer realm="redmi-drive"'},
            )
        return context

    def record_success(self, *, ip: str = "", admin: bool = False) -> None:
        self.limiter.record_success(ip, admin=admin)

    def record_scope_denial(self, context: AuthContext, *, ip: str = "") -> None:
        """Valid credential, insufficient scope (403 on an admin route)."""
        block = self.limiter.record_failure(ip, admin=True, admin_only=True)
        self._audit("auth_forbidden", device_id=context.device_id, ip=ip,
                    detail="insufficient_scope")
        if block:
            self._audit("auth_blocked", device_id=context.device_id, ip=ip,
                        detail=f"retry_after={block}")

    def _verify(self, supplied: str):
        """Return (context|None, failure_reason, device_id|None)."""
        if not supplied:
            return None, "missing_token", None
        master = self.config.token or ""
        if master and hmac.compare_digest(
                supplied.encode("utf-8"), master.encode("utf-8")):
            return AuthContext("master", MASTER_SCOPES), "", None
        parsed = parse_device_token(supplied)
        if parsed is None:
            return None, "invalid_token", None
        device_id, _secret = parsed
        if self.db is None or self.devices is None:
            return None, "unknown_device", device_id
        with self.db.connect() as conn:
            row = self.devices.get(conn, device_id)
            if row is None:
                return None, "unknown_device", device_id
            if row["revoked_at"] is not None:
                # Still compare hashes so revoked vs wrong-secret is not
                # distinguishable by timing.
                hmac.compare_digest(hash_device_token(supplied), row["token_hash"])
                return None, "revoked_device", device_id
            if not hmac.compare_digest(hash_device_token(supplied),
                                       row["token_hash"]):
                return None, "invalid_token", device_id
            scopes = frozenset(parse_scopes(row["scopes"])) or DEVICE_SCOPES
            self.devices.touch_last_used(
                conn, device_id, int(self.clock()),
                self.config.device_last_used_throttle_seconds,
            )
        return AuthContext("device", scopes, device_id), "", device_id
