from __future__ import annotations

import secrets
import time
import uuid

from ..auth import DEVICE_SCOPES, DEVICE_TOKEN_PREFIX, AuthContext, hash_device_token
from ..db import Database
from ..errors import NotFoundError, ValidationError
from ..http.serializers import device_to_dict
from ..repositories import AuditRepository, DeviceRepository

MAX_DEVICE_NAME = 80


def validate_device_name(value) -> str:
    name = str(value or "").strip()
    name = "".join(ch for ch in name if ch >= " " and ch != "\x7f").strip()
    if not name or len(name) > MAX_DEVICE_NAME:
        raise ValidationError(
            f"Nombre de dispositivo no válido (1-{MAX_DEVICE_NAME} caracteres)",
            code="invalid_device_name",
        )
    return name


class DeviceService:
    """Pairing and lifecycle of per-device tokens.

    The clear token exists only in the pair response; the database
    stores its SHA-256. Revocation is immediate (the next request with
    that token gets 401) and idempotent. Devices/audit are never
    exported in backups, so restoring cannot resurrect a device:
    after a restore every client must be re-paired with the master
    passphrase.
    """

    def __init__(self, db: Database, devices: DeviceRepository,
                 audit: AuditRepository, clock=time.time):
        self.db = db
        self.devices = devices
        self.audit = audit
        self.clock = clock

    def _now(self) -> int:
        return int(self.clock())

    def _get_or_404(self, conn, device_id: str):
        row = self.devices.get(conn, device_id)
        if row is None:
            raise NotFoundError("Dispositivo no encontrado",
                                code="device_not_found")
        return row

    # -- admin -----------------------------------------------------------
    def pair(self, payload: dict, *, ip: str = "") -> dict:
        name = validate_device_name(payload.get("name"))
        device_id = str(uuid.uuid4())
        # 32 bytes of entropy, urlsafe; shown once, never stored/logged.
        secret = secrets.token_urlsafe(32)
        token = f"{DEVICE_TOKEN_PREFIX}.{device_id}.{secret}"
        ts = self._now()
        with self.db.connect() as conn:
            self.devices.insert(
                conn, device_id=device_id, name=name,
                token_hash=hash_device_token(token),
                scopes=" ".join(sorted(DEVICE_SCOPES)), created_at=ts,
            )
            self.audit.record(conn, event="device_paired",
                              device_id=device_id, ip=ip or None,
                              detail=None, created_at=ts)
            row = self.devices.get(conn, device_id)
        return {
            "device": device_to_dict(row),
            "token": token,
            "token_type": "Bearer",
        }

    def list_devices(self) -> dict:
        with self.db.connect() as conn:
            rows = self.devices.list_all(conn)
        return {"devices": [device_to_dict(r) for r in rows]}

    def rename(self, device_id: str, payload: dict, *, ip: str = "") -> dict:
        name = validate_device_name(payload.get("name"))
        with self.db.connect() as conn:
            self._get_or_404(conn, device_id)
            self.devices.rename(conn, device_id, name)
            self.audit.record(conn, event="device_renamed",
                              device_id=device_id, ip=ip or None,
                              detail=None, created_at=self._now())
            row = self.devices.get(conn, device_id)
        return {"device": device_to_dict(row)}

    def revoke(self, device_id: str, *, ip: str = "") -> dict:
        with self.db.connect() as conn:
            row = self._get_or_404(conn, device_id)
            already = row["revoked_at"] is not None
            if not already:
                self.devices.revoke(conn, device_id, self._now())
                self.audit.record(conn, event="device_revoked",
                                  device_id=device_id, ip=ip or None,
                                  detail=None, created_at=self._now())
                row = self.devices.get(conn, device_id)
        return {
            "device": device_to_dict(row),
            "revoked": True,
            "already_revoked": already,
        }

    # -- self (device token, or master where the contract says so) -------
    def me(self, context: AuthContext) -> dict:
        if context.kind == "master":
            return {"device": None, "auth_kind": "master"}
        with self.db.connect() as conn:
            row = self._get_or_404(conn, context.device_id)
        return {"device": device_to_dict(row), "auth_kind": "device"}

    def rename_me(self, context: AuthContext, payload: dict,
                  *, ip: str = "") -> dict:
        if context.kind != "device" or not context.device_id:
            raise ValidationError(
                "La frase maestra no es un dispositivo; no hay nada que renombrar",
                code="master_has_no_device",
            )
        result = self.rename(context.device_id, payload, ip=ip)
        result["auth_kind"] = "device"
        return result

    def revoke_me(self, context: AuthContext, *, ip: str = "") -> dict:
        if context.kind != "device" or not context.device_id:
            # Clear no-op: the master passphrase cannot revoke itself
            # through the device API (rotate token.txt on the server).
            return {
                "device": None,
                "auth_kind": "master",
                "revoked": False,
                "already_revoked": False,
                "message": ("La frase maestra no es un dispositivo; "
                            "no se ha revocado nada"),
            }
        result = self.revoke(context.device_id, ip=ip)
        result["auth_kind"] = "device"
        return result
