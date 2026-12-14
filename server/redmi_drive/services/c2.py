"""Bloque C2 (1.20.0): lugares opt-in, recetas de edición, sync
selectiva e invitados LAN.

Decisiones seguras documentadas:
- Ubicación: opt-in explícito apagado por defecto; al ingerir se
  redondea a 3 decimales (~111 m), nunca se guarda precisión EXIF
  completa. No viaja en compartidos (serializador sin ubicación) ni
  en backups (scrub/restore eliminan file_locations y
  location_settings). Desactivar borra todas las ubicaciones.
- Invitados: token rg1.<id>.<secreto> hasheado SHA-256, acotado a UN
  álbum/carpeta, permiso view|upload|edit, expiración obligatoria
  (máx 30 días), revocable y auditado. Sin router: solo LAN como el
  resto. Tampoco viajan en backups.
- Sync selectiva: solo descarga (servidor->cliente), pins por
  dispositivo con cuota dura y Wi-Fi; el manifiesto marca lo que no
  cabe en vez de prometerlo.
- Editor: receta JSON validada y acotada; el render lo hace el
  cliente y guarda versión/copia, el original no se toca.
"""
from __future__ import annotations

import hashlib
import hmac
import json
import math
import secrets
import time
import uuid

from ..errors import (ForbiddenError, NotFoundError, PayloadTooLargeError,
                      UnauthorizedError, ValidationError)
from ..http.serializers import file_to_dict
from ..validation import now_ts, safe_logical_name

PERMISSIONS = ("view", "upload", "edit")
_RANK = {"view": 1, "upload": 2, "edit": 3}
MAX_GUEST_UPLOAD = 50 * 1024 * 1024
MAX_GUEST_DAYS = 30


def round_coord(value: float) -> float:
    return round(float(value), 3)


def cluster_key(lat: float, lon: float, cell: float = 0.05) -> str:
    return f"{math.floor(lat / cell)}:{math.floor(lon / cell)}"


def validate_recipe(raw) -> dict:
    if not isinstance(raw, dict):
        raise ValidationError("Receta no válida")
    def num(key, lo, hi, default):
        v = raw.get(key, default)
        if isinstance(v, bool) or not isinstance(v, (int, float)):
            raise ValidationError(f"{key} no válido")
        if not lo <= float(v) <= hi:
            raise ValidationError(f"{key} fuera de rango")
        return float(v)
    crop = raw.get("crop") or {}
    if not isinstance(crop, dict):
        raise ValidationError("crop no válido")
    def cnum(key, default):
        v = crop.get(key, default)
        if isinstance(v, bool) or not isinstance(v, (int, float)) \
                or not 0 <= float(v) <= 1:
            raise ValidationError("crop fuera de rango")
        return float(v)
    left, top = cnum("left", 0), cnum("top", 0)
    right, bottom = cnum("right", 1), cnum("bottom", 1)
    if right - left < 0.05 or bottom - top < 0.05:
        raise ValidationError("Recorte demasiado pequeño")
    rotate = raw.get("rotate_degrees", 0)
    if rotate not in (0, 90, 180, 270, -90):
        raise ValidationError("rotate_degrees debe ser 0/90/180/270")
    return {
        "version": 1,
        "crop": {"left": left, "top": top, "right": right,
                 "bottom": bottom},
        "rotate_degrees": int(rotate) % 360,
        "brightness": num("brightness", -0.5, 0.5, 0),
        "contrast": num("contrast", 0.5, 1.5, 1),
        "saturation": num("saturation", 0, 2, 1),
    }


