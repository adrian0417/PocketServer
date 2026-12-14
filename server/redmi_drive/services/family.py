"""Familia y permisos NestStore (1.31.0, fase 4 bloque C).

Modelo:
- Usuarios con rol admin/member, cuota lógica opcional y
  deshabilitado revocable. Adrian (``user-adrian``) es el admin
  sembrado en la migración v18; todo lo legacy es suyo y su
  experiencia (frase maestra y dispositivo emparejado) no cambia.
- Espacios personales (uno por usuario) y familiares (compartidos),
  con miembros y permiso view/upload/edit/admin.
- Permisos finos por carpeta/álbum/servicio (y archivo), con
  ``none`` como denegación explícita que gana a espacio/álbum.
- Invitaciones QR de un solo uso (solo SHA-256 en BD, caducidad,
  revocables): aceptar crea un token de dispositivo ligado al
  usuario. La frase maestra nunca se comparte con la familia.
- Cuota por usuario sobre bytes lógicos de sus archivos (vivos y
  papelera) comprobada antes de subir por la API familiar.
- Auditoría de cada mutación y de accesos familiares, sin secretos.

Aplicación real (no cosmética): ``authorize_request`` se ejecuta en
el dispatch para todo principal no-admin. Un miembro solo puede usar
la API acotada ``/api/family/*``, su propio dispositivo
(``/api/devices/me*``), la actualización de la app y el proxy de
servicios que tenga concedidos. Las rutas legacy de biblioteca
completa quedan denegadas (403) para miembros: sin esto, un token
``drive`` vería todo el catálogo de Adrian.

Acceso fuera de casa, límites honestos: sin abrir el router NO hay
magia. NestStore no tiene relay público (sería un servidor de
terceros con identidad y cifrado extremo a extremo: queda como
futuro opcional, no prometido). Las vías reales hoy son una VPN
propia —Tailscale del usuario o WireGuard propio— donde el túnel
cifra el HTTP de la LAN y la identidad sigue siendo el token de
dispositivo revocable por usuario. Nunca exponer el puerto HTTP a
internet.
"""
from __future__ import annotations

import hashlib
import hmac
import ipaddress
import os
import secrets
import shutil
import time
import urllib.parse
import uuid
from dataclasses import dataclass
from pathlib import Path

from ..auth import DEVICE_SCOPES, DEVICE_TOKEN_PREFIX, hash_device_token
from ..errors import (ConflictError, ForbiddenError, NotFoundError,
                      PayloadTooLargeError, RateLimitedError,
                      UnauthorizedError, ValidationError)
from ..http.serializers import file_to_dict
from ..validation import now_ts, safe_logical_name

ADMIN_USER_ID = "user-adrian"
FAMILY_SPACE_ID = "space-family"
PERMISSIONS = ("none", "view", "upload", "edit", "admin")
_RANK = {name: i for i, name in enumerate(PERMISSIONS)}
TARGET_TYPES = ("folder", "album", "service", "file", "space",
                "smart_album", "person", "playlist")
SERVICE_IDS = ("drive", "notas", "voz", "asistente", "sensores")
# IDs retirados del catálogo: se aceptan para no revocar concesiones
# familiares existentes de Música/Documentos (funciones de NestStore,
# ya no servicios separados).
LEGACY_SERVICE_IDS = ("musica", "documentos", "copias")
REMOTE_MODES = ("off", "tailscale", "wireguard", "relay")
MAX_INVITE_HOURS = 24 * 14
MAX_FAMILY_UPLOAD = 200 * 1024 * 1024


def permission_rank(permission: str | None) -> int:
    return _RANK.get(str(permission or "none"), 0)


def at_least(permission: str | None, needed: str) -> bool:
    return permission_rank(permission) >= permission_rank(needed)


def personal_space_id(user_id: str) -> str:
    return f"space-personal-{user_id.removeprefix('user-')}"


def parse_invite_qr(text: str) -> dict:
    """neststore://invite?url=..&code=.. (o código pelado)."""
    raw = str(text or "").strip()
    if not raw:
        raise ValidationError("Invitación vacía", code="invalid_invite")
    if raw.startswith(("neststore://", "redmidrive://")):
        parsed = urllib.parse.urlparse(raw)
        if parsed.netloc != "invite":
            raise ValidationError("Ese QR no es una invitación NestStore",
                                  code="invalid_invite")
        query = urllib.parse.parse_qs(parsed.query)
        code = (query.get("code") or [""])[0]
        url = (query.get("url") or [""])[0].rstrip("/")
        if not code:
            raise ValidationError("Invitación incompleta",
                                  code="invalid_invite")
        return {"code": code, "url": url}
    return {"code": raw, "url": ""}


def is_vpn_ip(ip: str) -> bool:
    """100.64.0.0/10 = CGNAT de Tailscale; no prueba identidad, solo
    etiqueta el origen en auditoría/estado."""
    try:
        return ipaddress.ip_address(ip or "") in ipaddress.ip_network(
            "100.64.0.0/10")
    except ValueError:
        return False


def detect_remote_tools() -> dict:
    """Detección honesta: interfaz o binario presentes, o no consta.
    En Termux sin root la interfaz VPN de Android puede no ser
    visible: ``not_detected`` no significa «no funciona»."""
    interfaces = []
    try:
        interfaces = sorted(os.listdir("/sys/class/net"))
    except OSError:
        interfaces = []
    tailscale_iface = any(i.startswith("tailscale") for i in interfaces)
    wg_iface = any(i.startswith("wg") for i in interfaces)
    return {
        "tailscale": {
            "interface_detected": tailscale_iface,
            "binary_detected": bool(shutil.which("tailscale")),
        },
        "wireguard": {
            "interface_detected": wg_iface,
            "binary_detected": bool(shutil.which("wg")),
        },
        "interfaces_visible": bool(interfaces),
    }


