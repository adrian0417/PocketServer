"""Experiencia NestStore (1.32.0, fase 4 bloque D).

Recuerdos y álbumes inteligentes editables, personas opt-in solo
locales, música real (biblioteca/playlists/cola/carátulas),
documentos (visor de texto y edición ligera versionada) y mapa de
nodos en lenguaje simple.

Permisos: todo vive bajo ``/api/family/experience/*`` para que la
puerta central de familia (bloque C) aplique también a miembros.
Cada archivo devuelto pasa por ``FamilyService.file_permission``;
un archivo ajeno no aparece ni confirma su existencia. Música y
documentos exigen además el servicio homónimo concedido al miembro
(Adrian/admin siempre puede). Las entidades propias (álbum
inteligente, persona, playlist) se comparten por espacio familiar o
permiso explícito, con denegación ``none`` ganando.

Personas: opt-in desactivado por defecto, consentimiento explícito
del admin, solo local. No hay reconocimiento facial ni plantillas:
el servidor solo guarda nombres que el usuario escribió y qué fotos
marcó a mano (o dónde el cliente detectó una cara, sin subir ningún
vector). Cualquier payload con claves biométricas se rechaza. No se
replica en clúster ni viaja en backups; borrar es total e
idempotente.
"""
from __future__ import annotations

import hashlib
import json
import time
import uuid
from datetime import datetime
from pathlib import Path

from ..errors import (ConflictError, ForbiddenError, NotFoundError,
                      PayloadTooLargeError, ValidationError)
from ..http.serializers import file_to_dict
from ..media_tags import (extract_document_text, is_audio, is_document,
                          is_text_editable, read_audio_tags)
from ..validation import now_ts
from .family import at_least, personal_space_id

RULE_KINDS = ("all", "favorites", "recent", "on_this_day", "month",
              "year", "date_range", "folder", "album", "tag",
              "auto_label", "media_type", "motion", "person")
MEDIA_TYPES = ("image", "video", "audio", "document", "motion")
MAX_SCAN = 5000
MAX_PAGE = 500
MAX_QUEUE = 500
MAX_DOC_EDIT = 1024 * 1024
_BIOMETRIC_KEYS = ("embedding", "embeddings", "template", "templates",
                   "face_vector", "face_embedding", "biometric",
                   "descriptor", "landmarks")


def _reject_biometric(payload) -> None:
    if isinstance(payload, dict):
        for key, value in payload.items():
            if str(key).lower() in _BIOMETRIC_KEYS:
                raise ValidationError(
                    "Personas es solo local y manual: no se aceptan "
                    "plantillas ni vectores biométricos",
                    code="biometric_not_accepted")
            _reject_biometric(value)
    elif isinstance(payload, list):
        for item in payload:
            _reject_biometric(item)


def validate_rule(raw) -> dict:
    """Regla de álbum inteligente validada (whitelist, acotada)."""
    if raw is None:
        raw = {}
    if not isinstance(raw, dict):
        raise ValidationError("rule debe ser un objeto",
                              code="invalid_rule")
    kind = str(raw.get("kind") or "all")
    if kind not in RULE_KINDS:
        raise ValidationError(f"kind no válido: {kind}",
                              code="invalid_rule")
    rule: dict = {"kind": kind}
    media = raw.get("media_type")
    if media is not None:
        if media not in MEDIA_TYPES:
            raise ValidationError("media_type no válido",
                                  code="invalid_rule")
        rule["media_type"] = media
    if raw.get("favorite_only"):
        rule["favorite_only"] = True
    sort = str(raw.get("sort") or "reverse_chronological")
    if sort not in ("chronological", "reverse_chronological", "name"):
        raise ValidationError("sort no válido", code="invalid_rule")
    rule["sort"] = sort
    if kind == "recent":
        try:
            days = int(raw.get("days") or 30)
        except (TypeError, ValueError):
            raise ValidationError("days no válido", code="invalid_rule")
        rule["days"] = max(1, min(3650, days))
    if kind in ("month", "year"):
        try:
            year = int(raw.get("year"))
        except (TypeError, ValueError):
            raise ValidationError("year obligatorio",
                                  code="invalid_rule")
        if not 1970 <= year <= 2100:
            raise ValidationError("year fuera de rango",
                                  code="invalid_rule")
        rule["year"] = year
    if kind == "month":
        try:
            month = int(raw.get("month"))
        except (TypeError, ValueError):
            raise ValidationError("month obligatorio",
                                  code="invalid_rule")
        if not 1 <= month <= 12:
            raise ValidationError("month fuera de rango",
                                  code="invalid_rule")
        rule["month"] = month
    if kind == "date_range":
        for key in ("from_ts", "to_ts"):
            value = raw.get(key)
            if value is not None:
                try:
                    rule[key] = int(value)
                except (TypeError, ValueError):
                    raise ValidationError(f"{key} no válido",
                                          code="invalid_rule")
        if "from_ts" not in rule and "to_ts" not in rule:
            raise ValidationError("date_range necesita from_ts/to_ts",
                                  code="invalid_rule")
    for key in ("folder_id", "album_id", "person_id"):
        if kind == key[:-3]:
            value = str(raw.get(key) or "").strip()
            if not value or len(value) > 200:
                raise ValidationError(f"{key} obligatorio",
                                      code="invalid_rule")
            rule[key] = value
    if kind in ("tag", "auto_label"):
        value = str(raw.get("label") or raw.get("tag") or "").strip()
        if not value or len(value) > 120:
            raise ValidationError("label obligatorio",
                                  code="invalid_rule")
        rule["label"] = value
    if kind == "media_type" and "media_type" not in rule:
        raise ValidationError("media_type obligatorio",
                              code="invalid_rule")
    if kind == "on_this_day" and raw.get("previous_years_only"):
        rule["previous_years_only"] = True
    return rule


def memory_definitions(now: datetime) -> list[dict]:
    """Recuerdos generados (clave estable + regla editable)."""
    prev_month = now.month - 1 or 12
    prev_year = now.year - (1 if now.month == 1 else 0)
    return [
        {"key": "on_this_day", "title": "Un día como hoy",
         "subtitle": "De años anteriores, en esta fecha",
         "rule": {"kind": "on_this_day", "previous_years_only": True,
                  "media_type": "image"}},
        {"key": "favorites", "title": "Tus favoritos",
         "subtitle": "Lo que marcaste con estrella",
         "rule": {"kind": "favorites", "media_type": "image"}},
        {"key": "last_month",
         "title": f"{_month_name(prev_month)} de {prev_year}",
         "subtitle": "El mes pasado, de un vistazo",
         "rule": {"kind": "month", "year": prev_year,
                  "month": prev_month, "media_type": "image"}},
        {"key": "year_ago", "title": "Hace un año",
         "subtitle": f"{_month_name(now.month)} de {now.year - 1}",
         "rule": {"kind": "month", "year": now.year - 1,
                  "month": now.month, "media_type": "image"}},
        {"key": "recent_week", "title": "Esta semana",
         "subtitle": "Lo último que llegó a casa",
         "rule": {"kind": "recent", "days": 7,
                  "media_type": "image"}},
        {"key": "motion", "title": "Fotos en movimiento",
         "subtitle": "Con su vídeo escondido dentro",
         "rule": {"kind": "motion"}},
    ]


def _month_name(month: int) -> str:
    return ("enero", "febrero", "marzo", "abril", "mayo", "junio",
            "julio", "agosto", "septiembre", "octubre", "noviembre",
            "diciembre")[month - 1]


def node_health_label(node: dict) -> str:
    if node.get("removed_at"):
        return "retirado"
    if node.get("evacuating"):
        return "vaciándose"
    if not node.get("online"):
        return "sin conexión"
    free, total = node.get("free_bytes"), node.get("total_bytes")
    if free is not None and total:
        if free / total < 0.05:
            return "casi lleno"
        if free / total < 0.15:
            return "poco espacio"
    temp = node.get("temperature_c")
    if temp is not None and temp >= 48:
        return "caliente"
    battery = node.get("battery_percent")
    if battery is not None and battery < 20 and \
            not node.get("battery_charging"):
        return "batería baja"
    return "bien"


