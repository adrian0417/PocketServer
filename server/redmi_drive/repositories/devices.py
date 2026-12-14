from __future__ import annotations

from .base import BaseRepository


class DeviceRepository(BaseRepository):
    """SQL for paired devices. Only token hashes ever reach this layer."""

    table = "devices"

    def list_all(self, conn):
        # rowid breaks same-second ties in pairing order (ids are UUIDs).
        return conn.execute(
            "SELECT * FROM devices ORDER BY created_at, rowid"
        ).fetchall()

    def insert(self, conn, *, device_id: str, name: str, token_hash: str,
               scopes: str, created_at: int) -> None:
        conn.execute(
            """INSERT INTO devices(id,name,token_hash,scopes,created_at,
                                   last_used_at,revoked_at)
               VALUES(?,?,?,?,?,NULL,NULL)""",
            (device_id, name, token_hash, scopes, created_at),
        )

    def rename(self, conn, device_id: str, name: str) -> int:
        return conn.execute(
            "UPDATE devices SET name=? WHERE id=?", (name, device_id)
        ).rowcount

    def revoke(self, conn, device_id: str, revoked_at: int) -> int:
        """Idempotent: only the first revocation stamps revoked_at."""
        return conn.execute(
            "UPDATE devices SET revoked_at=? WHERE id=? AND revoked_at IS NULL",
            (revoked_at, device_id),
        ).rowcount

    def touch_last_used(self, conn, device_id: str, ts: int,
                        throttle_seconds: int) -> int:
        """Write last_used_at at most once per throttle window."""
        return conn.execute(
            """UPDATE devices SET last_used_at=?
               WHERE id=? AND revoked_at IS NULL
                 AND (last_used_at IS NULL OR last_used_at <= ?)""",
            (ts, device_id, ts - max(0, throttle_seconds)),
        ).rowcount


class AuditRepository(BaseRepository):
    """Minimal security audit trail. Callers must never pass secrets
    (tokens, hashes, passphrases) in ``detail``: stable event codes,
    device ids and source IPs only."""

    table = "audit_log"

    def record(self, conn, *, event: str, device_id: str | None,
               ip: str | None, detail: str | None, created_at: int) -> None:
        conn.execute(
            """INSERT INTO audit_log(event,device_id,ip,detail,created_at)
               VALUES(?,?,?,?,?)""",
            (event, device_id, ip, detail, created_at),
        )