class C2Service:
    def __init__(self, db, *, uploads=None, audit=None, activity=None,
                 clock=time.time):
        self.db = db
        self.uploads = uploads
        self.audit = audit
        self.activity = activity
        self.clock = clock

    # -- helpers ------------------------------------------------------
    def _audit(self, conn, event, *, ip="", detail=None):
        if self.audit is None:
            return
        try:
            self.audit.record(conn, event=event, device_id=None, ip=ip,
                              detail=detail, created_at=now_ts())
        except Exception:
            pass

    @staticmethod
    def _target(conn, target_type, target_id):
        if target_type == "album":
            row = conn.execute("SELECT id,name FROM albums WHERE id=?",
                               (target_id,)).fetchone()
        elif target_type == "folder":
            row = conn.execute(
                "SELECT id,path AS name FROM folders "
                "WHERE id=? AND deleted_at IS NULL",
                (target_id,)).fetchone()
        else:
            raise ValidationError("target_type debe ser album|folder")
        if not row:
            raise NotFoundError("Objetivo no encontrado")
        return row

    def _target_files(self, conn, target_type, target_id, limit=5000):
        if target_type == "album":
            return conn.execute(
                """SELECT f.* FROM files f
                   JOIN album_files af ON af.file_id=f.id
                   WHERE af.album_id=? AND f.deleted_at IS NULL
                   ORDER BY COALESCE(f.taken_at,f.created_at) DESC,
                            f.id DESC LIMIT ?""",
                (target_id, limit)).fetchall()
        # Carpeta recursiva por prefijo de ruta (path materializado).
        row = self._target(conn, "folder", target_id)
        return conn.execute(
            """SELECT f.* FROM files f
               LEFT JOIN folders fo ON fo.id=f.folder_id
               WHERE f.deleted_at IS NULL AND (
                 f.folder_id=? OR fo.path=? OR fo.path LIKE ?)
               ORDER BY COALESCE(f.taken_at,f.created_at) DESC,
                        f.id DESC LIMIT ?""",
            (target_id, row["name"], row["name"] + "/%", limit)).fetchall()

    # -- lugares opt-in ----------------------------------------------
    def location_status(self) -> dict:
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT enabled FROM location_settings WHERE id=1"
            ).fetchone()
            count = conn.execute(
                "SELECT COUNT(*) c FROM file_locations").fetchone()["c"]
        return {"enabled": bool(row and row["enabled"]),
                "located_files": int(count), "precision_decimals": 3,
                "in_shares": False, "in_backups": False}

    def set_location_enabled(self, payload, *, ip="") -> dict:
        enabled = payload.get("enabled")
        if not isinstance(enabled, bool):
            raise ValidationError("enabled debe ser booleano")
        deleted = 0
        with self.db.connect() as conn:
            conn.execute(
                """INSERT INTO location_settings(id,enabled,updated_at)
                   VALUES(1,?,?) ON CONFLICT(id) DO UPDATE SET
                   enabled=excluded.enabled,
                   updated_at=excluded.updated_at""",
                (1 if enabled else 0, now_ts()))
            if not enabled:
                deleted = conn.execute(
                    "DELETE FROM file_locations").rowcount
            self._audit(conn, "location_opt_in" if enabled
                        else "location_opt_out_deleted", ip=ip,
                        detail=f"deleted={deleted}")
        return {**self.location_status(), "deleted_locations": deleted}

    def ingest_locations(self, payload, *, ip="") -> dict:
        items = payload.get("items")
        if not isinstance(items, list) or len(items) > 500:
            raise ValidationError("items debe ser lista de máx. 500")
        stored = skipped = 0
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT enabled FROM location_settings WHERE id=1"
            ).fetchone()
            if not row or not row["enabled"]:
                raise ForbiddenError(
                    "Ubicación desactivada: actívala explícitamente "
                    "antes de enviar coordenadas",
                    code="location_disabled")
            for item in items:
                if not isinstance(item, dict):
                    skipped += 1
                    continue
                try:
                    lat, lon = float(item["lat"]), float(item["lon"])
                except (KeyError, TypeError, ValueError):
                    skipped += 1
                    continue
                if not (-90 <= lat <= 90 and -180 <= lon <= 180) \
                        or (lat == 0 and lon == 0):
                    skipped += 1
                    continue
                file_id = str(item.get("file_id") or "")
                live = conn.execute(
                    "SELECT 1 FROM files WHERE id=? "
                    "AND deleted_at IS NULL", (file_id,)).fetchone()
                if not live:
                    skipped += 1
                    continue
                conn.execute(
                    """INSERT INTO file_locations
                       (file_id,lat,lon,source,updated_at)
                       VALUES(?,?,?,?,?) ON CONFLICT(file_id) DO UPDATE
                       SET lat=excluded.lat, lon=excluded.lon,
                       source=excluded.source,
                       updated_at=excluded.updated_at""",
                    (file_id, round_coord(lat), round_coord(lon),
                     "exif_opt_in", now_ts()))
                stored += 1
            self._audit(conn, "location_ingest", ip=ip,
                        detail=f"stored={stored} skipped={skipped}")
        return {"stored": stored, "skipped": skipped,
                "precision_decimals": 3}


    def scan_locations(self, payload=None, *, ip="") -> dict:
        """Extrae GPS EXIF de originales YA en el servidor (opt-in).

        Sin permiso nuevo en el realme y sin tiles: lee el EXIF en el
        servidor, redondea a 3 decimales y guarda solo eso. Lote
        acotado; repetir continúa con los que aún no tienen lugar.
        Sin Pillow se declara, no se inventa.
        """
        payload = payload or {}
        try:
            limit = int(payload.get("limit", 200))
        except (TypeError, ValueError):
            raise ValidationError("limit no válido")
        limit = max(1, min(limit, 1000))
        from ..media_info import extract_exif_location
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT enabled FROM location_settings WHERE id=1"
            ).fetchone()
            if not row or not row["enabled"]:
                raise ForbiddenError(
                    "Ubicación desactivada: actívala explícitamente",
                    code="location_disabled")
            rows = conn.execute(
                """SELECT f.id,f.object_path FROM files f
                   LEFT JOIN file_locations l ON l.file_id=f.id
                   WHERE f.deleted_at IS NULL
                     AND f.mime LIKE 'image/%' AND l.file_id IS NULL
                   ORDER BY f.created_at DESC,f.id DESC LIMIT ?""",
                (limit,)).fetchall()
            remaining = conn.execute(
                """SELECT COUNT(*) c FROM files f
                   LEFT JOIN file_locations l ON l.file_id=f.id
                   WHERE f.deleted_at IS NULL
                     AND f.mime LIKE 'image/%' AND l.file_id IS NULL"""
            ).fetchone()["c"]
        stored = no_gps = 0
        found = []
        for r in rows:
            loc = extract_exif_location(r["object_path"])
            if not loc:
                no_gps += 1
                continue
            found.append((r["id"], round_coord(loc["latitude"]),
                          round_coord(loc["longitude"])))
        if found:
            with self.db.connect() as conn:
                for file_id, lat, lon in found:
                    conn.execute(
                        """INSERT OR REPLACE INTO file_locations
                           (file_id,lat,lon,source,updated_at)
                           VALUES(?,?,?,'exif_server_scan',?)""",
                        (file_id, lat, lon, now_ts()))
                    stored += 1
                self._audit(conn, "location_scan", ip=ip,
                            detail=f"stored={stored} no_gps={no_gps}")
        return {"scanned": len(rows), "stored": stored,
                "without_gps": no_gps,
                "remaining_unscanned": max(0, int(remaining) - stored),
                "precision_decimals": 3,
                "note": "Repite para seguir; las sin GPS se "
                        "reintentan en cada pase (acotado)."}

    def location_clusters(self, query=None) -> dict:
        status = self.location_status()
        if not status["enabled"]:
            return {"enabled": False, "clusters": [],
                    "note": "Opt-in desactivado: sin lugares."}
        with self.db.connect() as conn:
            rows = conn.execute(
                """SELECT l.lat,l.lon,f.id,f.name,f.created_at,
                          f.taken_at FROM file_locations l
                   JOIN files f ON f.id=l.file_id
                   WHERE f.deleted_at IS NULL
                   ORDER BY COALESCE(f.taken_at,f.created_at) DESC
                   LIMIT 5000""").fetchall()
        groups: dict[str, dict] = {}
        for r in rows:
            key = cluster_key(r["lat"], r["lon"])
            g = groups.setdefault(key, {
                "cluster_id": key, "lat": 0.0, "lon": 0.0,
                "file_count": 0, "files": []})
            g["lat"] += r["lat"]; g["lon"] += r["lon"]
            g["file_count"] += 1
            if len(g["files"]) < 50:
                g["files"].append({"id": r["id"], "name": r["name"],
                                   "lat": r["lat"], "lon": r["lon"]})
        clusters = []
        for g in groups.values():
            g["lat"] = round_coord(g["lat"] / g["file_count"])
            g["lon"] = round_coord(g["lon"] / g["file_count"])
            clusters.append(g)
        clusters.sort(key=lambda g: -g["file_count"])
        return {"enabled": True, "clusters": clusters[:200],
                "precision_decimals": 3, "tiles": None,
                "note": "Sin tiles online: zonas por rejilla; abrir "
                        "en mapas es acción explícita del cliente."}

    def delete_location(self, file_id, *, ip="") -> dict:
        with self.db.connect() as conn:
            deleted = conn.execute(
                "DELETE FROM file_locations WHERE file_id=?",
                (file_id,)).rowcount
            self._audit(conn, "location_delete_one", ip=ip)
        return {"deleted": int(deleted)}

    # -- editor no destructivo (receta) -------------------------------
    def save_recipe(self, file_id, payload, *, auth=None) -> dict:
        recipe = validate_recipe(payload.get("recipe", payload))
        mode = str(payload.get("mode") or "version")
        if mode not in ("version", "copy"):
            raise ValidationError("mode debe ser version|copy")
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT id,name FROM files WHERE id=? "
                "AND deleted_at IS NULL", (file_id,)).fetchone()
            if not row:
                raise NotFoundError("Archivo no encontrado")
            rid = str(uuid.uuid4())
            conn.execute(
                """INSERT INTO edit_recipes
                   (id,file_id,recipe_json,mode,device_id,created_at)
                   VALUES(?,?,?,?,?,?)""",
                (rid, file_id, json.dumps(recipe), mode,
                 getattr(auth, "device_id", None), now_ts()))
        return {"id": rid, "file_id": file_id, "recipe": recipe,
                "mode": mode, "original_touched": False}

    def list_recipes(self, file_id) -> dict:
        with self.db.connect() as conn:
            rows = conn.execute(
                """SELECT * FROM edit_recipes WHERE file_id=?
                   ORDER BY created_at DESC,id DESC LIMIT 50""",
                (file_id,)).fetchall()
        return {"recipes": [{
            "id": r["id"], "file_id": r["file_id"],
            "recipe": json.loads(r["recipe_json"]),
            "mode": r["mode"], "created_at": r["created_at"]}
            for r in rows]}

    # -- sincronización selectiva ------------------------------------
    @staticmethod
    def _device_key(auth) -> str:
        return getattr(auth, "device_id", None) or "master"

    def list_pins(self, *, auth=None) -> dict:
        with self.db.connect() as conn:
            rows = conn.execute(
                """SELECT * FROM sync_pins WHERE device_key=?
                   ORDER BY created_at,target_type,target_id""",
                (self._device_key(auth),)).fetchall()
        return {"pins": [self._pin_dict(r) for r in rows]}

    @staticmethod
    def _pin_dict(r) -> dict:
        return {"target_type": r["target_type"],
                "target_id": r["target_id"],
                "quota_bytes": r["quota_bytes"],
                "wifi_only": bool(r["wifi_only"]),
                "created_at": r["created_at"],
                "updated_at": r["updated_at"]}

    def set_pin(self, payload, *, auth=None) -> dict:
        target_type = str(payload.get("target_type") or "")
        target_id = str(payload.get("target_id") or "")
        try:
            quota = int(payload.get("quota_bytes") or 0)
        except (TypeError, ValueError):
            raise ValidationError("quota_bytes no válido")
        if not 10 * 1024 * 1024 <= quota <= 20 * 1024 ** 3:
            raise ValidationError(
                "quota_bytes entre 10 MiB y 20 GiB")
        wifi_only = payload.get("wifi_only", True)
        if not isinstance(wifi_only, bool):
            raise ValidationError("wifi_only debe ser booleano")
        ts = now_ts()
        with self.db.connect() as conn:
            self._target(conn, target_type, target_id)
            conn.execute(
                """INSERT INTO sync_pins(device_key,target_type,
                   target_id,quota_bytes,wifi_only,created_at,updated_at)
                   VALUES(?,?,?,?,?,?,?)
                   ON CONFLICT(device_key,target_type,target_id)
                   DO UPDATE SET quota_bytes=excluded.quota_bytes,
                   wifi_only=excluded.wifi_only,
                   updated_at=excluded.updated_at""",
                (self._device_key(auth), target_type, target_id, quota,
                 1 if wifi_only else 0, ts, ts))
            row = conn.execute(
                """SELECT * FROM sync_pins WHERE device_key=?
                   AND target_type=? AND target_id=?""",
                (self._device_key(auth), target_type,
                 target_id)).fetchone()
        return {"pin": self._pin_dict(row)}

    def delete_pin(self, target_type, target_id, *, auth=None) -> dict:
        with self.db.connect() as conn:
            deleted = conn.execute(
                """DELETE FROM sync_pins WHERE device_key=?
                   AND target_type=? AND target_id=?""",
                (self._device_key(auth), target_type,
                 target_id)).rowcount
        return {"deleted": int(deleted)}

    def selective_manifest(self, *, auth=None) -> dict:
        pins = self.list_pins(auth=auth)["pins"]
        seen: dict[str, dict] = {}
        total_quota = 0
        wifi_only = True
        with self.db.connect() as conn:
            for pin in pins:
                total_quota += pin["quota_bytes"]
                wifi_only = wifi_only and pin["wifi_only"]
                try:
                    rows = self._target_files(
                        conn, pin["target_type"], pin["target_id"])
                except NotFoundError:
                    continue
                for r in rows:
                    seen.setdefault(r["id"], file_to_dict(r))
        files = sorted(seen.values(),
                       key=lambda f: -(f["timeline_at"] or 0))
        used, included, excluded = 0, [], 0
        for f in files:
            # Preview/thumb cuentan poco; el original manda en cuota.
            cost = min(f["size"], 25 * 1024 * 1024)
            if total_quota and used + cost > total_quota:
                excluded += 1
                continue
            used += cost
            included.append(f)
        return {"pins": pins, "files": included,
                "quota_bytes": total_quota, "planned_bytes": used,
                "excluded_over_quota": excluded,
                "wifi_only": wifi_only if pins else True,
                "direction": "download_only",
                "state": "ready" if pins else "no_pins"}

    # -- invitados LAN -------------------------------------------------
    def create_guest(self, payload, *, auth=None, ip="") -> dict:
        name = safe_logical_name(str(payload.get("name") or "Invitado"))[:60]
        target_type = str(payload.get("target_type") or "")
        target_id = str(payload.get("target_id") or "")
        permission = str(payload.get("permission") or "view")
        if permission not in PERMISSIONS:
            raise ValidationError("permission debe ser view|upload|edit")
        try:
            days = float(payload.get("expires_days", 7))
        except (TypeError, ValueError):
            raise ValidationError("expires_days no válido")
        if not 0 < days <= MAX_GUEST_DAYS:
            raise ValidationError("expires_days entre >0 y 30")
        guest_id = uuid.uuid4().hex[:16]
        secret = secrets.token_urlsafe(32)
        token = f"rg1.{guest_id}.{secret}"
        ts = now_ts()
        expires = ts + int(days * 86400)
        with self.db.connect() as conn:
            target = self._target(conn, target_type, target_id)
            conn.execute(
                """INSERT INTO guests(id,name,token_hash,target_type,
                   target_id,permission,created_at,expires_at)
                   VALUES(?,?,?,?,?,?,?,?)""",
                (guest_id, name,
                 hashlib.sha256(token.encode()).hexdigest(),
                 target_type, target_id, permission, ts, expires))
            self._audit(conn, "guest_create", ip=ip,
                        detail=f"guest={guest_id} perm={permission}")
        return {"guest": self._guest_dict({
                    "id": guest_id, "name": name,
                    "target_type": target_type, "target_id": target_id,
                    "target_name": target["name"],
                    "permission": permission, "created_at": ts,
                    "expires_at": expires, "revoked_at": None,
                    "last_used_at": None}),
                "token": token,
                "note": "Token visible una sola vez; solo LAN, sin "
                        "abrir el router."}

    @staticmethod
    def _guest_dict(r) -> dict:
        get = r.get if isinstance(r, dict) else lambda k: r[k] \
            if k in r.keys() else None
        return {"id": get("id"), "name": get("name"),
                "target_type": get("target_type"),
                "target_id": get("target_id"),
                "target_name": get("target_name"),
                "permission": get("permission"),
                "created_at": get("created_at"),
                "expires_at": get("expires_at"),
                "revoked_at": get("revoked_at"),
                "last_used_at": get("last_used_at")}

    def list_guests(self) -> dict:
        with self.db.connect() as conn:
            rows = conn.execute(
                """SELECT g.*, COALESCE(a.name, fo.path) AS target_name
                   FROM guests g
                   LEFT JOIN albums a ON g.target_type='album'
                     AND a.id=g.target_id
                   LEFT JOIN folders fo ON g.target_type='folder'
                     AND fo.id=g.target_id
                   ORDER BY g.created_at DESC,g.id DESC LIMIT 200"""
            ).fetchall()
            audit = conn.execute(
                """SELECT event,detail,created_at FROM audit_log
                   WHERE event LIKE 'guest_%'
                   ORDER BY created_at DESC,id DESC LIMIT 50"""
            ).fetchall()
        return {"guests": [self._guest_dict(r) for r in rows],
                "audit": [dict(r) for r in audit]}

    def revoke_guest(self, guest_id, *, ip="") -> dict:
        with self.db.connect() as conn:
            cur = conn.execute(
                """UPDATE guests SET revoked_at=? WHERE id=?
                   AND revoked_at IS NULL""", (now_ts(), guest_id))
            if cur.rowcount == 0:
                row = conn.execute("SELECT id FROM guests WHERE id=?",
                                   (guest_id,)).fetchone()
                if not row:
                    raise NotFoundError("Invitado no encontrado")
            self._audit(conn, "guest_revoke", ip=ip,
                        detail=f"guest={guest_id}")
        return {"revoked": True, "id": guest_id}

    def _guest_auth(self, headers, *, need="view", ip=""):
        auth = headers.get("Authorization", "") or ""
        scheme, sep, token = auth.partition(" ")
        token = token.strip() if sep and scheme.lower() == "bearer" else ""
        parts = token.split(".")
        if len(parts) != 3 or parts[0] != "rg1":
            raise UnauthorizedError("Token de invitado no válido")
        with self.db.connect() as conn:
            row = conn.execute("SELECT * FROM guests WHERE id=?",
                               (parts[1],)).fetchone()
            ok = row is not None and hmac.compare_digest(
                hashlib.sha256(token.encode()).hexdigest(),
                row["token_hash"])
            if not ok or row["revoked_at"] is not None \
                    or row["expires_at"] <= now_ts():
                self._audit(conn, "guest_auth_failed", ip=ip,
                            detail=f"guest={parts[1][:16]}")
                raise UnauthorizedError("Token de invitado no válido")
            if _RANK[row["permission"]] < _RANK[need]:
                self._audit(conn, "guest_forbidden", ip=ip,
                            detail=f"guest={row['id']} need={need}")
                raise ForbiddenError(
                    "Este invitado no tiene ese permiso",
                    code="guest_permission")
            conn.execute(
                "UPDATE guests SET last_used_at=? WHERE id=?",
                (now_ts(), row["id"]))
            target = self._target(conn, row["target_type"],
                                  row["target_id"])
            return dict(row), target["name"]

    def guest_list(self, headers, *, ip="") -> dict:
        guest, target_name = self._guest_auth(headers, need="view", ip=ip)
        with self.db.connect() as conn:
            rows = self._target_files(conn, guest["target_type"],
                                      guest["target_id"], limit=1000)
            self._audit(conn, "guest_view", ip=ip,
                        detail=f"guest={guest['id']} n={len(rows)}")
        return {"guest": {"name": guest["name"],
                          "permission": guest["permission"],
                          "target_type": guest["target_type"],
                          "target_name": target_name,
                          "expires_at": guest["expires_at"]},
                "files": [file_to_dict(r) for r in rows]}

    def guest_file_binary(self, headers, file_id, *, ip=""):
        guest, _ = self._guest_auth(headers, need="view", ip=ip)
        with self.db.connect() as conn:
            rows = self._target_files(conn, guest["target_type"],
                                      guest["target_id"], limit=5000)
            match = next((r for r in rows if r["id"] == file_id), None)
            if match is None:
                raise NotFoundError("Archivo no encontrado")
            self._audit(conn, "guest_download", ip=ip,
                        detail=f"guest={guest['id']}")
            from pathlib import Path
            path = Path(match["object_path"])
            if not path.is_file():
                raise NotFoundError("Objeto no encontrado")
            return path, match["mime"], match["name"]

    def guest_upload(self, headers, query, body: bytes, *,
                     content_type="", ip="") -> dict:
        guest, _ = self._guest_auth(headers, need="upload", ip=ip)
        if len(body) > MAX_GUEST_UPLOAD:
            raise PayloadTooLargeError(
                "Subida de invitado máx. 50 MiB por archivo")
        if self.uploads is None:
            raise ForbiddenError("Subidas no disponibles")
        name = safe_logical_name(
            (query.get("name") or ["archivo"])[0])
        sha = hashlib.sha256(body).hexdigest()
        folder_id = guest["target_id"] \
            if guest["target_type"] == "folder" else None
        payload = {"name": name, "size": len(body), "sha256": sha,
                   "mime": content_type or None, "source": "manual"}
        if folder_id:
            payload["folder_id"] = folder_id
        created, _ = self.uploads.create_upload(payload)
        if created.get("deduplicated"):
            file = created["file"]
        else:
            uid = created["upload_id"]
            if body:
                self.uploads.append_chunk(uid, 0, body)
            done, _ = self.uploads.complete_upload(uid)
            file = done.get("file") or done
        # Álbum buzón: añadir sin ver el resto del Drive.
        if guest["target_type"] == "album" and file.get("id"):
            with self.db.connect() as conn:
                conn.execute(
                    """INSERT OR IGNORE INTO album_files
                       (album_id,file_id,added_at,position)
                       VALUES(?,?,?,(SELECT COALESCE(MAX(position),-1)+1
                         FROM album_files WHERE album_id=?))""",
                    (guest["target_id"], file["id"], now_ts(),
                     guest["target_id"]))
        with self.db.connect() as conn:
            self._audit(conn, "guest_upload", ip=ip,
                        detail=f"guest={guest['id']} size={len(body)}")
        return {"file": file, "guest_permission": guest["permission"]}

    def guest_edit(self, headers, file_id, payload, *, ip="") -> dict:
        guest, _ = self._guest_auth(headers, need="edit", ip=ip)
        with self.db.connect() as conn:
            rows = self._target_files(conn, guest["target_type"],
                                      guest["target_id"], limit=5000)
            if not any(r["id"] == file_id for r in rows):
                raise NotFoundError("Archivo no encontrado")
            updates, params = [], []
            if "name" in payload:
                updates.append("name=?")
                params.append(safe_logical_name(str(payload["name"])))
            if "favorite" in payload:
                if not isinstance(payload["favorite"], bool):
                    raise ValidationError("favorite debe ser booleano")
                updates.append("favorite=?")
                params.append(1 if payload["favorite"] else 0)
            if not updates:
                raise ValidationError(
                    "Solo se permite renombrar o favorito")
            updates.append("updated_at=?"); params.append(now_ts())
            params.append(file_id)
            conn.execute(
                f"UPDATE files SET {','.join(updates)} WHERE id=?",
                params)
            row = conn.execute("SELECT * FROM files WHERE id=?",
                               (file_id,)).fetchone()
            self._audit(conn, "guest_edit", ip=ip,
                        detail=f"guest={guest['id']}")
        return {"file": file_to_dict(row)}