class BlockDService:
    def __init__(self, config, db, *, family, storage, versions=None,
                 cluster=None, clock=time.time):
        self.config = config
        self.db = db
        self.family = family
        self.storage = storage
        self.versions = versions
        self.cluster = cluster
        self.clock = clock

    def _now(self) -> int:
        return int(self.clock())

    def _audit(self, conn, event, principal, ip="", detail=None):
        try:
            conn.execute(
                """INSERT INTO audit_log
                   (event,device_id,ip,detail,created_at,user_id)
                   VALUES(?,?,?,?,?,?)""",
                (event, principal.device_id if principal else None,
                 ip or None, detail, self._now(),
                 principal.user_id if principal else None))
        except Exception:
            pass

    # -- permisos compartidos ------------------------------------------
    def _require_service(self, principal, service_id, needed="view"):
        if principal.is_admin:
            return
        permission = self.family.service_permission(
            principal.user_id, service_id)
        if not at_least(permission, needed):
            raise ForbiddenError(
                f"Sin permiso para el servicio {service_id}; "
                "pídeselo al administrador",
                code="service_forbidden", service_id=service_id)

    def _visible(self, conn, principal, rows):
        out = []
        for row in rows:
            permission = self.family.file_permission(
                conn, principal, row)
            if at_least(permission, "view"):
                out.append((row, permission))
        return out

    def _file_or_404(self, conn, principal, file_id, needed="view"):
        row = conn.execute(
            "SELECT * FROM files WHERE id=? AND deleted_at IS NULL",
            (file_id,)).fetchone()
        if row is None or not at_least(
                self.family.file_permission(conn, principal, row),
                needed):
            raise NotFoundError("Archivo no encontrado",
                                code="file_not_found")
        return row

    def _entity_permission(self, conn, principal, row, target_type):
        if principal.is_admin:
            return "admin"
        explicit = self.family._explicit(
            conn, principal.user_id, target_type, row["id"])
        if explicit == "none":
            return "none"
        best = explicit or "none"
        if row["owner_user_id"] == principal.user_id:
            best = "edit" if not at_least(best, "edit") else best
        space_id = row["space_id"]
        if space_id:
            if self.family._explicit(
                    conn, principal.user_id, "space",
                    space_id) == "none":
                return "none"
            member = conn.execute(
                """SELECT permission FROM space_members
                   WHERE space_id=? AND user_id=?""",
                (space_id, principal.user_id)).fetchone()
            if member and at_least(member["permission"], best) and \
                    member["permission"] != best:
                # Solo sube, nunca baja el permiso ya concedido.
                from .family import permission_rank
                if permission_rank(member["permission"]) > \
                        permission_rank(best):
                    best = member["permission"]
        return best

    def _entity_or_404(self, conn, principal, table, target_type,
                       entity_id, needed="view"):
        row = conn.execute(
            f"SELECT * FROM {table} WHERE id=?", (entity_id,)).fetchone()
        if row is None or not at_least(
                self._entity_permission(conn, principal, row,
                                        target_type), needed):
            raise NotFoundError("No encontrado", code="not_found")
        return row

    def _target_space(self, conn, principal, payload) -> str:
        space_id = str(payload.get("space_id") or "").strip() or \
            personal_space_id(principal.user_id)
        if principal.is_admin:
            exists = conn.execute(
                "SELECT 1 FROM spaces WHERE id=?",
                (space_id,)).fetchone()
            if exists is None and space_id != \
                    personal_space_id(principal.user_id):
                raise NotFoundError("Espacio no encontrado",
                                    code="space_not_found")
            return space_id
        member = conn.execute(
            """SELECT permission FROM space_members
               WHERE space_id=? AND user_id=?""",
            (space_id, principal.user_id)).fetchone()
        if member is None or not at_least(member["permission"],
                                          "upload"):
            raise ForbiddenError(
                "Sin permiso para crear en ese espacio",
                code="space_forbidden")
        if self.family._explicit(conn, principal.user_id, "space",
                                 space_id) == "none":
            raise ForbiddenError("Sin permiso para ese espacio",
                                 code="space_forbidden")
        return space_id

    @staticmethod
    def _clean_name(value, what="Nombre", limit=120) -> str:
        name = " ".join(str(value or "").split()).strip()
        if not name or len(name) > limit:
            raise ValidationError(f"{what} no válido",
                                  code="invalid_name")
        return name

    @staticmethod
    def _page(query):
        query = query or {}
        try:
            limit = int((query.get("limit") or ["200"])[0])
        except (TypeError, ValueError):
            limit = 200
        try:
            offset = int((query.get("offset") or ["0"])[0])
        except (TypeError, ValueError):
            offset = 0
        return max(1, min(MAX_PAGE, limit)), max(0, offset)

    # -- evaluación de reglas -------------------------------------------
    def _rule_rows(self, conn, principal, rule):
        kind = rule["kind"]
        where = ["f.deleted_at IS NULL"]
        params: list = []
        join = ""
        expr = "COALESCE(f.taken_at, f.created_at)"
        now = self._now()
        if kind == "favorites" or rule.get("favorite_only"):
            where.append("f.favorite=1")
        if kind == "recent":
            where.append(f"{expr} >= ?")
            params.append(now - rule["days"] * 86400)
        elif kind == "on_this_day":
            where.append(
                f"strftime('%m-%d', {expr}, 'unixepoch', 'localtime')"
                " = strftime('%m-%d', ?, 'unixepoch', 'localtime')")
            params.append(now)
            if rule.get("previous_years_only"):
                where.append(
                    f"strftime('%Y', {expr}, 'unixepoch', 'localtime')"
                    " < strftime('%Y', ?, 'unixepoch', 'localtime')")
                params.append(now)
        elif kind == "month":
            where.append(
                f"strftime('%Y-%m', {expr}, 'unixepoch', 'localtime')"
                " = ?")
            params.append(f"{rule['year']:04d}-{rule['month']:02d}")
        elif kind == "year":
            where.append(
                f"strftime('%Y', {expr}, 'unixepoch', 'localtime')"
                " = ?")
            params.append(f"{rule['year']:04d}")
        elif kind == "date_range":
            if "from_ts" in rule:
                where.append(f"{expr} >= ?")
                params.append(rule["from_ts"])
            if "to_ts" in rule:
                where.append(f"{expr} <= ?")
                params.append(rule["to_ts"])
        elif kind == "folder":
            folder = conn.execute(
                "SELECT path FROM folders WHERE id=? "
                "AND deleted_at IS NULL",
                (rule["folder_id"],)).fetchone()
            if folder is None:
                return [], False
            where.append("(f.folder_id=? OR f.folder=? "
                         "OR f.folder LIKE ?)")
            params += [rule["folder_id"], folder["path"],
                       folder["path"] + "/%"]
        elif kind == "album":
            join = "JOIN album_files af ON af.file_id=f.id"
            where.append("af.album_id=?")
            params.append(rule["album_id"])
        elif kind == "tag":
            join = ("JOIN taggings tg ON tg.target_type='file' "
                    "AND tg.target_id=f.id JOIN tags t "
                    "ON t.id=tg.tag_id")
            where.append("lower(t.name)=lower(?)")
            params.append(rule["label"])
        elif kind == "auto_label":
            where.append(
                "f.sha256 IN (SELECT sha256 FROM auto_labels "
                "WHERE lower(label)=lower(?) "
                "AND status<>'rejected')")
            params.append(rule["label"])
        elif kind == "motion":
            where.append("f.is_motion=1")
        elif kind == "person":
            if not self._people_enabled(conn):
                return [], False
            join = "JOIN person_files pf ON pf.file_id=f.id"
            where.append("pf.person_id=?")
            params.append(rule["person_id"])
        media = rule.get("media_type")
        if media == "image":
            where.append("f.mime LIKE 'image/%'")
        elif media == "video":
            where.append("f.mime LIKE 'video/%'")
        elif media == "audio":
            where.append("f.mime LIKE 'audio/%'")
        elif media == "motion":
            where.append("f.is_motion=1")
        elif media == "document":
            where.append(
                "(f.mime LIKE 'text/%' OR f.mime IN "
                "('application/pdf','application/msword',"
                "'application/vnd.openxmlformats-officedocument."
                "wordprocessingml.document'))")
        sort = rule.get("sort", "reverse_chronological")
        order = {"chronological": f"{expr} ASC, f.id ASC",
                 "name": "lower(f.name) ASC, f.id ASC"}.get(
                     sort, f"{expr} DESC, f.id DESC")
        rows = conn.execute(
            f"SELECT DISTINCT f.* FROM files f {join} "
            f"WHERE {' AND '.join(where)} ORDER BY {order} LIMIT ?",
            (*params, MAX_SCAN + 1)).fetchall()
        capped = len(rows) > MAX_SCAN
        return rows[:MAX_SCAN], capped

    def _eval_rule(self, conn, principal, rule, overrides=None):
        rows, capped = self._rule_rows(conn, principal, rule)
        visible = self._visible(conn, principal, rows)
        if overrides:
            excluded = {fid for fid, action in overrides.items()
                        if action == "exclude"}
            visible = [(r, p) for r, p in visible
                       if r["id"] not in excluded]
            present = {r["id"] for r, _ in visible}
            for fid, action in overrides.items():
                if action == "include" and fid not in present:
                    row = conn.execute(
                        "SELECT * FROM files WHERE id=? "
                        "AND deleted_at IS NULL", (fid,)).fetchone()
                    if row is not None:
                        permission = self.family.file_permission(
                            conn, principal, row)
                        if at_least(permission, "view"):
                            visible.append((row, permission))
            sort = rule.get("sort", "reverse_chronological")
            if sort == "name":
                visible.sort(key=lambda item: item[0]["name"].lower())
            else:
                visible.sort(
                    key=lambda item: (
                        item[0]["taken_at"] or item[0]["created_at"],
                        item[0]["id"]),
                    reverse=sort != "chronological")
        return visible, capped

    @staticmethod
    def _file_item(row, permission):
        item = file_to_dict(row)
        item["my_permission"] = permission
        item["stream_path"] = f"/api/family/files/{row['id']}/download"
        item["thumbnail_path"] = \
            f"/api/family/files/{row['id']}/thumbnail"
        return item

    # -- recuerdos --------------------------------------------------------
    def memories(self, principal, query=None) -> dict:
        query = query or {}
        include_hidden = (query.get("include_hidden") or ["0"])[0] \
            in ("1", "true")
        now = datetime.fromtimestamp(self._now())
        with self.db.connect() as conn:
            prefs = {r["memory_key"]: r["state"] for r in conn.execute(
                "SELECT * FROM memory_preferences WHERE user_id=?",
                (principal.user_id,))}
            out = []
            for definition in memory_definitions(now):
                state = prefs.get(definition["key"], "visible")
                if state == "hidden" and not include_hidden:
                    continue
                rule = validate_rule(definition["rule"])
                visible, capped = self._eval_rule(
                    conn, principal, rule)
                if not visible and state != "hidden":
                    continue
                out.append({
                    **definition, "state": state,
                    "file_count": len(visible),
                    "scanned_capped": capped,
                    "cover_file_id": (visible[0][0]["id"]
                                      if visible else None),
                    "file_ids": [r["id"] for r, _ in visible[:30]],
                    "editable": True,
                    "save_as_smart_album": {
                        "name": definition["title"], "rule": rule},
                })
            out.sort(key=lambda m: (m["state"] != "pinned",
                                    m["state"] == "hidden"))
        return {"memories": out, "generated_at": self._now(),
                "note": "Recuerdos generados de tu biblioteca "
                        "visible; ocúltalos, fíjalos o guárdalos "
                        "como álbum inteligente editable."}

    def memory_files(self, principal, key, query=None) -> dict:
        now = datetime.fromtimestamp(self._now())
        definition = next(
            (d for d in memory_definitions(now) if d["key"] == key),
            None)
        if definition is None:
            raise NotFoundError("Recuerdo no encontrado",
                                code="memory_not_found")
        limit, offset = self._page(query)
        with self.db.connect() as conn:
            visible, capped = self._eval_rule(
                conn, principal, validate_rule(definition["rule"]))
        page = visible[offset:offset + limit]
        return {"memory": {**definition, "file_count": len(visible)},
                "files": [self._file_item(r, p) for r, p in page],
                "count": len(page), "total": len(visible),
                "scanned_capped": capped}

    def set_memory_preference(self, principal, payload, *, ip=""):
        key = str(payload.get("key") or "")
        state = str(payload.get("state") or "")
        valid = {d["key"] for d in memory_definitions(
            datetime.fromtimestamp(self._now()))}
        if key not in valid or state not in (
                "hidden", "pinned", "visible"):
            raise ValidationError("key/state no válidos",
                                  code="invalid_memory_preference")
        with self.db.connect() as conn:
            if state == "visible":
                conn.execute(
                    """DELETE FROM memory_preferences
                       WHERE user_id=? AND memory_key=?""",
                    (principal.user_id, key))
            else:
                conn.execute(
                    """INSERT INTO memory_preferences
                       (user_id,memory_key,state,updated_at)
                       VALUES(?,?,?,?) ON CONFLICT(user_id,memory_key)
                       DO UPDATE SET state=excluded.state,
                       updated_at=excluded.updated_at""",
                    (principal.user_id, key, state, self._now()))
            self._audit(conn, "memory_preference", principal, ip,
                        detail=f"key={key} state={state}")
        return {"key": key, "state": state}

    # -- álbumes inteligentes ---------------------------------------------
    def _smart_dict(self, conn, principal, row, *, with_files=False,
                    limit=200, offset=0):
        rule = validate_rule(json.loads(row["rule_json"] or "{}"))
        overrides = {r["file_id"]: r["action"] for r in conn.execute(
            "SELECT * FROM smart_album_overrides "
            "WHERE smart_album_id=?", (row["id"],))}
        visible, capped = ([], False)
        if row["enabled"]:
            visible, capped = self._eval_rule(
                conn, principal, rule, overrides)
        item = {
            "id": row["id"], "name": row["name"],
            "description": row["description"], "rule": rule,
            "owner_user_id": row["owner_user_id"],
            "space_id": row["space_id"],
            "enabled": bool(row["enabled"]),
            "my_permission": self._entity_permission(
                conn, principal, row, "smart_album"),
            "file_count": len(visible), "scanned_capped": capped,
            "cover_file_id": visible[0][0]["id"] if visible else None,
            "overrides": {"include": sum(
                1 for a in overrides.values() if a == "include"),
                "exclude": sum(
                    1 for a in overrides.values() if a == "exclude")},
            "created_at": row["created_at"],
            "updated_at": row["updated_at"],
        }
        if with_files:
            page = visible[offset:offset + limit]
            item["files"] = [self._file_item(r, p) for r, p in page]
            item["total"] = len(visible)
        return item

    def list_smart_albums(self, principal) -> dict:
        with self.db.connect() as conn:
            rows = conn.execute(
                "SELECT * FROM smart_albums ORDER BY name").fetchall()
            out = [self._smart_dict(conn, principal, row)
                   for row in rows
                   if at_least(self._entity_permission(
                       conn, principal, row, "smart_album"), "view")]
        return {"smart_albums": out, "count": len(out)}

    def create_smart_album(self, principal, payload, *, ip=""):
        name = self._clean_name(payload.get("name"))
        rule = validate_rule(payload.get("rule"))
        description = str(payload.get("description") or "")[:500]
        with self.db.connect() as conn:
            space_id = self._target_space(conn, principal, payload)
            album_id = str(uuid.uuid4())
            ts = self._now()
            conn.execute(
                """INSERT INTO smart_albums
                   (id,name,description,rule_json,owner_user_id,
                    space_id,enabled,created_at,updated_at)
                   VALUES(?,?,?,?,?,?,1,?,?)""",
                (album_id, name, description, json.dumps(rule),
                 principal.user_id, space_id, ts, ts))
            self._audit(conn, "smart_album_create", principal, ip,
                        detail=f"id={album_id} kind={rule['kind']}")
            row = conn.execute(
                "SELECT * FROM smart_albums WHERE id=?",
                (album_id,)).fetchone()
            return {"smart_album": self._smart_dict(
                conn, principal, row)}

    def get_smart_album(self, principal, album_id, query=None):
        limit, offset = self._page(query)
        with self.db.connect() as conn:
            row = self._entity_or_404(
                conn, principal, "smart_albums", "smart_album",
                album_id)
            return {"smart_album": self._smart_dict(
                conn, principal, row, with_files=True,
                limit=limit, offset=offset)}

    def update_smart_album(self, principal, album_id, payload,
                           *, ip=""):
        with self.db.connect() as conn:
            row = self._entity_or_404(
                conn, principal, "smart_albums", "smart_album",
                album_id, needed="edit")
            name = self._clean_name(payload.get("name", row["name"]))
            description = str(payload.get(
                "description", row["description"]))[:500]
            rule = validate_rule(payload.get("rule")) \
                if "rule" in payload else json.loads(row["rule_json"])
            enabled = row["enabled"]
            if "enabled" in payload:
                enabled = 1 if payload["enabled"] else 0
            conn.execute(
                """UPDATE smart_albums SET name=?,description=?,
                   rule_json=?,enabled=?,updated_at=? WHERE id=?""",
                (name, description, json.dumps(rule), enabled,
                 self._now(), album_id))
            self._audit(conn, "smart_album_update", principal, ip,
                        detail=f"id={album_id}")
            row = conn.execute(
                "SELECT * FROM smart_albums WHERE id=?",
                (album_id,)).fetchone()
            return {"smart_album": self._smart_dict(
                conn, principal, row)}

    def delete_smart_album(self, principal, album_id, *, ip=""):
        with self.db.connect() as conn:
            self._entity_or_404(
                conn, principal, "smart_albums", "smart_album",
                album_id, needed="edit")
            conn.execute(
                "DELETE FROM smart_album_overrides "
                "WHERE smart_album_id=?", (album_id,))
            conn.execute("DELETE FROM smart_albums WHERE id=?",
                         (album_id,))
            self._audit(conn, "smart_album_delete", principal, ip,
                        detail=f"id={album_id}")
        return {"deleted": True, "id": album_id,
                "note": "Solo se borra el álbum inteligente; "
                        "ningún archivo se toca."}

    def smart_album_override(self, principal, album_id, payload,
                             *, ip=""):
        file_id = str(payload.get("file_id") or "")
        action = str(payload.get("action") or "")
        if action not in ("include", "exclude", "clear"):
            raise ValidationError("action include|exclude|clear",
                                  code="invalid_override")
        with self.db.connect() as conn:
            self._entity_or_404(
                conn, principal, "smart_albums", "smart_album",
                album_id, needed="edit")
            self._file_or_404(conn, principal, file_id)
            if action == "clear":
                conn.execute(
                    """DELETE FROM smart_album_overrides
                       WHERE smart_album_id=? AND file_id=?""",
                    (album_id, file_id))
            else:
                conn.execute(
                    """INSERT INTO smart_album_overrides
                       (smart_album_id,file_id,action,created_at)
                       VALUES(?,?,?,?)
                       ON CONFLICT(smart_album_id,file_id)
                       DO UPDATE SET action=excluded.action,
                       created_at=excluded.created_at""",
                    (album_id, file_id, action, self._now()))
            self._audit(conn, "smart_album_override", principal, ip,
                        detail=f"id={album_id} action={action}")
            row = conn.execute(
                "SELECT * FROM smart_albums WHERE id=?",
                (album_id,)).fetchone()
            return {"smart_album": self._smart_dict(
                conn, principal, row)}

    def materialize_smart_album(self, principal, album_id, payload,
                                *, ip=""):
        with self.db.connect() as conn:
            row = self._entity_or_404(
                conn, principal, "smart_albums", "smart_album",
                album_id, needed="edit")
            data = self._smart_dict(conn, principal, row,
                                    with_files=True, limit=MAX_PAGE)
            # Todos los visibles (tope de escaneo), no solo la página.
            rule = validate_rule(json.loads(row["rule_json"]))
            overrides = {r["file_id"]: r["action"]
                         for r in conn.execute(
                             "SELECT * FROM smart_album_overrides "
                             "WHERE smart_album_id=?", (album_id,))}
            visible, _ = self._eval_rule(conn, principal, rule,
                                         overrides)
            name = self._clean_name(payload.get("name") or row["name"])
            ts = self._now()
            new_id = str(uuid.uuid4())
            conn.execute(
                """INSERT INTO albums
                   (id,name,created_at,updated_at,template,description,
                    accent,cover_mode,chosen_cover_file_id,sort_order,
                    owner_user_id,space_id)
                   VALUES(?,?,?,?, 'minimal',?,'default','auto',NULL,
                          'reverse_chronological',?,?)""",
                (new_id, name, ts, ts, row["description"],
                 principal.user_id, row["space_id"]))
            for position, (file_row, _) in enumerate(visible):
                conn.execute(
                    """INSERT OR IGNORE INTO album_files
                       (album_id,file_id,added_at,position)
                       VALUES(?,?,?,?)""",
                    (new_id, file_row["id"], ts, position))
            self._audit(conn, "smart_album_materialize", principal,
                        ip, detail=f"id={album_id} files={len(visible)}")
        return {"album_id": new_id, "name": name,
                "file_count": len(visible),
                "smart_album_id": album_id}

    # -- personas opt-in solo locales -------------------------------------
    def _people_enabled(self, conn) -> bool:
        row = conn.execute(
            "SELECT enabled FROM people_settings WHERE id=1").fetchone()
        return bool(row and row["enabled"])

    def people_status(self, principal) -> dict:
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM people_settings WHERE id=1").fetchone()
            enabled = bool(row and row["enabled"])
            people = conn.execute(
                "SELECT COUNT(*) c FROM people").fetchone()["c"]
            tagged = conn.execute(
                "SELECT COUNT(*) c FROM person_files").fetchone()["c"]
        return {
            "enabled": enabled, "available": True, "opt_in": True,
            "local_only": True, "biometric_upload": False,
            "templates_stored": 0, "recognition": False,
            "detection": "client_local_only",
            "consent_at": (row["consent_at"] if row and
                           "consent_at" in row.keys() else None),
            "people_count": people, "tagged_files": tagged,
            "reason": "Personas manuales opt-in: desactivado por "
                      "defecto, sin reconocimiento ni plantillas, "
                      "nada sale de este nodo ni entra en copias. "
                      "La detección de caras, si la usas, ocurre "
                      "solo en tu móvil cliente.",
        }

    def people_enable(self, principal, payload, *, ip=""):
        _reject_biometric(payload)
        if not principal.is_admin:
            raise ForbiddenError(
                "Solo el administrador activa Personas",
                code="admin_required")
        if payload.get("consent") is not True or \
                payload.get("local_only") is not True:
            raise ValidationError(
                "Hace falta consentimiento explícito y aceptar "
                "solo-local (consent=true, local_only=true)",
                code="people_consent_required")
        with self.db.connect() as conn:
            conn.execute(
                """INSERT INTO people_settings
                   (id,enabled,updated_at,local_only,consent_at)
                   VALUES(1,1,?,1,?)
                   ON CONFLICT(id) DO UPDATE SET enabled=1,
                   local_only=1, consent_at=excluded.consent_at,
                   updated_at=excluded.updated_at""",
                (self._now(), self._now()))
            self._audit(conn, "people_enabled", principal, ip)
        return self.people_status(principal)

    def people_disable(self, principal, *, ip=""):
        if not principal.is_admin:
            raise ForbiddenError(
                "Solo el administrador desactiva Personas",
                code="admin_required")
        with self.db.connect() as conn:
            conn.execute(
                """INSERT INTO people_settings
                   (id,enabled,updated_at,local_only)
                   VALUES(1,0,?,1) ON CONFLICT(id) DO UPDATE SET
                   enabled=0, updated_at=excluded.updated_at""",
                (self._now(),))
            self._audit(conn, "people_disabled", principal, ip)
        return self.people_status(principal)

    def people_erase(self, principal, payload=None, *, ip=""):
        payload = payload or {}
        scope = str(payload.get("scope") or
                    ("all" if principal.is_admin else "mine"))
        if scope not in ("all", "mine"):
            raise ValidationError("scope all|mine",
                                  code="invalid_scope")
        if scope == "all" and not principal.is_admin:
            raise ForbiddenError("Solo el administrador borra todo",
                                 code="admin_required")
        with self.db.connect() as conn:
            if scope == "all":
                tagged = conn.execute(
                    "SELECT COUNT(*) c FROM person_files"
                ).fetchone()["c"]
                people = conn.execute(
                    "SELECT COUNT(*) c FROM people").fetchone()["c"]
                conn.execute("DELETE FROM person_files")
                conn.execute("DELETE FROM people")
                conn.execute(
                    """INSERT INTO people_settings
                       (id,enabled,updated_at,local_only,consent_at)
                       VALUES(1,0,?,1,NULL)
                       ON CONFLICT(id) DO UPDATE SET enabled=0,
                       consent_at=NULL,
                       updated_at=excluded.updated_at""",
                    (self._now(),))
            else:
                ids = [r["id"] for r in conn.execute(
                    "SELECT id FROM people WHERE owner_user_id=?",
                    (principal.user_id,))]
                tagged = 0
                for person_id in ids:
                    tagged += conn.execute(
                        "SELECT COUNT(*) c FROM person_files "
                        "WHERE person_id=?",
                        (person_id,)).fetchone()["c"]
                    conn.execute(
                        "DELETE FROM person_files WHERE person_id=?",
                        (person_id,))
                conn.execute(
                    "DELETE FROM people WHERE owner_user_id=?",
                    (principal.user_id,))
                people = len(ids)
            self._audit(conn, "people_data_erased", principal, ip,
                        detail=f"scope={scope}")
        status = self.people_status(principal)
        return {"erased": True, "scope": scope,
                "people_deleted": people, "tags_deleted": tagged,
                "templates_stored": 0, **status}

    def _require_people(self, conn):
        if not self._people_enabled(conn):
            raise ConflictError(
                "Personas está desactivado (opt-in). Actívalo en "
                "Ajustes si quieres marcar personas a mano.",
                code="people_disabled")

    def _person_dict(self, conn, principal, row, with_files=False,
                     limit=200, offset=0):
        rows = conn.execute(
            """SELECT f.*, pf.source AS person_source,
                      pf.box_json AS person_box
               FROM person_files pf JOIN files f ON f.id=pf.file_id
               WHERE pf.person_id=? AND f.deleted_at IS NULL
               ORDER BY COALESCE(f.taken_at,f.created_at) DESC""",
            (row["id"],)).fetchall()
        visible = self._visible(conn, principal, rows)
        item = {
            "id": row["id"], "name": row["name"],
            "owner_user_id": row["owner_user_id"],
            "space_id": row["space_id"],
            "cover_file_id": row["cover_file_id"] or (
                visible[0][0]["id"] if visible else None),
            "file_count": len(visible),
            "my_permission": self._entity_permission(
                conn, principal, row, "person"),
            "created_at": row["created_at"],
            "updated_at": row["updated_at"],
        }
        if with_files:
            page = visible[offset:offset + limit]
            item["files"] = []
            for file_row, permission in page:
                entry = self._file_item(file_row, permission)
                entry["person_source"] = file_row["person_source"]
                entry["box"] = json.loads(file_row["person_box"]) \
                    if file_row["person_box"] else None
                item["files"].append(entry)
            item["total"] = len(visible)
        return item

    def list_people(self, principal) -> dict:
        with self.db.connect() as conn:
            self._require_people(conn)
            rows = conn.execute(
                "SELECT * FROM people ORDER BY name").fetchall()
            out = [self._person_dict(conn, principal, row)
                   for row in rows
                   if at_least(self._entity_permission(
                       conn, principal, row, "person"), "view")]
        return {"people": out, "count": len(out),
                "local_only": True, "templates_stored": 0}

    def create_person(self, principal, payload, *, ip=""):
        _reject_biometric(payload)
        name = self._clean_name(payload.get("name"), "Nombre")
        with self.db.connect() as conn:
            self._require_people(conn)
            space_id = self._target_space(conn, principal, payload)
            person_id = str(uuid.uuid4())
            ts = self._now()
            conn.execute(
                """INSERT INTO people
                   (id,name,owner_user_id,space_id,cover_file_id,
                    created_at,updated_at) VALUES(?,?,?,?,NULL,?,?)""",
                (person_id, name, principal.user_id, space_id, ts, ts))
            self._audit(conn, "person_create", principal, ip,
                        detail=f"id={person_id}")
            row = conn.execute("SELECT * FROM people WHERE id=?",
                               (person_id,)).fetchone()
            return {"person": self._person_dict(conn, principal, row)}

    def get_person(self, principal, person_id, query=None):
        limit, offset = self._page(query)
        with self.db.connect() as conn:
            self._require_people(conn)
            row = self._entity_or_404(conn, principal, "people",
                                      "person", person_id)
            return {"person": self._person_dict(
                conn, principal, row, with_files=True,
                limit=limit, offset=offset)}

    def update_person(self, principal, person_id, payload, *, ip=""):
        _reject_biometric(payload)
        with self.db.connect() as conn:
            self._require_people(conn)
            row = self._entity_or_404(conn, principal, "people",
                                      "person", person_id,
                                      needed="edit")
            name = self._clean_name(payload.get("name", row["name"]))
            cover = payload.get("cover_file_id",
                                row["cover_file_id"])
            if cover:
                self._file_or_404(conn, principal, str(cover))
            conn.execute(
                "UPDATE people SET name=?,cover_file_id=?,"
                "updated_at=? WHERE id=?",
                (name, cover or None, self._now(), person_id))
            self._audit(conn, "person_update", principal, ip,
                        detail=f"id={person_id}")
            row = conn.execute("SELECT * FROM people WHERE id=?",
                               (person_id,)).fetchone()
            return {"person": self._person_dict(conn, principal, row)}

    def delete_person(self, principal, person_id, *, ip=""):
        with self.db.connect() as conn:
            self._require_people(conn)
            self._entity_or_404(conn, principal, "people", "person",
                                person_id, needed="edit")
            conn.execute("DELETE FROM person_files WHERE person_id=?",
                         (person_id,))
            conn.execute("DELETE FROM people WHERE id=?",
                         (person_id,))
            self._audit(conn, "person_delete", principal, ip,
                        detail=f"id={person_id}")
        return {"deleted": True, "id": person_id,
                "note": "Se borran el nombre y las marcas; "
                        "ninguna foto se toca."}

    @staticmethod
    def _validate_box(raw):
        if raw is None:
            return None
        if not isinstance(raw, dict):
            raise ValidationError("box debe ser {x,y,w,h}",
                                  code="invalid_box")
        try:
            box = {k: float(raw[k]) for k in ("x", "y", "w", "h")}
        except (KeyError, TypeError, ValueError):
            raise ValidationError("box debe ser {x,y,w,h}",
                                  code="invalid_box")
        if not (0 <= box["x"] <= 1 and 0 <= box["y"] <= 1
                and 0 < box["w"] <= 1 and 0 < box["h"] <= 1
                and box["x"] + box["w"] <= 1.001
                and box["y"] + box["h"] <= 1.001):
            raise ValidationError("box fuera de la imagen",
                                  code="invalid_box")
        return {k: round(v, 4) for k, v in box.items()}

    def person_tag_file(self, principal, person_id, payload, *,
                        ip=""):
        _reject_biometric(payload)
        file_id = str(payload.get("file_id") or "")
        source = str(payload.get("source") or "manual")
        if source not in ("manual", "local_face"):
            raise ValidationError("source manual|local_face",
                                  code="invalid_source")
        box = self._validate_box(payload.get("box"))
        with self.db.connect() as conn:
            self._require_people(conn)
            self._entity_or_404(conn, principal, "people", "person",
                                person_id, needed="edit")
            self._file_or_404(conn, principal, file_id)
            conn.execute(
                """INSERT INTO person_files
                   (person_id,file_id,source,box_json,created_at)
                   VALUES(?,?,?,?,?)
                   ON CONFLICT(person_id,file_id) DO UPDATE SET
                   source=excluded.source, box_json=excluded.box_json""",
                (person_id, file_id, source,
                 json.dumps(box) if box else None, self._now()))
            conn.execute(
                "UPDATE people SET updated_at=? WHERE id=?",
                (self._now(), person_id))
            self._audit(conn, "person_tag", principal, ip,
                        detail=f"id={person_id} source={source}")
            row = conn.execute("SELECT * FROM people WHERE id=?",
                               (person_id,)).fetchone()
            return {"person": self._person_dict(conn, principal, row)}

    def person_untag_file(self, principal, person_id, payload, *,
                          ip=""):
        file_id = str(payload.get("file_id") or "")
        with self.db.connect() as conn:
            self._require_people(conn)
            self._entity_or_404(conn, principal, "people", "person",
                                person_id, needed="edit")
            conn.execute(
                """DELETE FROM person_files
                   WHERE person_id=? AND file_id=?""",
                (person_id, file_id))
            self._audit(conn, "person_untag", principal, ip,
                        detail=f"id={person_id}")
            row = conn.execute("SELECT * FROM people WHERE id=?",
                               (person_id,)).fetchone()
            return {"person": self._person_dict(conn, principal, row)}

    # -- música -------------------------------------------------------------
    def _ensure_metadata(self, conn, rows, budget=100):
        """Tags derivados por SHA; extracción acotada por petición."""
        out = {}
        extracted = 0
        for row in rows:
            sha = row["sha256"]
            if sha in out:
                continue
            cached = conn.execute(
                "SELECT * FROM media_metadata WHERE sha256=?",
                (sha,)).fetchone()
            if cached is not None:
                out[sha] = dict(cached)
                continue
            if extracted >= budget:
                out[sha] = None
                continue
            extracted += 1
            path = Path(row["object_path"] or "")
            tags, _cover = read_audio_tags(
                path, name=row["name"], mime=row["mime"])
            conn.execute(
                """INSERT OR REPLACE INTO media_metadata
                   (sha256,title,artist,album,album_artist,track_no,
                    disc_no,year,genre,duration_ms,has_cover,
                    cover_mime,source,updated_at)
                   VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                (sha, tags["title"], tags["artist"], tags["album"],
                 tags["album_artist"], tags["track_no"],
                 tags["disc_no"], tags["year"], tags["genre"],
                 tags["duration_ms"] or row["duration_ms"],
                 1 if tags["has_cover"] else 0, tags["cover_mime"],
                 tags["source"], self._now()))
            out[sha] = {**tags, "sha256": sha,
                        "has_cover": 1 if tags["has_cover"] else 0}
        return out

    def _track_item(self, conn, principal, row, permission, meta):
        item = self._file_item(row, permission)
        meta = meta or {}
        item.update({
            "title": meta.get("title") or Path(row["name"]).stem,
            "artist": meta.get("artist") or "",
            "album": meta.get("album") or "",
            "album_artist": meta.get("album_artist") or "",
            "track_no": meta.get("track_no"),
            "disc_no": meta.get("disc_no"),
            "year": meta.get("year"),
            "genre": meta.get("genre") or "",
            "duration_ms": meta.get("duration_ms") or
            row["duration_ms"],
            "has_cover": bool(meta.get("has_cover")),
            "cover_path": (f"/api/family/experience/music/tracks/"
                           f"{row['id']}/cover"
                           if meta.get("has_cover") else None),
        })
        play = conn.execute(
            """SELECT * FROM music_plays
               WHERE user_id=? AND file_id=?""",
            (principal.user_id, row["id"])).fetchone()
        item["play_count"] = play["play_count"] if play else 0
        item["last_played_at"] = play["last_played_at"] if play \
            else None
        item["last_position_ms"] = play["last_position_ms"] if play \
            else 0
        return item

    def _audio_rows(self, conn, principal):
        rows = conn.execute(
            """SELECT * FROM files WHERE deleted_at IS NULL
               AND (mime LIKE 'audio/%' OR lower(name) LIKE '%.mp3'
                    OR lower(name) LIKE '%.m4a'
                    OR lower(name) LIKE '%.flac'
                    OR lower(name) LIKE '%.ogg'
                    OR lower(name) LIKE '%.opus'
                    OR lower(name) LIKE '%.wav'
                    OR lower(name) LIKE '%.aac')
               ORDER BY lower(name) LIMIT ?""",
            (MAX_SCAN,)).fetchall()
        return [(r, p) for r, p in self._visible(conn, principal, rows)
                if is_audio(r["name"], r["mime"])]

    def music_library(self, principal, query=None) -> dict:
        self._require_service(principal, "musica")
        query = query or {}
        limit, offset = self._page(query)
        q = ((query.get("q") or [""])[0] or "").strip().lower()
        artist = ((query.get("artist") or [""])[0] or "").lower()
        album = ((query.get("album") or [""])[0] or "").lower()
        genre = ((query.get("genre") or [""])[0] or "").lower()
        sort = (query.get("sort") or ["artist"])[0]
        with self.db.connect() as conn:
            visible = self._audio_rows(conn, principal)
            metas = self._ensure_metadata(
                conn, [r for r, _ in visible])
            tracks = [self._track_item(conn, principal, r, p,
                                       metas.get(r["sha256"]))
                      for r, p in visible]

            def matches(track):
                haystack = " ".join(str(track[k]) for k in (
                    "name", "title", "artist", "album", "genre")
                ).lower()
                return (not q or q in haystack) and \
                    (not artist or track["artist"].lower() == artist) \
                    and (not album
                         or track["album"].lower() == album) \
                    and (not genre
                         or track["genre"].lower() == genre)

            tracks = [t for t in tracks if matches(t)]
            if sort == "title":
                tracks.sort(key=lambda t: t["title"].lower())
            elif sort == "album":
                tracks.sort(key=lambda t: (
                    t["album"].lower(), t["disc_no"] or 0,
                    t["track_no"] or 0, t["title"].lower()))
            elif sort == "recent":
                tracks.sort(key=lambda t: -t["created_at"])
            elif sort == "plays":
                tracks.sort(key=lambda t: (-t["play_count"],
                                           t["title"].lower()))
            else:
                tracks.sort(key=lambda t: (
                    (t["album_artist"] or t["artist"]).lower(),
                    t["album"].lower(), t["disc_no"] or 0,
                    t["track_no"] or 0, t["title"].lower()))
            groups = {}
            for key, field in (("artists", "artist"),
                               ("albums", "album"),
                               ("genres", "genre")):
                counts: dict[str, int] = {}
                for track in tracks:
                    value = track[field] or "Sin clasificar"
                    counts[value] = counts.get(value, 0) + 1
                groups[key] = [{"name": name, "track_count": count}
                               for name, count in sorted(
                                   counts.items(),
                                   key=lambda kv: kv[0].lower())]
            page = tracks[offset:offset + limit]
            return {"tracks": page, "count": len(page),
                    "total": len(tracks),
                    "total_bytes": sum(t["size"] for t in tracks),
                    **groups}

    def music_cover(self, principal, file_id):
        self._require_service(principal, "musica")
        with self.db.connect() as conn:
            row = self._file_or_404(conn, principal, file_id)
            if not is_audio(row["name"], row["mime"]):
                raise NotFoundError("No es una pista de audio",
                                    code="not_audio")
            path = Path(row["object_path"] or "")
            _tags, cover = read_audio_tags(
                path, name=row["name"], mime=row["mime"])
        if not cover:
            raise NotFoundError("Sin carátula incrustada",
                                code="cover_not_found")
        mime = "image/png" if cover[:8] == b"\x89PNG\r\n\x1a\n" \
            else "image/jpeg"
        return cover, mime

    def _playlist_dict(self, conn, principal, row, with_tracks=False):
        rows = conn.execute(
            """SELECT f.*, i.position AS item_position
               FROM music_playlist_items i
               JOIN files f ON f.id=i.file_id
               WHERE i.playlist_id=? AND f.deleted_at IS NULL
               ORDER BY i.position, i.added_at""",
            (row["id"],)).fetchall()
        visible = self._visible(conn, principal, rows)
        item = {
            "id": row["id"], "name": row["name"],
            "owner_user_id": row["owner_user_id"],
            "space_id": row["space_id"],
            "track_count": len(visible),
            "hidden_count": len(rows) - len(visible),
            "total_bytes": sum(r["size"] for r, _ in visible),
            "cover_file_id": visible[0][0]["id"] if visible else None,
            "my_permission": self._entity_permission(
                conn, principal, row, "playlist"),
            "created_at": row["created_at"],
            "updated_at": row["updated_at"],
        }
        if with_tracks:
            metas = self._ensure_metadata(conn, [r for r, _ in visible])
            item["tracks"] = [
                self._track_item(conn, principal, r, p,
                                 metas.get(r["sha256"]))
                for r, p in visible]
        return item

    def list_playlists(self, principal) -> dict:
        self._require_service(principal, "musica")
        with self.db.connect() as conn:
            rows = conn.execute(
                "SELECT * FROM music_playlists ORDER BY name"
            ).fetchall()
            out = [self._playlist_dict(conn, principal, row)
                   for row in rows
                   if at_least(self._entity_permission(
                       conn, principal, row, "playlist"), "view")]
        return {"playlists": out, "count": len(out)}

    def create_playlist(self, principal, payload, *, ip=""):
        self._require_service(principal, "musica", "upload")
        name = self._clean_name(payload.get("name"), "Nombre")
        with self.db.connect() as conn:
            space_id = self._target_space(conn, principal, payload)
            playlist_id = str(uuid.uuid4())
            ts = self._now()
            conn.execute(
                """INSERT INTO music_playlists
                   (id,name,owner_user_id,space_id,created_at,
                    updated_at) VALUES(?,?,?,?,?,?)""",
                (playlist_id, name, principal.user_id, space_id,
                 ts, ts))
            self._audit(conn, "playlist_create", principal, ip,
                        detail=f"id={playlist_id}")
            row = conn.execute(
                "SELECT * FROM music_playlists WHERE id=?",
                (playlist_id,)).fetchone()
            return {"playlist": self._playlist_dict(
                conn, principal, row)}

    def get_playlist(self, principal, playlist_id):
        self._require_service(principal, "musica")
        with self.db.connect() as conn:
            row = self._entity_or_404(
                conn, principal, "music_playlists", "playlist",
                playlist_id)
            return {"playlist": self._playlist_dict(
                conn, principal, row, with_tracks=True)}

    def update_playlist(self, principal, playlist_id, payload, *,
                        ip=""):
        self._require_service(principal, "musica", "upload")
        with self.db.connect() as conn:
            row = self._entity_or_404(
                conn, principal, "music_playlists", "playlist",
                playlist_id, needed="edit")
            name = self._clean_name(payload.get("name", row["name"]))
            conn.execute(
                "UPDATE music_playlists SET name=?,updated_at=? "
                "WHERE id=?", (name, self._now(), playlist_id))
            if "ordered_file_ids" in payload:
                ordered = payload.get("ordered_file_ids") or []
                if not isinstance(ordered, list) or \
                        len(ordered) > MAX_QUEUE:
                    raise ValidationError("ordered_file_ids no válido",
                                          code="invalid_order")
                for position, file_id in enumerate(ordered):
                    conn.execute(
                        """UPDATE music_playlist_items SET position=?
                           WHERE playlist_id=? AND file_id=?""",
                        (position, playlist_id, str(file_id)))
            self._audit(conn, "playlist_update", principal, ip,
                        detail=f"id={playlist_id}")
            row = conn.execute(
                "SELECT * FROM music_playlists WHERE id=?",
                (playlist_id,)).fetchone()
            return {"playlist": self._playlist_dict(
                conn, principal, row, with_tracks=True)}

    def delete_playlist(self, principal, playlist_id, *, ip=""):
        self._require_service(principal, "musica", "upload")
        with self.db.connect() as conn:
            self._entity_or_404(
                conn, principal, "music_playlists", "playlist",
                playlist_id, needed="edit")
            conn.execute(
                "DELETE FROM music_playlist_items WHERE playlist_id=?",
                (playlist_id,))
            conn.execute("DELETE FROM music_playlists WHERE id=?",
                         (playlist_id,))
            self._audit(conn, "playlist_delete", principal, ip,
                        detail=f"id={playlist_id}")
        return {"deleted": True, "id": playlist_id}

    def playlist_add(self, principal, playlist_id, payload, *, ip=""):
        self._require_service(principal, "musica", "upload")
        file_ids = payload.get("file_ids") or (
            [payload["file_id"]] if payload.get("file_id") else [])
        if not isinstance(file_ids, list) or not file_ids or \
                len(file_ids) > MAX_QUEUE:
            raise ValidationError("file_ids obligatorio",
                                  code="invalid_files")
        with self.db.connect() as conn:
            self._entity_or_404(
                conn, principal, "music_playlists", "playlist",
                playlist_id, needed="edit")
            base = conn.execute(
                """SELECT COALESCE(MAX(position),-1) m
                   FROM music_playlist_items WHERE playlist_id=?""",
                (playlist_id,)).fetchone()["m"]
            added = 0
            for file_id in file_ids:
                row = self._file_or_404(conn, principal, str(file_id))
                if not is_audio(row["name"], row["mime"]):
                    raise ValidationError(
                        "Solo pistas de audio en una playlist",
                        code="not_audio")
                cursor = conn.execute(
                    """INSERT OR IGNORE INTO music_playlist_items
                       (playlist_id,file_id,position,added_at)
                       VALUES(?,?,?,?)""",
                    (playlist_id, row["id"], base + 1 + added,
                     self._now()))
                added += cursor.rowcount
            conn.execute(
                "UPDATE music_playlists SET updated_at=? WHERE id=?",
                (self._now(), playlist_id))
            self._audit(conn, "playlist_add", principal, ip,
                        detail=f"id={playlist_id} added={added}")
            row = conn.execute(
                "SELECT * FROM music_playlists WHERE id=?",
                (playlist_id,)).fetchone()
            return {"playlist": self._playlist_dict(
                conn, principal, row, with_tracks=True),
                "added": added}

    def playlist_remove(self, principal, playlist_id, payload, *,
                        ip=""):
        self._require_service(principal, "musica", "upload")
        file_id = str(payload.get("file_id") or "")
        with self.db.connect() as conn:
            self._entity_or_404(
                conn, principal, "music_playlists", "playlist",
                playlist_id, needed="edit")
            conn.execute(
                """DELETE FROM music_playlist_items
                   WHERE playlist_id=? AND file_id=?""",
                (playlist_id, file_id))
            self._audit(conn, "playlist_remove", principal, ip,
                        detail=f"id={playlist_id}")
            row = conn.execute(
                "SELECT * FROM music_playlists WHERE id=?",
                (playlist_id,)).fetchone()
            return {"playlist": self._playlist_dict(
                conn, principal, row, with_tracks=True)}

    def music_queue(self, principal, query=None) -> dict:
        self._require_service(principal, "musica")
        device_id = principal.device_id or (
            ((query or {}).get("device_id") or [""])[0])
        with self.db.connect() as conn:
            row = conn.execute(
                """SELECT * FROM music_queue_state
                   WHERE user_id=? AND device_id=?""",
                (principal.user_id, device_id or "")).fetchone()
            if row is None:
                return {"queue": {"file_ids": [], "tracks": [],
                                  "current_index": 0,
                                  "position_ms": 0, "shuffle": False,
                                  "repeat_mode": "off",
                                  "device_id": device_id or ""}}
            file_ids = json.loads(row["queue_json"] or "[]")
            tracks = []
            for file_id in file_ids:
                file_row = conn.execute(
                    "SELECT * FROM files WHERE id=? "
                    "AND deleted_at IS NULL", (file_id,)).fetchone()
                if file_row is None:
                    continue
                permission = self.family.file_permission(
                    conn, principal, file_row)
                if at_least(permission, "view"):
                    metas = self._ensure_metadata(conn, [file_row])
                    tracks.append(self._track_item(
                        conn, principal, file_row, permission,
                        metas.get(file_row["sha256"])))
            return {"queue": {
                "file_ids": [t["id"] for t in tracks],
                "tracks": tracks,
                "current_index": min(row["current_index"],
                                     max(0, len(tracks) - 1)),
                "position_ms": row["position_ms"],
                "shuffle": bool(row["shuffle"]),
                "repeat_mode": row["repeat_mode"],
                "device_id": row["device_id"],
                "updated_at": row["updated_at"]}}

    def set_music_queue(self, principal, payload, *, ip=""):
        self._require_service(principal, "musica", "upload")
        file_ids = payload.get("file_ids") or []
        if not isinstance(file_ids, list) or len(file_ids) > MAX_QUEUE:
            raise ValidationError("file_ids no válido",
                                  code="invalid_queue")
        repeat = str(payload.get("repeat_mode") or "off")
        if repeat not in ("off", "all", "one"):
            raise ValidationError("repeat_mode off|all|one",
                                  code="invalid_queue")
        device_id = principal.device_id or str(
            payload.get("device_id") or "")
        with self.db.connect() as conn:
            visible_ids = []
            for file_id in file_ids:
                row = conn.execute(
                    "SELECT * FROM files WHERE id=? "
                    "AND deleted_at IS NULL",
                    (str(file_id),)).fetchone()
                if row is not None and is_audio(row["name"],
                                                row["mime"]) and \
                        at_least(self.family.file_permission(
                            conn, principal, row), "view"):
                    visible_ids.append(row["id"])
            try:
                index = int(payload.get("current_index") or 0)
                position = int(payload.get("position_ms") or 0)
            except (TypeError, ValueError):
                raise ValidationError("índice/posición no válidos",
                                      code="invalid_queue")
            index = max(0, min(index, max(0, len(visible_ids) - 1)))
            conn.execute(
                """INSERT INTO music_queue_state
                   (user_id,device_id,queue_json,current_index,
                    position_ms,shuffle,repeat_mode,updated_at)
                   VALUES(?,?,?,?,?,?,?,?)
                   ON CONFLICT(user_id,device_id) DO UPDATE SET
                   queue_json=excluded.queue_json,
                   current_index=excluded.current_index,
                   position_ms=excluded.position_ms,
                   shuffle=excluded.shuffle,
                   repeat_mode=excluded.repeat_mode,
                   updated_at=excluded.updated_at""",
                (principal.user_id, device_id or "",
                 json.dumps(visible_ids), index, max(0, position),
                 1 if payload.get("shuffle") else 0, repeat,
                 self._now()))
            self._audit(conn, "music_queue_set", principal, ip,
                        detail=f"tracks={len(visible_ids)}")
        return self.music_queue(
            principal, {"device_id": [device_id or ""]})

    def music_played(self, principal, payload, *, ip=""):
        self._require_service(principal, "musica", "upload")
        file_id = str(payload.get("file_id") or "")
        try:
            position = max(0, int(payload.get("position_ms") or 0))
        except (TypeError, ValueError):
            position = 0
        with self.db.connect() as conn:
            row = self._file_or_404(conn, principal, file_id)
            if not is_audio(row["name"], row["mime"]):
                raise ValidationError("No es audio", code="not_audio")
            conn.execute(
                """INSERT INTO music_plays
                   (user_id,file_id,play_count,last_played_at,
                    last_position_ms) VALUES(?,?,1,?,?)
                   ON CONFLICT(user_id,file_id) DO UPDATE SET
                   play_count=play_count+1,
                   last_played_at=excluded.last_played_at,
                   last_position_ms=excluded.last_position_ms""",
                (principal.user_id, file_id, self._now(), position))
            play = conn.execute(
                """SELECT * FROM music_plays
                   WHERE user_id=? AND file_id=?""",
                (principal.user_id, file_id)).fetchone()
        return {"file_id": file_id,
                "play_count": play["play_count"],
                "last_played_at": play["last_played_at"],
                "last_position_ms": play["last_position_ms"]}

    def music_offline_manifest(self, principal, query=None) -> dict:
        self._require_service(principal, "musica")
        query = query or {}
        playlist_id = (query.get("playlist_id") or [None])[0]
        with self.db.connect() as conn:
            if playlist_id:
                row = self._entity_or_404(
                    conn, principal, "music_playlists", "playlist",
                    playlist_id)
                data = self._playlist_dict(
                    conn, principal, row, with_tracks=True)
                tracks = data["tracks"]
            else:
                visible = self._audio_rows(conn, principal)
                metas = self._ensure_metadata(
                    conn, [r for r, _ in visible])
                tracks = [self._track_item(
                    conn, principal, r, p, metas.get(r["sha256"]))
                    for r, p in visible]
                tracks.sort(key=lambda t: (-t["play_count"],
                                           -t["created_at"]))
                tracks = tracks[:200]
        return {"tracks": tracks, "count": len(tracks),
                "total_bytes": sum(t["size"] for t in tracks),
                "note": "Descarga offline en la app (caché privada "
                        "verificada por SHA-256); no es copia de "
                        "seguridad."}

    # -- documentos ---------------------------------------------------------
    def _document_rows(self, conn, principal):
        rows = conn.execute(
            """SELECT * FROM files WHERE deleted_at IS NULL
               AND (mime LIKE 'text/%'
                    OR mime LIKE 'application/pdf'
                    OR mime LIKE 'application/msword'
                    OR mime LIKE 'application/vnd.openxmlformats%'
                    OR mime LIKE 'application/vnd.ms-%'
                    OR mime LIKE 'application/vnd.oasis%'
                    OR mime LIKE 'application/rtf'
                    OR lower(name) LIKE '%.pdf'
                    OR lower(name) LIKE '%.docx'
                    OR lower(name) LIKE '%.xlsx'
                    OR lower(name) LIKE '%.pptx'
                    OR lower(name) LIKE '%.odt'
                    OR lower(name) LIKE '%.md'
                    OR lower(name) LIKE '%.txt'
                    OR lower(name) LIKE '%.csv'
                    OR lower(name) LIKE '%.rtf')
               ORDER BY COALESCE(taken_at,created_at) DESC LIMIT ?""",
            (MAX_SCAN,)).fetchall()
        return [(r, p) for r, p in self._visible(conn, principal, rows)
                if is_document(r["name"], r["mime"])]

    def _document_item(self, conn, principal, row, permission):
        item = self._file_item(row, permission)
        item["editable"] = is_text_editable(row["name"], row["mime"])
        item["kind"] = Path(row["name"]).suffix.lower().lstrip(".") \
            or row["mime"]
        item["preview_path"] = (
            f"/api/family/experience/documents/{row['id']}/preview")
        item["bookmarks"] = [dict(r) for r in conn.execute(
            """SELECT page,note,updated_at FROM document_bookmarks
               WHERE user_id=? AND file_id=? ORDER BY page""",
            (principal.user_id, row["id"]))]
        return item

    def documents_library(self, principal, query=None) -> dict:
        self._require_service(principal, "documentos")
        query = query or {}
        limit, offset = self._page(query)
        q = ((query.get("q") or [""])[0] or "").strip().lower()
        sort = (query.get("sort") or ["recent"])[0]
        with self.db.connect() as conn:
            visible = self._document_rows(conn, principal)
            docs = [self._document_item(conn, principal, r, p)
                    for r, p in visible
                    if not q or q in r["name"].lower()
                    or q in (r["folder"] or "").lower()]
            if sort == "name":
                docs.sort(key=lambda d: d["name"].lower())
            elif sort == "size":
                docs.sort(key=lambda d: -d["size"])
            page = docs[offset:offset + limit]
            return {"documents": page, "count": len(page),
                    "total": len(docs),
                    "total_bytes": sum(d["size"] for d in docs)}

    def _object_path(self, row) -> Path:
        path = Path(row["object_path"] or "")
        if path.is_file():
            return path
        if self.cluster is not None:
            ensured = self.cluster.ensure_object(
                row["sha256"], int(row["size"]))
            if ensured is not None:
                return Path(ensured)
        raise NotFoundError(
            "El objeto no está en este nodo ahora mismo",
            code="object_not_present")

    def document_preview(self, principal, file_id) -> dict:
        self._require_service(principal, "documentos")
        with self.db.connect() as conn:
            row = self._file_or_404(conn, principal, file_id)
            if not is_document(row["name"], row["mime"]):
                raise NotFoundError("No es un documento",
                                    code="not_document")
            permission = self.family.file_permission(
                conn, principal, row)
            item = self._document_item(conn, principal, row,
                                       permission)
            ocr = conn.execute(
                """SELECT body FROM analysis_results
                   WHERE sha256=? AND kind='ocr' AND body IS NOT NULL
                   ORDER BY updated_at DESC LIMIT 1""",
                (row["sha256"],)).fetchone()
        extracted = extract_document_text(
            self._object_path(row), name=row["name"], mime=row["mime"])
        if not extracted["text"] and ocr and ocr["body"]:
            extracted = {"text": ocr["body"][:256 * 1024],
                         "truncated": len(ocr["body"]) > 256 * 1024,
                         "editable": item["editable"],
                         "source": "ocr_local"}
        return {"document": item, **extracted,
                "can_edit": bool(item["editable"]
                                 and at_least(permission, "edit")),
                "base_sha256": row["sha256"],
                "version_no": row["version_no"]}

    def document_edit(self, principal, file_id, payload, *, ip=""):
        self._require_service(principal, "documentos", "upload")
        content = payload.get("content")
        if not isinstance(content, str):
            raise ValidationError("content obligatorio",
                                  code="invalid_content")
        data = content.encode("utf-8")
        if len(data) > MAX_DOC_EDIT:
            raise PayloadTooLargeError(
                "Edición ligera máx. 1 MiB de texto",
                code="document_edit_too_large")
        if self.versions is None:
            raise ConflictError("Versiones no disponibles",
                                code="versions_unavailable")
        with self.storage.mutation_lock, self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            row = self._file_or_404(conn, principal, file_id,
                                    needed="edit")
            if not is_text_editable(row["name"], row["mime"]):
                raise ConflictError(
                    "Solo se editan documentos de texto "
                    "(txt/md/csv/json/log); el resto se ve y se "
                    "descarga, o se sustituye por una versión nueva",
                    code="document_not_editable")
            base = str(payload.get("base_sha256") or "")
            if base and base != row["sha256"]:
                raise ConflictError(
                    "El documento cambió desde que lo abriste; "
                    "recarga antes de guardar",
                    code="document_conflict",
                    current_sha256=row["sha256"])
            sha = hashlib.sha256(data).hexdigest()
            if sha == row["sha256"]:
                return {"document": self._document_item(
                    conn, principal, row, "edit"),
                    "changed": False, "version_no": row["version_no"]}
            object_path = self.storage.object_path_for(sha)
            if not object_path.is_file():
                self.storage.write_bytes_atomic(object_path, data)
            updated, version = self.versions.apply_new_content(
                conn, target=row, name=row["name"], mime=row["mime"],
                size=len(data), sha256=sha, object_path=object_path,
                thumb_path=None, preview_path=None,
                device_id=principal.device_id,
                source="document_edit", ts=self._now())
            self._audit(conn, "document_edit", principal, ip,
                        detail=f"file={file_id} bytes={len(data)}")
            item = self._document_item(conn, principal, updated,
                                       "edit")
        return {"document": item, "changed": True,
                "version_no": version["version_no"] if version
                else item["version_no"],
                "note": "Guardado como versión nueva; la anterior "
                        "sigue en el historial."}

    def document_bookmark(self, principal, file_id, payload, *,
                          ip=""):
        self._require_service(principal, "documentos", "upload")
        try:
            page = int(payload.get("page") or 0)
        except (TypeError, ValueError):
            raise ValidationError("page no válida",
                                  code="invalid_page")
        if page < 0 or page > 100000:
            raise ValidationError("page fuera de rango",
                                  code="invalid_page")
        note = str(payload.get("note") or "")[:500]
        with self.db.connect() as conn:
            row = self._file_or_404(conn, principal, file_id)
            if payload.get("delete"):
                conn.execute(
                    """DELETE FROM document_bookmarks
                       WHERE user_id=? AND file_id=? AND page=?""",
                    (principal.user_id, file_id, page))
            else:
                conn.execute(
                    """INSERT INTO document_bookmarks
                       (user_id,file_id,page,note,updated_at)
                       VALUES(?,?,?,?,?)
                       ON CONFLICT(user_id,file_id,page) DO UPDATE
                       SET note=excluded.note,
                       updated_at=excluded.updated_at""",
                    (principal.user_id, file_id, page, note,
                     self._now()))
            self._audit(conn, "document_bookmark", principal, ip,
                        detail=f"file={file_id} page={page}")
            permission = self.family.file_permission(
                conn, principal, row)
            return {"document": self._document_item(
                conn, principal, row, permission)}

    # -- mapa de nodos --------------------------------------------------------
    def node_map(self, principal, host_hint="") -> dict:
        if self.cluster is None:
            disk = self.storage.disk_usage()
            nodes = [{
                "node_id": self.config.server_id, "name": "Este nodo",
                "is_self": True, "online": True, "status": "online",
                "health_label": "bien", "free_bytes": disk.free,
                "total_bytes": disk.total, "objects_bytes": None,
                "files_count": None, "battery_percent": None,
                "temperature_c": None, "version": "",
            }]
            objects = {"replica_factor": 1, "desired_copies": 0,
                       "present_copies_online": 0,
                       "under_replicated": 0, "over_replicated": 0,
                       "distinct_objects": 0, "objects_bytes": 0}
            single = True
        else:
            status = self.cluster.status(host_hint)
            nodes = status["nodes"]
            objects = status["objects"]
            single = status["single_node"]
        active = [n for n in nodes if not n.get("removed_at")]
        online = [n for n in active if n.get("online")]
        total_free = sum(n["free_bytes"] or 0 for n in active)
        total_capacity = sum(n["total_bytes"] or 0 for n in active)
        under = int(objects.get("under_replicated") or 0)
        if under:
            health, headline = "attention", \
                "Faltan copias de algunos archivos"
            detail = (f"{under} objetos aún no tienen las "
                      f"{objects.get('replica_factor')} copias "
                      "pedidas; la reparación los irá copiando "
                      "cuando los nodos estén en línea.")
        elif len(online) < len(active):
            health, headline = "attention", \
                "Algún nodo está sin conexión"
            detail = ("Lo replicado se sigue viendo; al volver el "
                      "nodo se pondrá al día solo.")
        elif single:
            health, headline = "ok", "Un nodo, todo en casa"
            detail = ("Funciona completo con este móvil. Añade otro "
                      "móvil antiguo por QR para más espacio y "
                      "copias de seguridad entre nodos.")
        else:
            health, headline = "ok", "Todo replicado y en línea"
            detail = "La biblioteca es una sola, viva donde viva."
        simple_nodes = []
        for node in active:
            item = {
                "name": node.get("name") or "Nodo",
                "is_self": bool(node.get("is_self")),
                "online": bool(node.get("online")),
                "status": node.get("status"),
                "health_label": node_health_label(node),
                "free_bytes": node.get("free_bytes"),
                "total_bytes": node.get("total_bytes"),
                "used_ratio": (
                    round(1 - node["free_bytes"] / node["total_bytes"],
                          3)
                    if node.get("free_bytes") is not None
                    and node.get("total_bytes") else None),
                "objects_bytes": node.get("objects_bytes"),
                "files_count": node.get("files_count"),
                "version": node.get("version") or "",
            }
            if principal.is_admin:
                item.update({
                    "node_id": node.get("node_id"),
                    "base_url": node.get("base_url") or "",
                    "role": node.get("role"),
                    "battery_percent": node.get("battery_percent"),
                    "battery_charging": node.get("battery_charging"),
                    "temperature_c": node.get("temperature_c"),
                    "last_seen_at": node.get("last_seen_at"),
                    "reliability": node.get("reliability"),
                })
            simple_nodes.append(item)
        desired = int(objects.get("desired_copies") or 0)
        present = int(objects.get("present_copies_online") or 0)
        return {
            "summary": {
                "health": health, "headline": headline,
                "detail": detail, "single_node": single,
                "nodes_total": len(active),
                "nodes_online": len(online),
                "total_free_bytes": total_free or None,
                "total_capacity_bytes": total_capacity or None,
                "library_bytes": objects.get("objects_bytes"),
                "distinct_objects": objects.get("distinct_objects"),
            },
            "nodes": simple_nodes,
            "replicas": {
                "factor": objects.get("replica_factor"),
                "desired_copies": desired,
                "present_copies_online": present,
                "under_replicated": under,
                "over_replicated": objects.get("over_replicated"),
                "percent_ok": (round(100 * min(present, desired)
                                     / desired, 1)
                               if desired else 100.0),
                "plain": (
                    f"Cada archivo quiere vivir en "
                    f"{objects.get('replica_factor')} nodo(s); "
                    f"{under} aún no llegan." if under else
                    "Cada archivo tiene las copias pedidas."),
            },
            "advice": [
                "Apagar un nodo no impide ver lo replicado.",
                "El clúster no sustituye la copia externa.",
            ],
        }

    # -- resumen --------------------------------------------------------------
    def overview(self, principal, host_hint="") -> dict:
        memories = self.memories(principal)
        with self.db.connect() as conn:
            smart = conn.execute(
                "SELECT COUNT(*) c FROM smart_albums "
                "WHERE enabled=1").fetchone()["c"] \
                if principal.is_admin else len(
                    self.list_smart_albums(principal)["smart_albums"])
        music = documents = None
        try:
            library = self.music_library(
                principal, {"limit": ["1"]})
            music = {"tracks": library["total"],
                     "playlists": len(self.list_playlists(
                         principal)["playlists"])}
        except ForbiddenError:
            music = {"forbidden": True}
        try:
            docs = self.documents_library(
                principal, {"limit": ["1"]})
            documents = {"documents": docs["total"]}
        except ForbiddenError:
            documents = {"forbidden": True}
        return {
            "memories": memories["memories"],
            "smart_albums_count": smart,
            "people": self.people_status(principal),
            "music": music, "documents": documents,
            "node_map": self.node_map(principal, host_hint),
        }