@dataclass(frozen=True)
class Principal:
    user_id: str
    name: str
    role: str
    device_id: str | None = None
    auth_kind: str = "device"

    @property
    def is_admin(self) -> bool:
        return self.role == "admin"

    def to_dict(self) -> dict:
        return {"user_id": self.user_id, "name": self.name,
                "role": self.role, "is_admin": self.is_admin,
                "device_id": self.device_id,
                "auth_kind": self.auth_kind}


class FamilyService:
    def __init__(self, config, db, *, uploads=None, audit=None,
                 clock=time.time):
        self.config = config
        self.db = db
        self.uploads = uploads
        self.audit = audit
        self.clock = clock
        self._invite_failures: dict[str, list[float]] = {}

    def _now(self) -> int:
        return int(self.clock())

    # -- auditoría -----------------------------------------------------
    def _audit(self, conn, event, *, principal=None, ip="",
               detail=None, device_id=None, user_id=None):
        try:
            conn.execute(
                """INSERT INTO audit_log
                   (event,device_id,ip,detail,created_at,user_id)
                   VALUES(?,?,?,?,?,?)""",
                (event,
                 device_id or (principal.device_id if principal else None),
                 ip or None, detail, self._now(),
                 user_id or (principal.user_id if principal else None)))
        except Exception:
            pass  # auditar nunca rompe la operación

    # -- principal -------------------------------------------------------
    def resolve_principal(self, auth) -> Principal:
        """Frase maestra = Adrian. Dispositivo = su usuario ligado;
        dispositivo legacy sin usuario = Adrian (compatibilidad)."""
        if auth is None or getattr(auth, "kind", "") == "master":
            with self.db.connect() as conn:
                row = conn.execute(
                    "SELECT * FROM users WHERE id=?",
                    (ADMIN_USER_ID,)).fetchone()
            name = row["name"] if row else "Adrian"
            return Principal(ADMIN_USER_ID, name, "admin",
                             auth_kind="master")
        with self.db.connect() as conn:
            device = conn.execute(
                "SELECT * FROM devices WHERE id=?",
                (auth.device_id,)).fetchone()
            user_id = None
            if device is not None:
                try:
                    user_id = device["user_id"]
                except (KeyError, IndexError):
                    user_id = None
            user_id = user_id or ADMIN_USER_ID
            user = conn.execute("SELECT * FROM users WHERE id=?",
                                (user_id,)).fetchone()
        if user is None:
            raise ForbiddenError("Usuario no encontrado",
                                 code="user_not_found")
        if user["disabled_at"] is not None:
            raise ForbiddenError(
                "Usuario deshabilitado por el administrador",
                code="user_disabled")
        return Principal(user["id"], user["name"], user["role"],
                         device_id=auth.device_id)

    def authorize_request(self, principal: Principal, method: str,
                          path: str) -> None:
        """Puerta central para no-admin (ver docstring del módulo)."""
        if principal.is_admin:
            return
        clean = "/" + path.strip("/")
        allowed_exact = {
            "/api/devices/me", "/api/devices/me/revoke",
            "/api/app-update", "/api/app-update/download",
        }
        if clean in allowed_exact:
            return
        if clean.startswith(("/api/family/", "/api/v1/family/")) \
                or clean in ("/api/family", "/api/v1/family"):
            return
        if clean.startswith("/svc/"):
            service_id = clean.split("/")[2] if len(
                clean.split("/")) > 2 else ""
            needed = "view" if method.upper() in ("GET", "HEAD") \
                else "edit"
            if at_least(self.service_permission(principal.user_id,
                                                service_id), needed):
                return
            raise ForbiddenError(
                "Sin permiso para este servicio",
                code="service_forbidden", service_id=service_id)
        raise ForbiddenError(
            "Tu usuario usa la API familiar acotada "
            "(/api/family); la biblioteca completa es del admin",
            code="family_scope_required")

    # -- permisos --------------------------------------------------------
    def _explicit(self, conn, user_id, target_type, target_id):
        row = conn.execute(
            """SELECT permission FROM permissions WHERE user_id=?
               AND target_type=? AND target_id=?""",
            (user_id, target_type, target_id)).fetchone()
        return row["permission"] if row else None

    def service_permission(self, user_id: str, service_id: str) -> str:
        if service_id not in SERVICE_IDS + LEGACY_SERVICE_IDS:
            return "none"
        with self.db.connect() as conn:
            user = conn.execute("SELECT role FROM users WHERE id=?",
                                (user_id,)).fetchone()
            if user and user["role"] == "admin":
                return "admin"
            explicit = self._explicit(conn, user_id, "service",
                                      service_id)
            if explicit is not None:
                return explicit
            # Drive familiar es la base de todo miembro; el resto de
            # servicios exige concesión explícita del admin.
            return "edit" if service_id == "drive" else "none"

    def _folder_ancestors(self, conn, folder_id):
        chain, seen, current = [], set(), folder_id
        while current and current not in seen and len(chain) < 64:
            seen.add(current)
            chain.append(current)
            row = conn.execute(
                "SELECT parent_id FROM folders WHERE id=?",
                (current,)).fetchone()
            current = row["parent_id"] if row else None
        return chain

    def file_permission(self, conn, principal: Principal,
                        file_row) -> str:
        """Permiso efectivo sobre un archivo: denegación explícita
        gana; luego dueño, espacio, carpeta (ancestros) y álbum."""
        if principal.is_admin:
            return "admin"
        user_id = principal.user_id
        explicit = self._explicit(conn, user_id, "file", file_row["id"])
        if explicit == "none":
            return "none"
        best = explicit or "none"
        try:
            owner = file_row["owner_user_id"]
            space_id = file_row["space_id"]
        except (KeyError, IndexError):
            owner, space_id = ADMIN_USER_ID, None
        if owner == user_id:
            best = "edit" if permission_rank(best) < 3 else best
        if space_id:
            row = conn.execute(
                """SELECT permission FROM space_members
                   WHERE space_id=? AND user_id=?""",
                (space_id, user_id)).fetchone()
            if row and permission_rank(row["permission"]) > \
                    permission_rank(best):
                best = row["permission"]
            space_explicit = self._explicit(conn, user_id, "space",
                                            space_id)
            if space_explicit == "none":
                return "none"
        folder_id = file_row["folder_id"]
        if folder_id:
            for ancestor in self._folder_ancestors(conn, folder_id):
                grant = self._explicit(conn, user_id, "folder",
                                       ancestor)
                if grant == "none":
                    return "none"
                if grant and permission_rank(grant) > \
                        permission_rank(best):
                    best = grant
        for album in conn.execute(
                """SELECT album_id FROM album_files WHERE file_id=?""",
                (file_row["id"],)).fetchall():
            grant = self._explicit(conn, user_id, "album",
                                   album["album_id"])
            if grant == "none":
                continue  # deniega ese álbum, no el archivo entero
            if grant and permission_rank(grant) > permission_rank(best):
                best = grant
        return best

    def _require_admin(self, principal: Principal) -> None:
        if not principal.is_admin:
            raise ForbiddenError("Solo el administrador",
                                 code="admin_required")

    # -- serializadores --------------------------------------------------
    def _usage(self, conn, user_id: str) -> dict:
        row = conn.execute(
            """SELECT COUNT(*) AS n, COALESCE(SUM(size),0) AS bytes
               FROM files WHERE owner_user_id=?""",
            (user_id,)).fetchone()
        live = conn.execute(
            """SELECT COUNT(*) AS n FROM files
               WHERE owner_user_id=? AND deleted_at IS NULL""",
            (user_id,)).fetchone()
        return {"files": live["n"], "used_bytes": row["bytes"],
                "files_including_trash": row["n"]}

    def _user_dict(self, conn, row) -> dict:
        usage = self._usage(conn, row["id"])
        devices = conn.execute(
            """SELECT id,name,created_at,last_used_at,revoked_at
               FROM devices WHERE user_id=? ORDER BY created_at""",
            (row["id"],)).fetchall()
        quota = row["quota_bytes"]
        return {
            "id": row["id"], "name": row["name"], "role": row["role"],
            "quota_bytes": quota,
            "quota_used_bytes": usage["used_bytes"],
            "quota_remaining_bytes": (
                max(0, quota - usage["used_bytes"])
                if quota is not None else None),
            "files": usage["files"],
            "disabled": row["disabled_at"] is not None,
            "disabled_at": row["disabled_at"],
            "personal_space_id": personal_space_id(row["id"]),
            "devices": [dict(d) for d in devices],
            "active_devices": sum(
                1 for d in devices if d["revoked_at"] is None),
            "created_at": row["created_at"],
        }

    def _spaces_for(self, conn, principal: Principal) -> list[dict]:
        if principal.is_admin:
            rows = conn.execute(
                "SELECT * FROM spaces ORDER BY kind DESC, name").fetchall()
        else:
            rows = conn.execute(
                """SELECT s.* FROM spaces s JOIN space_members m
                   ON m.space_id=s.id WHERE m.user_id=?
                   ORDER BY s.kind DESC, s.name""",
                (principal.user_id,)).fetchall()
        result = []
        for row in rows:
            members = conn.execute(
                """SELECT m.user_id,u.name,m.permission
                   FROM space_members m JOIN users u ON u.id=m.user_id
                   WHERE m.space_id=? ORDER BY u.name""",
                (row["id"],)).fetchall()
            counts = conn.execute(
                """SELECT COUNT(*) AS n, COALESCE(SUM(size),0) AS bytes
                   FROM files WHERE space_id=? AND deleted_at IS NULL""",
                (row["id"],)).fetchone()
            mine = next((m["permission"] for m in members
                         if m["user_id"] == principal.user_id), None)
            result.append({
                "id": row["id"], "kind": row["kind"], "name": row["name"],
                "owner_user_id": row["owner_user_id"],
                "my_permission": "admin" if principal.is_admin else mine,
                "members": [dict(m) for m in members],
                "files": counts["n"], "bytes": counts["bytes"],
            })
        return result

    def _permissions_for(self, conn, user_id: str) -> list[dict]:
        rows = conn.execute(
            """SELECT target_type,target_id,permission,updated_at
               FROM permissions WHERE user_id=?
               ORDER BY target_type,target_id""", (user_id,)).fetchall()
        return [dict(r) for r in rows]

    def _services_for(self, principal: Principal) -> list[dict]:
        return [{"id": sid,
                 "permission": self.service_permission(
                     principal.user_id, sid)}
                for sid in SERVICE_IDS]

    # -- vistas ------------------------------------------------------------
    def me(self, principal: Principal, *, ip: str = "") -> dict:
        with self.db.connect() as conn:
            user = conn.execute("SELECT * FROM users WHERE id=?",
                                (principal.user_id,)).fetchone()
            payload = {
                "principal": principal.to_dict(),
                "user": self._user_dict(conn, user) if user else None,
                "spaces": self._spaces_for(conn, principal),
                "permissions": self._permissions_for(
                    conn, principal.user_id),
                "services": self._services_for(principal),
                "remote": self.remote_status(),
                "via_vpn_ip": is_vpn_ip(ip),
            }
        return payload

    def overview(self, principal: Principal, *, ip: str = "") -> dict:
        base = self.me(principal, ip=ip)
        if not principal.is_admin:
            return {**base, "admin": False}
        with self.db.connect() as conn:
            users = [self._user_dict(conn, r) for r in conn.execute(
                "SELECT * FROM users ORDER BY role DESC, name").fetchall()]
            invitations = [dict(r) for r in conn.execute(
                """SELECT i.id,i.user_id,u.name AS user_name,
                          i.expires_at,i.used_at,i.revoked_at,
                          i.created_at
                   FROM invitations i JOIN users u ON u.id=i.user_id
                   ORDER BY i.created_at DESC LIMIT 50""").fetchall()]
            folders = [dict(r) for r in conn.execute(
                """SELECT id,path AS name FROM folders
                   WHERE deleted_at IS NULL ORDER BY path LIMIT 500"""
            ).fetchall()]
            albums = [dict(r) for r in conn.execute(
                "SELECT id,name,space_id FROM albums ORDER BY name "
                "LIMIT 500").fetchall()]
            audit = self._audit_rows(conn, limit=50)
        return {**base, "admin": True, "users": users,
                "invitations": invitations, "audit": audit,
                "catalog": {"folders": folders, "albums": albums,
                            "services": list(SERVICE_IDS)}}

    def _audit_rows(self, conn, *, limit: int = 100) -> list[dict]:
        rows = conn.execute(
            """SELECT id,event,device_id,user_id,ip,detail,created_at
               FROM audit_log WHERE event LIKE 'family_%'
                  OR event LIKE 'auth_%' OR event LIKE 'device_%'
               ORDER BY id DESC LIMIT ?""", (limit,)).fetchall()
        return [dict(r) for r in rows]

    def audit_list(self, principal: Principal, query=None) -> dict:
        self._require_admin(principal)
        limit = 100
        try:
            limit = max(1, min(500, int(
                (query or {}).get("limit", ["100"])[0])))
        except (TypeError, ValueError):
            pass
        with self.db.connect() as conn:
            return {"audit": self._audit_rows(conn, limit=limit)}

    # -- usuarios ----------------------------------------------------------
    @staticmethod
    def _clean_name(value, *, what="Nombre") -> str:
        name = "".join(ch for ch in str(value or "").strip()
                       if ch >= " " and ch != "\x7f").strip()
        if not name or len(name) > 80:
            raise ValidationError(f"{what} no válido (1-80 caracteres)",
                                  code="invalid_name")
        return name

    @staticmethod
    def _clean_quota(value):
        if value is None or value == "":
            return None
        if isinstance(value, bool):
            raise ValidationError("quota_bytes no válido",
                                  code="invalid_quota")
        try:
            quota = int(value)
        except (TypeError, ValueError):
            raise ValidationError("quota_bytes no válido",
                                  code="invalid_quota")
        if quota < 0:
            raise ValidationError("quota_bytes no válido",
                                  code="invalid_quota")
        return quota or None

    def create_user(self, principal, payload, *, ip="") -> dict:
        self._require_admin(principal)
        name = self._clean_name(payload.get("name"))
        role = str(payload.get("role") or "member")
        if role not in ("member", "admin"):
            raise ValidationError("role debe ser member|admin",
                                  code="invalid_role")
        quota = self._clean_quota(payload.get("quota_bytes"))
        user_id = "user-" + uuid.uuid4().hex[:16]
        ts = self._now()
        with self.db.connect() as conn:
            conn.execute(
                """INSERT INTO users(id,name,role,quota_bytes,
                   disabled_at,created_at,updated_at)
                   VALUES(?,?,?,?,NULL,?,?)""",
                (user_id, name, role, quota, ts, ts))
            space_id = personal_space_id(user_id)
            conn.execute(
                """INSERT INTO spaces(id,kind,owner_user_id,name,
                   created_at,updated_at) VALUES(?,'personal',?,?,?,?)""",
                (space_id, user_id, f"Personal de {name}", ts, ts))
            conn.execute(
                """INSERT INTO space_members(space_id,user_id,
                   permission,created_at,updated_at)
                   VALUES(?,?,'admin',?,?)""", (space_id, user_id, ts, ts))
            self._audit(conn, "family_user_create", principal=principal,
                        ip=ip, detail=f"user={user_id} role={role}")
            row = conn.execute("SELECT * FROM users WHERE id=?",
                               (user_id,)).fetchone()
            return {"user": self._user_dict(conn, row)}

    def update_user(self, principal, user_id, payload, *, ip="") -> dict:
        self._require_admin(principal)
        with self.db.connect() as conn:
            row = conn.execute("SELECT * FROM users WHERE id=?",
                               (user_id,)).fetchone()
            if row is None:
                raise NotFoundError("Usuario no encontrado",
                                    code="user_not_found")
            updates, params = [], []
            if "name" in payload:
                updates.append("name=?")
                params.append(self._clean_name(payload["name"]))
            if "quota_bytes" in payload:
                updates.append("quota_bytes=?")
                params.append(self._clean_quota(payload["quota_bytes"]))
            if "role" in payload:
                role = str(payload["role"])
                if role not in ("member", "admin"):
                    raise ValidationError("role debe ser member|admin",
                                          code="invalid_role")
                if user_id == ADMIN_USER_ID and role != "admin":
                    raise ConflictError(
                        "Adrian es el administrador raíz; no se degrada",
                        code="root_admin_protected")
                updates.append("role=?")
                params.append(role)
            if "disabled" in payload:
                disabled = bool(payload["disabled"])
                if disabled and user_id == ADMIN_USER_ID:
                    raise ConflictError(
                        "El administrador raíz no se puede deshabilitar",
                        code="root_admin_protected")
                updates.append("disabled_at=?")
                params.append(self._now() if disabled else None)
            if not updates:
                raise ValidationError("Nada que actualizar",
                                      code="empty_update")
            updates.append("updated_at=?")
            params.extend([self._now(), user_id])
            conn.execute(
                f"UPDATE users SET {','.join(updates)} WHERE id=?",
                params)
            self._audit(conn, "family_user_update", principal=principal,
                        ip=ip,
                        detail=f"user={user_id} fields="
                               + ",".join(sorted(payload.keys())))
            row = conn.execute("SELECT * FROM users WHERE id=?",
                               (user_id,)).fetchone()
            return {"user": self._user_dict(conn, row)}

    def revoke_user_devices(self, principal, user_id, *, ip="") -> dict:
        self._require_admin(principal)
        if user_id == ADMIN_USER_ID and principal.auth_kind != "master":
            raise ConflictError(
                "Revocar los dispositivos de Adrian exige la frase "
                "maestra", code="root_admin_protected")
        with self.db.connect() as conn:
            if conn.execute("SELECT 1 FROM users WHERE id=?",
                            (user_id,)).fetchone() is None:
                raise NotFoundError("Usuario no encontrado",
                                    code="user_not_found")
            cursor = conn.execute(
                """UPDATE devices SET revoked_at=? WHERE user_id=?
                   AND revoked_at IS NULL""", (self._now(), user_id))
            self._audit(conn, "family_devices_revoke",
                        principal=principal, ip=ip,
                        detail=f"user={user_id} n={cursor.rowcount}")
            return {"revoked_devices": cursor.rowcount,
                    "user_id": user_id}

    # -- espacios y permisos ---------------------------------------------
    def create_space(self, principal, payload, *, ip="") -> dict:
        self._require_admin(principal)
        name = self._clean_name(payload.get("name"), what="Espacio")
        space_id = "space-" + uuid.uuid4().hex[:16]
        ts = self._now()
        with self.db.connect() as conn:
            conn.execute(
                """INSERT INTO spaces(id,kind,owner_user_id,name,
                   created_at,updated_at) VALUES(?,'family',?,?,?,?)""",
                (space_id, principal.user_id, name, ts, ts))
            conn.execute(
                """INSERT INTO space_members(space_id,user_id,
                   permission,created_at,updated_at)
                   VALUES(?,?,'admin',?,?)""",
                (space_id, principal.user_id, ts, ts))
            self._audit(conn, "family_space_create",
                        principal=principal, ip=ip,
                        detail=f"space={space_id}")
        return {"space_id": space_id, "name": name, "kind": "family"}

    def set_space_member(self, principal, space_id, payload, *,
                         ip="") -> dict:
        self._require_admin(principal)
        user_id = str(payload.get("user_id") or "")
        permission = str(payload.get("permission") or "view")
        if permission not in PERMISSIONS:
            raise ValidationError("permission no válido",
                                  code="invalid_permission")
        ts = self._now()
        with self.db.connect() as conn:
            if conn.execute("SELECT 1 FROM spaces WHERE id=?",
                            (space_id,)).fetchone() is None:
                raise NotFoundError("Espacio no encontrado",
                                    code="space_not_found")
            if conn.execute("SELECT 1 FROM users WHERE id=?",
                            (user_id,)).fetchone() is None:
                raise NotFoundError("Usuario no encontrado",
                                    code="user_not_found")
            if permission == "none":
                conn.execute(
                    """DELETE FROM space_members WHERE space_id=?
                       AND user_id=?""", (space_id, user_id))
            else:
                conn.execute(
                    """INSERT INTO space_members(space_id,user_id,
                       permission,created_at,updated_at)
                       VALUES(?,?,?,?,?)
                       ON CONFLICT(space_id,user_id) DO UPDATE SET
                       permission=excluded.permission,
                       updated_at=excluded.updated_at""",
                    (space_id, user_id, permission, ts, ts))
            self._audit(conn, "family_space_member",
                        principal=principal, ip=ip,
                        detail=f"space={space_id} user={user_id} "
                               f"perm={permission}")
        return {"space_id": space_id, "user_id": user_id,
                "permission": permission}

    def set_permission(self, principal, payload, *, ip="") -> dict:
        self._require_admin(principal)
        user_id = str(payload.get("user_id") or "")
        target_type = str(payload.get("target_type") or "")
        target_id = str(payload.get("target_id") or "")
        permission = str(payload.get("permission") or "view")
        if target_type not in TARGET_TYPES or not target_id:
            raise ValidationError(
                "target_type debe ser folder|album|service|file|space|"
                "smart_album|person|playlist",
                code="invalid_target")
        if permission not in PERMISSIONS:
            raise ValidationError("permission no válido",
                                  code="invalid_permission")
        ts = self._now()
        with self.db.connect() as conn:
            if conn.execute("SELECT 1 FROM users WHERE id=?",
                            (user_id,)).fetchone() is None:
                raise NotFoundError("Usuario no encontrado",
                                    code="user_not_found")
            table = {"folder": "folders", "album": "albums",
                     "file": "files", "space": "spaces",
                     "smart_album": "smart_albums",
                     "person": "people",
                     "playlist": "music_playlists"}.get(target_type)
            if target_type == "service":
                if target_id not in SERVICE_IDS + LEGACY_SERVICE_IDS:
                    raise NotFoundError("Servicio no encontrado",
                                        code="service_not_found")
            elif conn.execute(
                    f"SELECT 1 FROM {table} WHERE id=?",
                    (target_id,)).fetchone() is None:
                raise NotFoundError("Objetivo no encontrado",
                                    code="target_not_found")
            conn.execute(
                """INSERT INTO permissions(user_id,target_type,
                   target_id,permission,created_at,updated_at)
                   VALUES(?,?,?,?,?,?)
                   ON CONFLICT(user_id,target_type,target_id)
                   DO UPDATE SET permission=excluded.permission,
                   updated_at=excluded.updated_at""",
                (user_id, target_type, target_id, permission, ts, ts))
            self._audit(conn, "family_permission_set",
                        principal=principal, ip=ip,
                        detail=f"user={user_id} {target_type}="
                               f"{target_id} perm={permission}")
        return {"user_id": user_id, "target_type": target_type,
                "target_id": target_id, "permission": permission}

    def shared_album(self, principal, payload, *, ip="") -> dict:
        """Álbum compartido familiar: álbum en el espacio Familia +
        permiso de álbum (y membresía del espacio) para los usuarios
        indicados. Reusar el nombre reusa el álbum, sin duplicar."""
        self._require_admin(principal)
        name = self._clean_name(payload.get("name"), what="Álbum")
        permission = str(payload.get("permission") or "edit")
        if permission not in ("view", "upload", "edit", "admin"):
            raise ValidationError("permission no válido",
                                  code="invalid_permission")
        user_ids = [str(u) for u in (payload.get("user_ids") or [])]
        ts = self._now()
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM albums WHERE lower(name)=lower(?)",
                (name,)).fetchone()
            created = row is None
            if created:
                album_id = str(uuid.uuid4())
                conn.execute(
                    """INSERT INTO albums(id,name,created_at,updated_at,
                       template,description,accent,cover_mode,
                       chosen_cover_file_id,sort_order,owner_user_id,
                       space_id)
                       VALUES(?,?,?,?,'familia','','default','auto',
                              NULL,'reverse_chronological',?,?)""",
                    (album_id, name, ts, ts, principal.user_id,
                     FAMILY_SPACE_ID))
            else:
                album_id = row["id"]
                conn.execute(
                    """UPDATE albums SET space_id=?, updated_at=?
                       WHERE id=?""", (FAMILY_SPACE_ID, ts, album_id))
            granted = []
            for user_id in user_ids:
                if conn.execute("SELECT 1 FROM users WHERE id=?",
                                (user_id,)).fetchone() is None:
                    continue
                conn.execute(
                    """INSERT INTO permissions(user_id,target_type,
                       target_id,permission,created_at,updated_at)
                       VALUES(?,'album',?,?,?,?)
                       ON CONFLICT(user_id,target_type,target_id)
                       DO UPDATE SET permission=excluded.permission,
                       updated_at=excluded.updated_at""",
                    (user_id, album_id, permission, ts, ts))
                conn.execute(
                    """INSERT OR IGNORE INTO space_members
                       (space_id,user_id,permission,created_at,updated_at)
                       VALUES(?,?,'view',?,?)""",
                    (FAMILY_SPACE_ID, user_id, ts, ts))
                granted.append(user_id)
            self._audit(conn, "family_shared_album",
                        principal=principal, ip=ip,
                        detail=f"album={album_id} created={created} "
                               f"users={len(granted)} perm={permission}")
        return {"album_id": album_id, "name": name, "created": created,
                "space_id": FAMILY_SPACE_ID, "permission": permission,
                "user_ids": granted}

    # -- invitaciones ------------------------------------------------------
    def create_invitation(self, principal, payload, *, ip="",
                          host_hint="") -> dict:
        self._require_admin(principal)
        user_id = str(payload.get("user_id") or "")
        try:
            hours = float(payload.get("ttl_hours") or 72)
        except (TypeError, ValueError):
            raise ValidationError("ttl_hours no válido",
                                  code="invalid_ttl")
        hours = max(0.25, min(MAX_INVITE_HOURS, hours))
        code = secrets.token_urlsafe(32)
        invite_id = uuid.uuid4().hex[:16]
        ts = self._now()
        expires = ts + int(hours * 3600)
        with self.db.connect() as conn:
            user = conn.execute("SELECT * FROM users WHERE id=?",
                                (user_id,)).fetchone()
            if user is None:
                raise NotFoundError("Usuario no encontrado",
                                    code="user_not_found")
            if user["disabled_at"] is not None:
                raise ConflictError("Usuario deshabilitado",
                                    code="user_disabled")
            conn.execute(
                """INSERT INTO invitations(id,code_hash,user_id,
                   created_by_user_id,expires_at,used_at,
                   used_device_id,revoked_at,created_at)
                   VALUES(?,?,?,?,?,NULL,NULL,NULL,?)""",
                (invite_id,
                 hashlib.sha256(code.encode()).hexdigest(), user_id,
                 principal.user_id, expires, ts))
            self._audit(conn, "family_invite_create",
                        principal=principal, ip=ip,
                        detail=f"invite={invite_id} user={user_id}")
        base = self._base_url(host_hint)
        qr_text = "neststore://invite?" + urllib.parse.urlencode(
            {"url": base, "code": code})
        return {"invitation": {"id": invite_id, "user_id": user_id,
                               "user_name": user["name"],
                               "expires_at": expires},
                "code": code, "qr_text": qr_text,
                "note": "Un solo uso; se muestra una vez. No contiene "
                        "la frase maestra."}

    def revoke_invitation(self, principal, invite_id, *, ip="") -> dict:
        self._require_admin(principal)
        with self.db.connect() as conn:
            cursor = conn.execute(
                """UPDATE invitations SET revoked_at=? WHERE id=?
                   AND revoked_at IS NULL AND used_at IS NULL""",
                (self._now(), invite_id))
            if cursor.rowcount == 0 and conn.execute(
                    "SELECT 1 FROM invitations WHERE id=?",
                    (invite_id,)).fetchone() is None:
                raise NotFoundError("Invitación no encontrada",
                                    code="invite_not_found")
            self._audit(conn, "family_invite_revoke",
                        principal=principal, ip=ip,
                        detail=f"invite={invite_id}")
        return {"revoked": True, "id": invite_id}

    def accept_invitation(self, payload, *, ip="") -> dict:
        """Pública pero con código de un solo uso: crea el token de
        dispositivo del usuario invitado. Rate-limit por IP."""
        now = self.clock()
        failures = [t for t in self._invite_failures.get(ip, [])
                    if t > now - 600]
        if len(failures) >= 10:
            raise RateLimitedError(
                "Demasiados intentos de invitación", retry_after=600)
        parsed = parse_invite_qr(payload.get("qr_text")
                                 or payload.get("code") or "")
        code_hash = hashlib.sha256(parsed["code"].encode()).hexdigest()
        device_name = self._clean_name(
            payload.get("device_name") or "Móvil familiar",
            what="Dispositivo")
        ts = self._now()
        with self.db.connect() as conn:
            invite = conn.execute(
                "SELECT * FROM invitations WHERE code_hash=?",
                (code_hash,)).fetchone()
            ok = invite is not None and hmac.compare_digest(
                invite["code_hash"], code_hash) \
                and invite["used_at"] is None \
                and invite["revoked_at"] is None \
                and invite["expires_at"] >= ts
            user = None
            if ok:
                user = conn.execute("SELECT * FROM users WHERE id=?",
                                    (invite["user_id"],)).fetchone()
                ok = user is not None and user["disabled_at"] is None
            if not ok:
                failures.append(now)
                self._invite_failures[ip] = failures
                self._audit(conn, "family_invite_failed", ip=ip,
                            detail="invalid_or_expired")
                raise UnauthorizedError(
                    "Invitación no válida, caducada o ya usada",
                    code="invite_invalid")
            device_id = str(uuid.uuid4())
            secret = secrets.token_urlsafe(32)
            token = f"{DEVICE_TOKEN_PREFIX}.{device_id}.{secret}"
            conn.execute(
                """INSERT INTO devices(id,name,token_hash,scopes,
                   created_at,last_used_at,revoked_at,user_id)
                   VALUES(?,?,?,?,?,NULL,NULL,?)""",
                (device_id, device_name, hash_device_token(token),
                 " ".join(sorted(DEVICE_SCOPES)), ts, user["id"]))
            cursor = conn.execute(
                """UPDATE invitations SET used_at=?, used_device_id=?
                   WHERE id=? AND used_at IS NULL""",
                (ts, device_id, invite["id"]))
            if cursor.rowcount != 1:  # carrera: otro aceptó antes
                conn.execute("DELETE FROM devices WHERE id=?",
                             (device_id,))
                raise ConflictError("Invitación ya usada",
                                    code="invite_used")
            self._audit(conn, "family_invite_accept", ip=ip,
                        device_id=device_id, user_id=user["id"],
                        detail=f"invite={invite['id']}")
        return {"token": token, "token_type": "Bearer",
                "device_id": device_id,
                "user": {"id": user["id"], "name": user["name"],
                         "role": user["role"]},
                "personal_space_id": personal_space_id(user["id"])}

    def _base_url(self, host_hint: str = "") -> str:
        host = str(host_hint or "").strip()
        if host and "://" not in host:
            return f"http://{host}"
        if host:
            return host.rstrip("/")
        return f"http://127.0.0.1:{self.config.port}"

    # -- archivos familiares ---------------------------------------------
    def list_files(self, principal, query=None, *, ip="") -> dict:
        query = query or {}
        space_id = (query.get("space_id") or [None])[0]
        album_id = (query.get("album_id") or [None])[0]
        folder_id = (query.get("folder_id") or [None])[0]
        try:
            limit = max(1, min(500, int(
                (query.get("limit") or ["200"])[0])))
        except (TypeError, ValueError):
            limit = 200
        with self.db.connect() as conn:
            if album_id:
                rows = conn.execute(
                    """SELECT f.* FROM files f JOIN album_files af
                       ON af.file_id=f.id WHERE af.album_id=?
                       AND f.deleted_at IS NULL
                       ORDER BY COALESCE(f.taken_at,f.created_at) DESC
                       LIMIT 2000""", (album_id,)).fetchall()
            elif folder_id:
                rows = conn.execute(
                    """SELECT * FROM files WHERE folder_id=?
                       AND deleted_at IS NULL
                       ORDER BY COALESCE(taken_at,created_at) DESC
                       LIMIT 2000""", (folder_id,)).fetchall()
            elif space_id:
                rows = conn.execute(
                    """SELECT * FROM files WHERE space_id=?
                       AND deleted_at IS NULL
                       ORDER BY COALESCE(taken_at,created_at) DESC
                       LIMIT 2000""", (space_id,)).fetchall()
            else:
                rows = conn.execute(
                    """SELECT * FROM files WHERE deleted_at IS NULL
                       ORDER BY COALESCE(taken_at,created_at) DESC
                       LIMIT 2000""").fetchall()
            visible = []
            for row in rows:
                permission = self.file_permission(conn, principal, row)
                if at_least(permission, "view"):
                    item = file_to_dict(row)
                    item["owner_user_id"] = row["owner_user_id"]
                    item["space_id"] = row["space_id"]
                    item["my_permission"] = permission
                    visible.append(item)
                    if len(visible) >= limit:
                        break
        return {"files": visible, "count": len(visible)}

    def get_file(self, principal, file_id, *, needed="view") -> dict:
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM files WHERE id=? AND deleted_at IS NULL",
                (file_id,)).fetchone()
            if row is None or not at_least(
                    self.file_permission(conn, principal, row), needed):
                # 404, no 403: no filtrar existencia de lo ajeno.
                raise NotFoundError("Archivo no encontrado",
                                    code="file_not_found")
            item = file_to_dict(row)
            item["owner_user_id"] = row["owner_user_id"]
            item["space_id"] = row["space_id"]
            item["my_permission"] = self.file_permission(
                conn, principal, row)
            return {"file": item}

    def check_file_access(self, principal, file_id, *,
                          needed="view", ip="") -> None:
        self.get_file(principal, file_id, needed=needed)
        with self.db.connect() as conn:
            self._audit(conn, "family_file_access", principal=principal,
                        ip=ip, detail=f"file={file_id} need={needed}")

    def upload(self, principal, query, body: bytes, *,
               content_type="", ip="") -> dict:
        """Subida familiar acotada (raw, máx. 200 MiB): destino
        espacio/carpeta/álbum con permiso upload+, cuota del usuario
        comprobada antes y propiedad asignada al completar."""
        if len(body) > MAX_FAMILY_UPLOAD:
            raise PayloadTooLargeError(
                "Subida familiar máx. 200 MiB por archivo; para "
                "vídeos grandes usa la subida reanudable del admin",
                code="family_upload_too_large")
        if self.uploads is None:
            raise ForbiddenError("Subidas no disponibles")
        query = query or {}
        space_id = (query.get("space_id") or [None])[0] \
            or personal_space_id(principal.user_id)
        folder_id = (query.get("folder_id") or [None])[0]
        album_id = (query.get("album_id") or [None])[0]
        name = safe_logical_name((query.get("name") or ["archivo"])[0])
        with self.db.connect() as conn:
            user = conn.execute("SELECT * FROM users WHERE id=?",
                                (principal.user_id,)).fetchone()
            quota = user["quota_bytes"] if user else None
            used = self._usage(conn, principal.user_id)["used_bytes"]
            if quota is not None and used + len(body) > quota:
                raise PayloadTooLargeError(
                    "Cuota de usuario superada",
                    code="user_quota_exceeded", quota_bytes=quota,
                    used_bytes=used, required_bytes=len(body))
            if not principal.is_admin:
                allowed = False
                member = conn.execute(
                    """SELECT permission FROM space_members
                       WHERE space_id=? AND user_id=?""",
                    (space_id, principal.user_id)).fetchone()
                if member and at_least(member["permission"], "upload"):
                    allowed = True
                if folder_id:
                    for ancestor in self._folder_ancestors(conn,
                                                           folder_id):
                        if at_least(self._explicit(
                                conn, principal.user_id, "folder",
                                ancestor), "upload"):
                            allowed = True
                if album_id and at_least(self._explicit(
                        conn, principal.user_id, "album", album_id),
                        "upload"):
                    allowed = True
                if self._explicit(conn, principal.user_id, "space",
                                  space_id) == "none":
                    allowed = False
                if not allowed:
                    raise ForbiddenError(
                        "Sin permiso de subida en ese destino",
                        code="upload_forbidden")
            if album_id and conn.execute(
                    "SELECT 1 FROM albums WHERE id=?",
                    (album_id,)).fetchone() is None:
                raise NotFoundError("Álbum no encontrado",
                                    code="album_not_found")
        sha = hashlib.sha256(body).hexdigest()
        payload = {"name": name, "size": len(body), "sha256": sha,
                   "mime": content_type or None, "source": "manual"}
        if folder_id:
            payload["folder_id"] = folder_id
        auth = type("A", (), {"device_id": principal.device_id})()
        created, _ = self.uploads.create_upload(payload, auth=auth)
        if created.get("deduplicated"):
            file = created["file"]
        else:
            upload_id = created["upload_id"]
            if body:
                self.uploads.append_chunk(upload_id, 0, body)
            done, _ = self.uploads.complete_upload(upload_id, auth=auth)
            file = done.get("file") or done
        with self.db.connect() as conn:
            conn.execute(
                """UPDATE files SET owner_user_id=?, space_id=?
                   WHERE id=?""",
                (principal.user_id, space_id, file["id"]))
            if album_id:
                conn.execute(
                    """INSERT OR IGNORE INTO album_files
                       (album_id,file_id,added_at,position)
                       VALUES(?,?,?,(SELECT COALESCE(MAX(position),-1)+1
                         FROM album_files WHERE album_id=?))""",
                    (album_id, file["id"], self._now(), album_id))
            self._audit(conn, "family_upload", principal=principal,
                        ip=ip,
                        detail=f"file={file['id']} space={space_id} "
                               f"size={len(body)}")
            row = conn.execute("SELECT * FROM files WHERE id=?",
                               (file["id"],)).fetchone()
            item = file_to_dict(row)
            item["owner_user_id"] = principal.user_id
            item["space_id"] = space_id
        return {"file": item}

    # -- acceso fuera de casa ----------------------------------------------
    def remote_status(self) -> dict:
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM remote_access_settings WHERE id=1"
            ).fetchone()
        mode = row["mode"] if row else "off"
        endpoint = row["endpoint_label"] if row else ""
        return {
            "mode": mode,
            "endpoint_label": endpoint,
            "detected": detect_remote_tools(),
            "router_opening_required": False,
            "relay_available": False,
            "options": [
                {"id": "tailscale", "available": "own_account",
                 "summary": "Tailscale propio en el móvil servidor "
                            "y en cada móvil familiar; usa la IP "
                            "100.x o el nombre MagicDNS como URL "
                            "de NestStore fuera de casa."},
                {"id": "wireguard", "available": "own_server",
                 "summary": "WireGuard propio (router o servidor "
                            "tuyo): el túnel cifra el HTTP LAN. "
                            "NestStore no genera claves ni abre "
                            "puertos."},
                {"id": "relay", "available": "future_optional",
                 "summary": "Relay público: NO implementado. "
                            "Exigiría un servidor de terceros con "
                            "identidad fuerte y cifrado extremo a "
                            "extremo; no se promete."},
            ],
            "warnings": [
                "Sin VPN ni relay no hay acceso fuera de casa sin "
                "abrir el router: es física de red, no un ajuste.",
                "Nunca expongas el puerto HTTP de NestStore a "
                "internet; dentro del túnel VPN va cifrado.",
                "Cada familiar entra con su token de dispositivo "
                "revocable; la frase maestra no se comparte.",
            ],
            "identity": "per-user device token, single-use invite, "
                        "revocable per device/user",
        }

    def set_remote(self, principal, payload, *, ip="") -> dict:
        self._require_admin(principal)
        mode = str(payload.get("mode") or "off")
        if mode not in REMOTE_MODES:
            raise ValidationError(
                "mode debe ser off|tailscale|wireguard|relay",
                code="invalid_remote_mode")
        if mode == "relay":
            raise ConflictError(
                "El relay no está implementado; no se activa un "
                "modo que no existe", code="relay_unavailable")
        endpoint = str(payload.get("endpoint_label") or "").strip()
        if len(endpoint) > 200 or any(
                ch in endpoint for ch in " \t\r\n@"):
            raise ValidationError(
                "endpoint_label debe ser un host/IP sin credenciales",
                code="invalid_endpoint")
        with self.db.connect() as conn:
            conn.execute(
                """INSERT INTO remote_access_settings
                   (id,mode,endpoint_label,updated_at) VALUES(1,?,?,?)
                   ON CONFLICT(id) DO UPDATE SET mode=excluded.mode,
                   endpoint_label=excluded.endpoint_label,
                   updated_at=excluded.updated_at""",
                (mode, endpoint, self._now()))
            self._audit(conn, "family_remote_set", principal=principal,
                        ip=ip, detail=f"mode={mode}")
        return {"remote": self.remote_status()}
