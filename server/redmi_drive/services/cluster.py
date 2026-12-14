"""Clúster doméstico NestStore (1.29.0 bloque A; 1.30.0
bloque B añade cómputo distribuido en services/compute.py).

Varios nodos NestStore en LAN forman una sola biblioteca:

- Identidad: ``node_id`` = ``server_id`` permanente; ``cluster_id``
  propio. Un nodo solo ya es un clúster de uno con funcionalidad
  completa (factor de réplica 1 por defecto).
- Unión por QR: el nodo nuevo muestra un QR con código de un solo
  uso (10 min, en BD solo su SHA-256); la app lo escanea y el nodo
  actual (admin) contacta con el nuevo y le entrega la clave del
  clúster nodo->nodo. La clave vive en ``cluster-key.txt`` (0600),
  nunca en la BD, backups ni respuestas API.
- Catálogo CRDT ligero: vector por entidad (archivos, carpetas,
  álbumes, relaciones, etiquetas, comentarios, versiones y
  dispositivos emparejados). Anti-entropía por digest; los
  conflictos concurrentes quedan visibles y resolubles, con
  ganador determinista mientras tanto. Ubicación EXIF, enlaces
  compartidos e invitados NO se replican.
- Objetos por SHA-256 con colocación rendezvous ponderada por
  espacio libre, fiabilidad, batería y temperatura. Factor 1/2/3,
  reparación/rebalanceo acotados e idempotentes y evacuación
  segura: nunca se borran bytes de un nodo al retirar réplicas
  sobrantes o evacuar (el usuario decide cuándo borrar ese móvil).
- Lectura transparente: si el objeto no está en local se trae del
  par que lo tenga (verificado por SHA-256) y queda reparado.
- Autenticación nodo->nodo HMAC-SHA256 con la clave del clúster
  (método+ruta+timestamp+hash del cuerpo, ventana 5 min).

Límites honestos: LAN HTTP sin cifrar (la clave de unión y el
tráfico entre nodos viajan en claro en la red de casa, como el
resto de NestStore hoy); sin consenso fuerte: dos nodos aislados
pueden editar y al reconectar aparece conflicto resoluble.
"""
from __future__ import annotations

import hashlib
import hmac
import http.client
import json
import math
import os
import secrets
import socket
import threading
import time
import urllib.parse
import uuid
from pathlib import Path

from .. import __version__
from ..config import Config
from ..db import Database
from ..errors import (ConflictError, NotFoundError, UnauthorizedError,
                      ValidationError)
from ..storage import Storage
from ..validation import now_ts

JOIN_CODE_TTL_SECONDS = 600
PEER_CLOCK_SKEW_SECONDS = 300
ONLINE_WINDOW_SECONDS = 240
MAX_CATALOG_ENTITIES = 100_000

# Entidades replicadas: tabla, columnas del payload y orden de
# materialización (padres antes que hijos). Las columnas locales
# (rutas de derivados, backup, last_used) quedan fuera a propósito:
# el payload aplicado debe reproducirse igual al escanear la fila,
# o cada sincronización inventaría un cambio local.
ENTITY_SPECS: dict[str, dict] = {
    # Familia (1.31.0): sin timestamps en el payload para que la
    # siembra Adrian/espacios converja entre nodos sin conflicto.
    # Invitaciones y acceso remoto NO se replican.
    "user": {"table": "users", "order": 5, "columns": (
        "id", "name", "role", "quota_bytes", "disabled_at")},
    "space": {"table": "spaces", "order": 6, "columns": (
        "id", "kind", "owner_user_id", "name")},
    "space_member": {"table": "space_members", "order": 7, "columns": (
        "space_id", "user_id", "permission"),
        "composite": ("space_id", "user_id")},
    "permission": {"table": "permissions", "order": 8, "columns": (
        "user_id", "target_type", "target_id", "permission"),
        "composite": ("user_id", "target_type", "target_id")},
    "folder": {"table": "folders", "order": 10, "columns": (
        "id", "parent_id", "name", "path", "created_at", "updated_at",
        "deleted_at", "owner_user_id", "space_id")},
    "file": {"table": "files", "order": 20, "columns": (
        "id", "name", "folder", "folder_id", "mime", "size", "sha256",
        "favorite", "created_at", "updated_at", "taken_at",
        "taken_source", "deleted_at", "version_no", "device_id",
        "width", "height", "duration_ms", "codec", "is_motion",
        "motion_offset", "motion_length", "motion_duration_ms",
        "owner_user_id", "space_id")},
    "album": {"table": "albums", "order": 30, "columns": (
        "id", "name", "created_at", "updated_at", "template",
        "description", "accent", "cover_mode", "chosen_cover_file_id",
        "sort_order", "owner_user_id", "space_id")},
    "album_file": {"table": "album_files", "order": 40, "columns": (
        "album_id", "file_id", "added_at", "position"),
        "composite": ("album_id", "file_id")},
    "tag": {"table": "tags", "order": 50, "columns": (
        "id", "name", "created_at")},
    "tagging": {"table": "taggings", "order": 60, "columns": (
        "tag_id", "target_type", "target_id", "created_at"),
        "composite": ("tag_id", "target_type", "target_id")},
    "comment": {"table": "comments", "order": 70, "columns": (
        "id", "target_type", "target_id", "body", "device_id",
        "created_at", "updated_at")},
    "version": {"table": "file_versions", "order": 80, "columns": (
        "id", "file_id", "version_no", "name", "mime", "size",
        "sha256", "device_id", "source", "created_at")},
    "device": {"table": "devices", "order": 90, "columns": (
        "id", "name", "token_hash", "scopes", "created_at",
        "revoked_at", "user_id")},
    # Experiencia bloque D (1.32.0): álbumes inteligentes y
    # playlists se replican; personas NO (solo locales, sin
    # plantillas) y tampoco cola/historial/marcadores/tags de audio.
    "smart_album": {"table": "smart_albums", "order": 45,
                    "columns": ("id", "name", "description",
                                "rule_json", "owner_user_id",
                                "space_id", "enabled", "created_at",
                                "updated_at")},
    "smart_album_override": {
        "table": "smart_album_overrides", "order": 46,
        "columns": ("smart_album_id", "file_id", "action",
                    "created_at"),
        "composite": ("smart_album_id", "file_id")},
    "music_playlist": {"table": "music_playlists", "order": 47,
                       "columns": ("id", "name", "owner_user_id",
                                   "space_id", "created_at",
                                   "updated_at")},
    "music_playlist_item": {
        "table": "music_playlist_items", "order": 48,
        "columns": ("playlist_id", "file_id", "position",
                    "added_at"),
        "composite": ("playlist_id", "file_id")},
    "memory_preference": {
        "table": "memory_preferences", "order": 49,
        "columns": ("user_id", "memory_key", "state",
                    "updated_at"),
        "composite": ("user_id", "memory_key")},
    "cluster": {"table": None, "order": 0, "columns": (
        "name", "replica_factor")},
}


# ------------------------------------------------------------------
# Lógica pura (testeable sin red ni BD)
# ------------------------------------------------------------------

def vector_compare(a: dict, b: dict) -> str:
    """'equal' | 'dominates' (a>b) | 'dominated' | 'concurrent'."""
    keys = set(a) | set(b)
    greater = any(int(a.get(k, 0)) > int(b.get(k, 0)) for k in keys)
    lesser = any(int(a.get(k, 0)) < int(b.get(k, 0)) for k in keys)
    if greater and lesser:
        return "concurrent"
    if greater:
        return "dominates"
    if lesser:
        return "dominated"
    return "equal"


def vector_merge(a: dict, b: dict) -> dict:
    return {k: max(int(a.get(k, 0)), int(b.get(k, 0)))
            for k in set(a) | set(b)}


def payload_hash(payload: dict) -> str:
    raw = json.dumps(payload, sort_keys=True, ensure_ascii=False,
                     separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


def node_weight(node: dict) -> float:
    """Peso de colocación: espacio libre × fiabilidad × batería/temp."""
    free = max(0, int(node.get("free_bytes") or 0))
    weight = (free + 1024**3) / float(1024**3)  # GiB libres + 1
    reliability = node.get("reliability")
    weight *= max(0.05, min(1.0, float(
        reliability if reliability is not None else 1.0)))
    battery = node.get("battery_percent")
    if battery is not None and not node.get("battery_charging"):
        if battery < 15:
            weight *= 0.15
        elif battery < 30:
            weight *= 0.4
        elif battery < 50:
            weight *= 0.75
    temp = node.get("temperature_c")
    if temp is not None:
        if temp >= 50:
            weight *= 0.25
        elif temp >= 45:
            weight *= 0.5
        elif temp >= 40:
            weight *= 0.8
    return max(weight, 1e-6)


def placement_ranking(sha256: str, nodes: list[dict]) -> list[str]:
    """Rendezvous ponderado: orden determinista de nodos para un objeto.

    score = -ln(u)/peso_normalizado, u uniforme de hash(sha:nodo);
    menor score primero. Añadir un nodo solo mueve los objetos
    donde el nuevo gana, no toda la biblioteca.
    """
    if not nodes:
        return []
    weights = {n["node_id"]: node_weight(n) for n in nodes}
    max_weight = max(weights.values()) or 1.0
    scored = []
    for node in nodes:
        node_id = node["node_id"]
        digest = hashlib.sha256(
            f"{sha256}:{node_id}".encode("utf-8")).digest()
        uniform = (int.from_bytes(digest[:8], "big") + 1) / float(2**64 + 1)
        score = -math.log(uniform) / (weights[node_id] / max_weight)
        scored.append((score, node_id))
    scored.sort()
    return [node_id for _, node_id in scored]


def load_score(node: dict) -> float:
    """Carga 0..~1 para elegir destino de subida (menor = menos cargado)."""
    total = int(node.get("total_bytes") or 0)
    free = int(node.get("free_bytes") or 0)
    disk_used = 1.0 - (free / total) if total > 0 else 0.5
    quota = int(node.get("quota_bytes") or 0)
    objects = int(node.get("objects_bytes") or 0)
    quota_used = min(1.0, objects / quota) if quota > 0 else disk_used
    score = 0.45 * quota_used + 0.35 * disk_used
    battery = node.get("battery_percent")
    if battery is not None and not node.get("battery_charging"):
        score += 0.2 * max(0.0, (50 - battery)) / 50.0
    temp = node.get("temperature_c")
    if temp is not None and temp > 40:
        score += min(0.2, (temp - 40) * 0.02)
    return round(min(score, 1.5), 4)


def parse_join_qr(text: str) -> dict:
    """Parsea neststore://join?... (QR escaneado o pegado a mano)."""
    raw = str(text or "").strip()
    if not raw:
        raise ValidationError("QR de unión vacío", code="invalid_join_qr")
    if raw.startswith("{"):
        try:
            data = json.loads(raw)
        except Exception:
            raise ValidationError("QR de unión no válido",
                                  code="invalid_join_qr")
        node_id = str(data.get("node_id") or data.get("node") or "")
        url = str(data.get("url") or data.get("base_url") or "")
        code = str(data.get("code") or "")
    else:
        parsed = urllib.parse.urlparse(raw)
        if parsed.scheme not in ("neststore", "redmidrive") \
                or parsed.netloc != "join":
            raise ValidationError(
                "Ese QR no es de unión de nodo NestStore",
                code="invalid_join_qr")
        query = urllib.parse.parse_qs(parsed.query)
        node_id = (query.get("node") or [""])[0]
        url = (query.get("url") or [""])[0]
        code = (query.get("code") or [""])[0]
    url = url.rstrip("/")
    parsed_url = urllib.parse.urlparse(url)
    if not node_id or not code or parsed_url.scheme not in ("http", "https") \
            or not parsed_url.netloc:
        raise ValidationError("QR de unión incompleto",
                              code="invalid_join_qr")
    return {"node_id": node_id, "url": url, "code": code}


def sign_peer(key: str, method: str, path: str, timestamp: int,
              body_sha256: str) -> str:
    message = f"{method}\n{path}\n{timestamp}\n{body_sha256}".encode()
    return hmac.new(key.encode(), message, hashlib.sha256).hexdigest()


def _lan_ip() -> str | None:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.connect(("192.168.1.1", 9))
            ip = sock.getsockname()[0]
            return ip if ip and not ip.startswith("127.") else None
    except OSError:
        return None


def _parse_compute(info: dict) -> dict:
    raw = info.get("compute")
    if isinstance(raw, dict):
        return raw
    raw_json = info.get("compute_json")
    if raw_json:
        try:
            parsed = json.loads(raw_json)
            return parsed if isinstance(parsed, dict) else {}
        except Exception:
            return {}
    return {}


class ClusterService:
    def __init__(self, config: Config, db: Database, storage: Storage,
                 clock=time.time):
        self.config = config
        self.db = db
        self.storage = storage
        self.clock = clock
        self._lock = threading.RLock()
        self._power_cache: dict = {"at": 0.0, "value": None}
        self._pending_join: dict | None = None  # código en claro solo RAM
        self._background_stop = threading.Event()
        self._repair_scheduled = threading.Event()
        self.compute = None  # inyectado al componer (1.30.0)
        self.ensure_identity()

    # -- identidad ---------------------------------------------------
    def _now(self) -> int:
        return int(self.clock())

    @property
    def node_id(self) -> str:
        return self.config.server_id

    def _read_key(self) -> str:
        try:
            return self.config.cluster_key_path.read_text(
                encoding="utf-8").strip()
        except OSError:
            return ""

    def _write_key(self, key: str) -> None:
        path = self.config.cluster_key_path
        path.write_text(key + "\n", encoding="utf-8")
        try:
            path.chmod(0o600)
        except OSError:
            pass

    def ensure_identity(self) -> dict:
        """Crea la identidad de clúster de un nodo si no existe.

        Idempotente y sin tocar datos: un servidor 1.28 actualizado
        se convierte en fundador de su clúster de uno.
        """
        self.config.ensure_layout()
        ts = self._now()
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM cluster_state WHERE id=1").fetchone()
            if row is None:
                cluster_id = str(uuid.uuid4())
                name = self.config.cluster_node_name or \
                    f"NestStore-{self.node_id.replace('-', '')[:4]}"
                conn.execute(
                    """INSERT INTO cluster_state(id,cluster_id,cluster_name,
                       node_id,node_name,role,replica_factor,joined_at,
                       updated_at) VALUES(1,?,'Casa',?,?,'founder',1,?,?)""",
                    (cluster_id, self.node_id, name, ts, ts))
                row = conn.execute(
                    "SELECT * FROM cluster_state WHERE id=1").fetchone()
            elif self.config.cluster_node_name and \
                    row["node_name"] != self.config.cluster_node_name:
                conn.execute(
                    "UPDATE cluster_state SET node_name=?,updated_at=? "
                    "WHERE id=1", (self.config.cluster_node_name, ts))
                row = conn.execute(
                    "SELECT * FROM cluster_state WHERE id=1").fetchone()
        if not self._read_key():
            self._write_key(secrets.token_urlsafe(32))
        with self.db.connect() as conn:
            conn.execute(
                "DELETE FROM cluster_catalog WHERE entity_type='cluster' "
                "AND entity_id<>'settings'")
            conn.execute(
                "DELETE FROM cluster_conflicts WHERE entity_type='cluster' "
                "AND entity_id<>'settings'")
        return dict(row)

    def state(self) -> dict:
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM cluster_state WHERE id=1").fetchone()
        return dict(row) if row else self.ensure_identity()

    def base_url(self, host_hint: str = "") -> str:
        if host_hint:
            return f"http://{host_hint}".rstrip("/")
        host = self.config.host
        if host in ("0.0.0.0", "::", ""):
            host = _lan_ip() or "127.0.0.1"
        return f"http://{host}:{self.config.port}"

    # -- salud propia --------------------------------------------------
    def _power_status(self) -> dict:
        now = time.monotonic()
        if now - self._power_cache["at"] < 60:
            return self._power_cache["value"] or {}
        value: dict = {}
        try:
            import shutil
            import subprocess
            exe = shutil.which("termux-battery-status")
            if exe:
                out = subprocess.run([exe], capture_output=True,
                                     text=True, timeout=3)
                data = json.loads(out.stdout or "{}")
                if isinstance(data.get("percentage"), (int, float)):
                    value["battery_percent"] = int(data["percentage"])
                    value["battery_charging"] = str(
                        data.get("status", "")).upper() in ("CHARGING", "FULL")
                if isinstance(data.get("temperature"), (int, float)):
                    value["temperature_c"] = float(data["temperature"])
        except Exception:
            pass
        if "battery_percent" not in value:
            try:
                for supply in Path("/sys/class/power_supply").iterdir():
                    capacity = supply / "capacity"
                    if capacity.is_file():
                        value["battery_percent"] = int(
                            capacity.read_text().strip())
                        status_file = supply / "status"
                        status = (status_file.read_text().strip()
                                  if status_file.is_file() else "")
                        value["battery_charging"] = status in (
                            "Charging", "Full")
                        temp_file = supply / "temp"
                        if temp_file.is_file():
                            value["temperature_c"] = int(
                                temp_file.read_text().strip()) / 10.0
                        break
            except Exception:
                pass
        if "temperature_c" not in value:
            try:
                temps = []
                for zone in Path("/sys/class/thermal").glob("thermal_zone*"):
                    raw = (zone / "temp").read_text().strip()
                    milli = int(raw)
                    if 0 < milli < 150_000:
                        temps.append(milli / 1000.0)
                if temps:
                    value["temperature_c"] = round(max(temps), 1)
            except Exception:
                pass
        self._power_cache.update(at=now, value=value)
        return value

    def self_info(self, host_hint: str = "") -> dict:
        state = self.state()
        disk = self.storage.disk_usage()
        with self.db.connect() as conn:
            files = conn.execute(
                "SELECT COUNT(*) c FROM files WHERE deleted_at IS NULL"
            ).fetchone()["c"]
            objects = conn.execute(
                """SELECT COALESCE(SUM(size),0) b FROM (
                     SELECT sha256, MAX(size) size FROM files
                     GROUP BY sha256)""").fetchone()["b"]
        info = {
            "node_id": self.node_id,
            "name": state["node_name"],
            "base_url": self.base_url(host_hint),
            "role": state["role"],
            "version": __version__,
            "profile": getattr(self.config, "effective_profile", "")
                       or self.config.profile,
            "free_bytes": disk.free,
            "total_bytes": disk.total,
            "quota_bytes": self.config.quota_bytes,
            "objects_bytes": int(objects),
            "files_count": int(files),
            "reliability": 1.0,
            "last_seen_at": self._now(),
            "evacuating": 0,
            "removed_at": None,
        }
        if self.compute is not None:
            try:
                info["compute"] = self.compute.self_compute_info()
            except Exception:
                info["compute"] = {}
        info.update(self._power_status())
        info.setdefault("battery_percent", None)
        info.setdefault("battery_charging", None)
        info.setdefault("temperature_c", None)
        info["load_score"] = load_score(info)
        return info

    # -- nodos conocidos ---------------------------------------------
    def _upsert_node(self, conn, info: dict, *, gossip: bool = False) -> None:
        node_id = str(info.get("node_id") or "")
        if not node_id or node_id == self.node_id:
            return
        ts = self._now()
        existing = conn.execute(
            "SELECT * FROM cluster_nodes WHERE node_id=?",
            (node_id,)).fetchone()
        if gossip and existing is not None and \
                int(info.get("updated_at") or 0) <= int(existing["updated_at"]):
            return
        values = {
            "name": str(info.get("name") or "")[:80],
            "base_url": str(info.get("base_url") or "").rstrip("/")[:200],
            "role": info.get("role") if info.get("role") in (
                "founder", "member") else "member",
            "version": str(info.get("version") or "")[:32],
            "profile": str(info.get("profile") or "")[:32],
            "free_bytes": info.get("free_bytes"),
            "total_bytes": info.get("total_bytes"),
            "quota_bytes": info.get("quota_bytes"),
            "objects_bytes": info.get("objects_bytes"),
            "files_count": info.get("files_count"),
            "battery_percent": info.get("battery_percent"),
            "battery_charging": (None if info.get("battery_charging") is None
                                 else int(bool(info["battery_charging"]))),
            "temperature_c": info.get("temperature_c"),
            "load_score": info.get("load_score"),
            "last_seen_at": info.get("last_seen_at") or ts,
            "last_latency_ms": info.get("last_latency_ms"),
            "evacuating": int(bool(info.get("evacuating"))),
            "removed_at": info.get("removed_at"),
            "compute_json": (json.dumps(info["compute"],
                                        ensure_ascii=False)
                             if isinstance(info.get("compute"), dict)
                             else None),
        }
        if existing is None:
            conn.execute(
                """INSERT INTO cluster_nodes(node_id,name,base_url,role,
                   version,profile,free_bytes,total_bytes,quota_bytes,
                   objects_bytes,files_count,battery_percent,
                   battery_charging,temperature_c,load_score,last_seen_at,
                   last_latency_ms,evacuating,removed_at,joined_at,
                   updated_at,compute_json)
                   VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                (node_id, values["name"], values["base_url"], values["role"],
                 values["version"], values["profile"], values["free_bytes"],
                 values["total_bytes"], values["quota_bytes"],
                 values["objects_bytes"], values["files_count"],
                 values["battery_percent"], values["battery_charging"],
                 values["temperature_c"], values["load_score"],
                 values["last_seen_at"], values["last_latency_ms"],
                 values["evacuating"], values["removed_at"],
                 int(info.get("joined_at") or ts), ts,
                 values["compute_json"]))
        else:
            assignments = ", ".join(f"{k}=?" for k in values)
            conn.execute(
                f"UPDATE cluster_nodes SET {assignments},updated_at=? "
                "WHERE node_id=?",
                (*values.values(), ts, node_id))

    def nodes(self, host_hint: str = "") -> list[dict]:
        state = self.state()
        with self.db.connect() as conn:
            rows = conn.execute(
                "SELECT * FROM cluster_nodes ORDER BY joined_at,node_id"
            ).fetchall()
        result = [self._node_dict(self.self_info(host_hint), state,
                                  is_self=True)]
        for row in rows:
            result.append(self._node_dict(dict(row), state))
        return result

    def _node_dict(self, info: dict, state: dict,
                   is_self: bool = False) -> dict:
        now = self._now()
        last_seen = info.get("last_seen_at")
        online = is_self or (last_seen is not None
                             and now - int(last_seen) <= ONLINE_WINDOW_SECONDS)
        removed = info.get("removed_at") is not None
        evacuating = bool(info.get("evacuating"))
        if removed:
            status = "removed"
        elif evacuating:
            status = "evacuating"
        elif online:
            status = "online"
        else:
            status = "offline"
        sync_ok = int(info.get("sync_ok") or 0)
        sync_fail = int(info.get("sync_fail") or 0)
        reliability = info.get("reliability")
        if sync_ok + sync_fail > 0:
            reliability = round(sync_ok / (sync_ok + sync_fail), 3)
        node = {
            "node_id": info["node_id"],
            "name": info.get("name") or info["node_id"][:8],
            "base_url": info.get("base_url") or "",
            "role": info.get("role") or "member",
            "is_self": is_self,
            "status": status,
            "online": bool(online and not removed),
            "version": info.get("version") or "",
            "profile": info.get("profile") or "",
            "free_bytes": info.get("free_bytes"),
            "total_bytes": info.get("total_bytes"),
            "quota_bytes": info.get("quota_bytes"),
            "objects_bytes": info.get("objects_bytes"),
            "files_count": info.get("files_count"),
            "battery_percent": info.get("battery_percent"),
            "battery_charging": (None if info.get("battery_charging") is None
                                 else bool(info["battery_charging"])),
            "temperature_c": info.get("temperature_c"),
            "load_score": (info.get("load_score")
                           if info.get("load_score") is not None
                           else load_score(info)),
            "reliability": reliability if reliability is not None else 1.0,
            "last_seen_at": last_seen,
            "last_latency_ms": info.get("last_latency_ms"),
            "evacuating": evacuating,
            "removed_at": info.get("removed_at"),
            "joined_at": info.get("joined_at"),
            "updated_at": info.get("updated_at"),
            "weight": round(node_weight({**info,
                                         "reliability": reliability}), 3),
            "compute": _parse_compute(info),
        }
        return node

    def _eligible_nodes(self, host_hint: str = "") -> list[dict]:
        return [n for n in self.nodes(host_hint)
                if not n["removed_at"] and not n["evacuating"]]

    def coordinator_id(self, nodes: list[dict]) -> str:
        online = [n for n in nodes if n["online"]]
        founders = [n for n in online if n["role"] == "founder"]
        pool = founders or online or nodes
        return sorted(n["node_id"] for n in pool)[0] if pool else self.node_id

    # -- catálogo CRDT -------------------------------------------------
    def _entity_id(self, spec: dict, row: dict) -> str:
        composite = spec.get("composite")
        if composite:
            return ":".join(str(row[k]) for k in composite)
        return str(row["id"])

    def _row_payload(self, spec: dict, row) -> dict:
        keys = row.keys() if hasattr(row, "keys") else row.keys()
        payload = {}
        for column in spec["columns"]:
            value = row[column] if column in keys else None
            if isinstance(value, bool):
                value = int(value)
            payload[column] = value
        return payload

    def scan_catalog(self, force_cluster: bool = False) -> dict:
        """Detecta cambios locales y los versiona (vector propio +1)."""
        state = self.state()
        ts = self._now()
        changed = 0
        with self._lock, self.db.connect() as conn:
            existing = {
                (r["entity_type"], r["entity_id"]): dict(r)
                for r in conn.execute("SELECT * FROM cluster_catalog")
            }
            seen: set[tuple[str, str]] = set()
            for entity_type, spec in ENTITY_SPECS.items():
                if entity_type == "cluster":
                    # Un miembro recién unido no crea su settings:
                    # recibiría conflicto con la del fundador. Solo
                    # el fundador la crea, o un cambio explícito de
                    # ajustes (force_cluster) en cualquier nodo.
                    if state["role"] != "founder" and not force_cluster \
                            and ("cluster", "settings") not in existing:
                        continue
                    payload = {"name": state["cluster_name"],
                               "replica_factor": state["replica_factor"]}
                    # Id fijo: los ajustes son una sola entidad del
                    # clúster, no una por identidad previa del nodo.
                    rows = [("settings", payload)]
                else:
                    columns = ", ".join(spec["columns"])
                    try:
                        db_rows = conn.execute(
                            f"SELECT {columns} FROM {spec['table']}"
                        ).fetchall()
                    except Exception:
                        continue
                    rows = [(self._entity_id(spec, dict(r)),
                             self._row_payload(spec, r)) for r in db_rows]
                for entity_id, payload in rows:
                    if len(seen) >= MAX_CATALOG_ENTITIES:
                        break
                    key = (entity_type, entity_id)
                    seen.add(key)
                    digest = payload_hash(payload)
                    current = existing.get(key)
                    if current and current["payload_hash"] == digest \
                            and not current["deleted"]:
                        continue
                    vector = (json.loads(current["vector_json"])
                              if current else {})
                    vector[self.node_id] = int(vector.get(self.node_id, 0)) + 1
                    conn.execute(
                        """INSERT INTO cluster_catalog(entity_type,entity_id,
                           payload_json,payload_hash,vector_json,origin_node,
                           deleted,updated_at) VALUES(?,?,?,?,?,?,0,?)
                           ON CONFLICT(entity_type,entity_id) DO UPDATE SET
                           payload_json=excluded.payload_json,
                           payload_hash=excluded.payload_hash,
                           vector_json=excluded.vector_json,
                           origin_node=excluded.origin_node,deleted=0,
                           updated_at=excluded.updated_at""",
                        (entity_type, entity_id,
                         json.dumps(payload, ensure_ascii=False),
                         digest, json.dumps(vector), self.node_id, ts))
                    changed += 1
            # Filas desaparecidas = borrado local (purga, quitar de
            # álbum, borrar álbum/etiqueta...): tombstone versionado.
            for key, current in existing.items():
                if key in seen or current["deleted"]:
                    continue
                if key[0] == "cluster":
                    continue
                vector = json.loads(current["vector_json"])
                vector[self.node_id] = int(vector.get(self.node_id, 0)) + 1
                conn.execute(
                    """UPDATE cluster_catalog SET vector_json=?,
                       origin_node=?,deleted=1,updated_at=?
                       WHERE entity_type=? AND entity_id=?""",
                    (json.dumps(vector), self.node_id, ts, key[0], key[1]))
                changed += 1
        return {"scanned_changes": changed}

    def catalog_digest(self) -> dict:
        with self.db.connect() as conn:
            rows = conn.execute(
                "SELECT entity_type,entity_id,payload_hash,vector_json,"
                "deleted FROM cluster_catalog").fetchall()
        return {
            f"{r['entity_type']}:{r['entity_id']}": [
                json.loads(r["vector_json"]), r["payload_hash"],
                int(r["deleted"])]
            for r in rows
        }

    def catalog_entries(self, keys: list[str] | None = None) -> list[dict]:
        with self.db.connect() as conn:
            rows = conn.execute("SELECT * FROM cluster_catalog").fetchall()
        entries = []
        wanted = set(keys) if keys is not None else None
        for row in rows:
            key = f"{row['entity_type']}:{row['entity_id']}"
            if wanted is not None and key not in wanted:
                continue
            entries.append({
                "entity_type": row["entity_type"],
                "entity_id": row["entity_id"],
                "payload": json.loads(row["payload_json"]),
                "payload_hash": row["payload_hash"],
                "vector": json.loads(row["vector_json"]),
                "origin_node": row["origin_node"],
                "deleted": bool(row["deleted"]),
                "updated_at": row["updated_at"],
            })
        return entries

    def apply_entries(self, entries: list[dict],
                      from_node: str = "") -> dict:
        """Aplica entradas remotas; devuelve conteos y conflictos."""
        applied = conflicts = ignored = 0
        # Padres antes que hijos; tombstones en orden inverso.
        def sort_key(entry):
            spec = ENTITY_SPECS.get(entry.get("entity_type"), {})
            order = spec.get("order", 99)
            return (1 if entry.get("deleted") else 0,
                    -order if entry.get("deleted") else order)
        with self._lock, self.db.connect() as conn:
            for entry in sorted(entries, key=sort_key):
                result = self._apply_entry(conn, entry, from_node)
                if result == "applied":
                    applied += 1
                elif result == "conflict":
                    conflicts += 1
                else:
                    ignored += 1
        return {"applied": applied, "conflicts": conflicts,
                "ignored": ignored}

    def _apply_entry(self, conn, entry: dict, from_node: str) -> str:
        entity_type = str(entry.get("entity_type") or "")
        entity_id = str(entry.get("entity_id") or "")
        spec = ENTITY_SPECS.get(entity_type)
        if spec is None or not entity_id:
            return "ignored"
        if entity_type == "cluster" and entity_id != "settings":
            return "ignored"
        payload = entry.get("payload") or {}
        if not isinstance(payload, dict):
            return "ignored"
        vector = {str(k): int(v) for k, v in
                  (entry.get("vector") or {}).items()}
        digest = payload_hash(payload)
        deleted = bool(entry.get("deleted"))
        current = conn.execute(
            "SELECT * FROM cluster_catalog WHERE entity_type=? "
            "AND entity_id=?", (entity_type, entity_id)).fetchone()
        if current is not None:
            current_vector = json.loads(current["vector_json"])
            comparison = vector_compare(vector, current_vector)
            if comparison == "dominated":
                return "ignored"
            if current["payload_hash"] == digest and \
                    bool(current["deleted"]) == deleted:
                # Mismo contenido (p. ej. siembra Adrian en dos
                # nodos): converger fusionando vectores, sin
                # conflicto que resolver.
                merged = vector_merge(current_vector, vector)
                if merged != current_vector:
                    conn.execute(
                        "UPDATE cluster_catalog SET vector_json=? "
                        "WHERE entity_type=? AND entity_id=?",
                        (json.dumps(merged), entity_type, entity_id))
                return "ignored"
            if comparison in ("concurrent", "equal"):
                # Ganador determinista mientras se resuelve; el
                # conflicto queda visible en ambos nodos porque el
                # vector ganador no absorbe el perdedor.
                incoming_key = (int(entry.get("updated_at") or 0),
                                str(entry.get("origin_node") or ""))
                current_key = (int(current["updated_at"]),
                               current["origin_node"])
                conn.execute(
                    """INSERT INTO cluster_conflicts(entity_type,entity_id,
                       local_payload_json,local_vector_json,
                       remote_payload_json,remote_vector_json,remote_node,
                       detected_at,resolved_at) VALUES(?,?,?,?,?,?,?, ?,NULL)
                       ON CONFLICT(entity_type,entity_id) DO UPDATE SET
                       local_payload_json=excluded.local_payload_json,
                       local_vector_json=excluded.local_vector_json,
                       remote_payload_json=excluded.remote_payload_json,
                       remote_vector_json=excluded.remote_vector_json,
                       remote_node=excluded.remote_node,
                       detected_at=excluded.detected_at,resolved_at=NULL""",
                    (entity_type, entity_id, current["payload_json"],
                     current["vector_json"],
                     json.dumps(payload, ensure_ascii=False),
                     json.dumps(vector),
                     str(entry.get("origin_node") or from_node),
                     self._now()))
                if incoming_key <= current_key:
                    return "conflict"
                # Gana la entrante: se materializa, pero el conflicto
                # sigue registrado hasta resolverlo explícitamente.
                self._store_entry(conn, entity_type, entity_id, payload,
                                  digest, vector, entry, deleted)
                self._materialize(conn, entity_type, entity_id, payload,
                                  deleted)
                return "conflict"
        self._store_entry(conn, entity_type, entity_id, payload, digest,
                          vector, entry, deleted)
        self._materialize(conn, entity_type, entity_id, payload, deleted)
        # Una versión que domina resuelve conflictos previos.
        conflict = conn.execute(
            "SELECT * FROM cluster_conflicts WHERE entity_type=? "
            "AND entity_id=? AND resolved_at IS NULL",
            (entity_type, entity_id)).fetchone()
        if conflict is not None:
            merged = vector_merge(
                json.loads(conflict["local_vector_json"]),
                json.loads(conflict["remote_vector_json"]))
            if vector_compare(vector, merged) in ("dominates", "equal"):
                conn.execute(
                    "UPDATE cluster_conflicts SET resolved_at=? "
                    "WHERE entity_type=? AND entity_id=?",
                    (self._now(), entity_type, entity_id))
        return "applied"

    def _store_entry(self, conn, entity_type, entity_id, payload, digest,
                     vector, entry, deleted) -> None:
        conn.execute(
            """INSERT INTO cluster_catalog(entity_type,entity_id,
               payload_json,payload_hash,vector_json,origin_node,deleted,
               updated_at) VALUES(?,?,?,?,?,?,?,?)
               ON CONFLICT(entity_type,entity_id) DO UPDATE SET
               payload_json=excluded.payload_json,
               payload_hash=excluded.payload_hash,
               vector_json=excluded.vector_json,
               origin_node=excluded.origin_node,
               deleted=excluded.deleted,
               updated_at=excluded.updated_at""",
            (entity_type, entity_id,
             json.dumps(payload, ensure_ascii=False), digest,
             json.dumps(vector),
             str(entry.get("origin_node") or self.node_id),
             int(deleted), int(entry.get("updated_at") or self._now())))

    def _materialize(self, conn, entity_type: str, entity_id: str,
                     payload: dict, deleted: bool) -> None:
        spec = ENTITY_SPECS[entity_type]
        if entity_type == "cluster":
            factor = payload.get("replica_factor")
            if factor in (1, 2, 3):
                conn.execute(
                    "UPDATE cluster_state SET replica_factor=?,"
                    "cluster_name=?,updated_at=? WHERE id=1",
                    (factor, str(payload.get("name") or "Casa")[:80],
                     self._now()))
            return
        table = spec["table"]
        columns = list(spec["columns"])
        values = {c: payload.get(c) for c in columns}
        # Payloads de nodos anteriores a 1.31.0 sin propiedad:
        # legacy = Adrian y su espacio personal, nunca NULL.
        if "owner_user_id" in values and not values["owner_user_id"]:
            values["owner_user_id"] = "user-adrian"
        if "space_id" in values and not values["space_id"]:
            values["space_id"] = "space-personal-adrian"
        if entity_type == "device" and not values.get("user_id"):
            values["user_id"] = "user-adrian"
        composite = spec.get("composite")
        if deleted:
            if entity_type in ("file", "folder"):
                # Papelera lógica: la fila queda con deleted_at.
                if values.get("deleted_at") is None:
                    values["deleted_at"] = self._now()
                self._upsert_row(conn, table, columns, values, composite)
            elif composite:
                where = " AND ".join(f"{c}=?" for c in composite)
                conn.execute(f"DELETE FROM {table} WHERE {where}",
                             tuple(values[c] for c in composite))
            else:
                conn.execute(f"DELETE FROM {table} WHERE id=?",
                             (entity_id,))
            return
        self._upsert_row(conn, table, columns, values, composite,
                         entity_type=entity_type)

    def _upsert_row(self, conn, table, columns, values, composite,
                    entity_type: str = "") -> None:
        extra: dict = {}
        if entity_type in ("file", "version") and values.get("sha256"):
            extra["object_path"] = str(
                self.storage.object_path_for(values["sha256"]))
        key_columns = list(composite) if composite else ["id"]
        where = " AND ".join(f"{c}=?" for c in key_columns)
        existing = conn.execute(
            f"SELECT * FROM {table} WHERE {where}",
            tuple(values[c] for c in key_columns)).fetchone()
        if existing is None:
            insert = {**values, **extra}
            if entity_type == "file":
                insert.setdefault("status", "stored")
                insert["thumb_path"] = None
                insert["preview_path"] = None
            if entity_type == "version":
                insert["thumb_path"] = None
                insert["preview_path"] = None
            if entity_type == "device":
                insert["last_used_at"] = None
            if entity_type in ("user", "space", "space_member",
                               "permission"):
                insert.setdefault("created_at", self._now())
                insert.setdefault("updated_at", self._now())
            names = list(insert)
            conn.execute(
                f"INSERT INTO {table}({', '.join(names)}) "
                f"VALUES({', '.join('?' * len(names))})",
                tuple(insert[n] for n in names))
        else:
            updates = dict(values)
            if entity_type in ("file", "version") and \
                    existing["sha256"] != values.get("sha256"):
                updates.update(extra)
                updates["thumb_path"] = None
                updates["preview_path"] = None
                if entity_type == "file":
                    updates["status"] = "stored"
            assignments = ", ".join(f"{c}=?" for c in updates)
            conn.execute(
                f"UPDATE {table} SET {assignments} WHERE {where}",
                (*updates.values(),
                 *(values[c] for c in key_columns)))

    def conflicts(self) -> list[dict]:
        with self.db.connect() as conn:
            rows = conn.execute(
                "SELECT * FROM cluster_conflicts WHERE resolved_at IS NULL "
                "ORDER BY detected_at DESC").fetchall()
        return [{
            "entity_type": r["entity_type"],
            "entity_id": r["entity_id"],
            "local": json.loads(r["local_payload_json"]),
            "remote": json.loads(r["remote_payload_json"]),
            "remote_node": r["remote_node"],
            "detected_at": r["detected_at"],
        } for r in rows]

    def resolve_conflict(self, payload: dict) -> dict:
        entity_type = str(payload.get("entity_type") or "")
        entity_id = str(payload.get("entity_id") or "")
        choice = str(payload.get("choice") or "")
        if choice not in ("local", "remote"):
            raise ValidationError("choice debe ser local o remote",
                                  code="invalid_conflict_choice")
        with self._lock, self.db.connect() as conn:
            conflict = conn.execute(
                "SELECT * FROM cluster_conflicts WHERE entity_type=? "
                "AND entity_id=? AND resolved_at IS NULL",
                (entity_type, entity_id)).fetchone()
            if conflict is None:
                raise NotFoundError("Conflicto no encontrado",
                                    code="conflict_not_found")
            chosen = json.loads(
                conflict["local_payload_json"] if choice == "local"
                else conflict["remote_payload_json"])
            vector = vector_merge(
                json.loads(conflict["local_vector_json"]),
                json.loads(conflict["remote_vector_json"]))
            vector[self.node_id] = int(vector.get(self.node_id, 0)) + 1
            entry = {"origin_node": self.node_id,
                     "updated_at": self._now()}
            self._store_entry(conn, entity_type, entity_id, chosen,
                              payload_hash(chosen), vector, entry, False)
            self._materialize(conn, entity_type, entity_id, chosen, False)
            conn.execute(
                "UPDATE cluster_conflicts SET resolved_at=? "
                "WHERE entity_type=? AND entity_id=?",
                (self._now(), entity_type, entity_id))
        return {"resolved": True, "entity_type": entity_type,
                "entity_id": entity_id, "choice": choice}

    # -- objetos / réplicas --------------------------------------------
    def live_objects(self) -> list[dict]:
        with self.db.connect() as conn:
            rows = conn.execute(
                """SELECT sha256, MAX(size) size FROM (
                     SELECT sha256,size FROM files
                     UNION ALL
                     SELECT v.sha256,v.size FROM file_versions v
                     JOIN files f ON f.id=v.file_id
                   ) GROUP BY sha256 ORDER BY sha256""").fetchall()
        return [{"sha256": r["sha256"], "size": int(r["size"])}
                for r in rows]

    def local_object_present(self, sha256: str, size: int) -> bool:
        path = self.storage.object_path_for(sha256)
        return Storage.object_size_if_regular(path) == size

    def refresh_self_replicas(self) -> list[dict]:
        objects = self.live_objects()
        ts = self._now()
        inventory = []
        with self.db.connect() as conn:
            # Un veredicto 'corrupt' de integridad manda sobre la
            # mera presencia: no se resucita como réplica sana.
            corrupt = {r["sha256"] for r in conn.execute(
                "SELECT sha256 FROM cluster_replicas WHERE node_id=? "
                "AND status='corrupt'", (self.node_id,))}
            conn.execute(
                "DELETE FROM cluster_replicas WHERE node_id=? "
                "AND status<>'corrupt'", (self.node_id,))
            for obj in objects:
                if obj["sha256"] in corrupt:
                    continue
                if self.local_object_present(obj["sha256"], obj["size"]):
                    conn.execute(
                        """INSERT OR REPLACE INTO cluster_replicas(
                           sha256,node_id,size,status,verified_at)
                           VALUES(?,?,?,'present',?)""",
                        (obj["sha256"], self.node_id, obj["size"], ts))
                    inventory.append(obj)
        return inventory

    def replica_map(self) -> dict[str, set[str]]:
        with self.db.connect() as conn:
            rows = conn.execute(
                "SELECT sha256,node_id FROM cluster_replicas "
                "WHERE status='present'").fetchall()
        result: dict[str, set[str]] = {}
        for row in rows:
            result.setdefault(row["sha256"], set()).add(row["node_id"])
        return result

    def _record_peer_replicas(self, node_id: str,
                              inventory: list[dict]) -> None:
        ts = self._now()
        with self.db.connect() as conn:
            conn.execute("DELETE FROM cluster_replicas WHERE node_id=?",
                         (node_id,))
            for obj in inventory or []:
                sha = str(obj.get("sha256") or "")
                size = obj.get("size")
                if len(sha) == 64 and isinstance(size, int):
                    conn.execute(
                        """INSERT OR REPLACE INTO cluster_replicas(
                           sha256,node_id,size,status,verified_at)
                           VALUES(?,?,?,'present',?)""",
                        (sha, node_id, size, ts))

    def object_status(self, nodes: list[dict] | None = None) -> dict:
        state = self.state()
        factor = int(state["replica_factor"])
        nodes = nodes if nodes is not None else self.nodes()
        eligible = [n for n in nodes
                    if not n["removed_at"] and not n["evacuating"]]
        online_ids = {n["node_id"] for n in eligible if n["online"]}
        replicas = self.replica_map()
        objects = self.live_objects()
        under = over = present_copies = 0
        under_bytes = 0
        for obj in objects:
            holders = replicas.get(obj["sha256"], set()) & online_ids
            # El propio disco manda sobre el inventario guardado.
            if self.local_object_present(obj["sha256"], obj["size"]):
                holders = holders | {self.node_id}
            else:
                holders = holders - {self.node_id}
            present_copies += len(holders)
            if len(holders) < min(factor, max(1, len(eligible))):
                under += 1
                under_bytes += obj["size"]
            if len(holders) > factor:
                over += 1
        return {
            "distinct_objects": len(objects),
            "objects_bytes": sum(o["size"] for o in objects),
            "replica_factor": factor,
            "desired_copies": len(objects) * factor,
            "present_copies_online": present_copies,
            "under_replicated": under,
            "under_replicated_bytes": under_bytes,
            "over_replicated": over,
            "degraded": under > 0,
            "eligible_nodes": len(eligible),
            "online_nodes": len(online_ids),
        }

    # -- estado / ajustes ----------------------------------------------
    def status(self, host_hint: str = "") -> dict:
        self.scan_catalog()
        self.refresh_self_replicas()
        state = self.state()
        nodes = self.nodes(host_hint)
        coordinator = self.coordinator_id(nodes)
        for node in nodes:
            node["is_coordinator"] = node["node_id"] == coordinator
            node["effective_role"] = (
                "coordinator" if node["is_coordinator"] else node["role"])
        with self.db.connect() as conn:
            library = {
                "files": conn.execute(
                    "SELECT COUNT(*) c FROM files WHERE deleted_at IS NULL"
                ).fetchone()["c"],
                "trashed_files": conn.execute(
                    "SELECT COUNT(*) c FROM files "
                    "WHERE deleted_at IS NOT NULL").fetchone()["c"],
                "folders": conn.execute(
                    "SELECT COUNT(*) c FROM folders WHERE deleted_at IS NULL"
                ).fetchone()["c"],
                "albums": conn.execute(
                    "SELECT COUNT(*) c FROM albums").fetchone()["c"],
            }
        online = [n for n in nodes if n["online"]
                  and not n["evacuating"]]
        upload_target = min(online, key=lambda n: (
            n["load_score"], n["node_id"]))["node_id"] if online else None
        read_order = [n["node_id"] for n in sorted(
            online,
            key=lambda n: (n["last_latency_ms"]
                           if n["last_latency_ms"] is not None else 0
                           if n["is_self"] else 9999,
                           n["load_score"], n["node_id"]))]
        return {
            "cluster_id": state["cluster_id"],
            "cluster_name": state["cluster_name"],
            "replica_factor": int(state["replica_factor"]),
            "node_id": self.node_id,
            "coordinator_id": coordinator,
            "single_node": len([n for n in nodes
                                if not n["removed_at"]]) <= 1,
            "nodes": nodes,
            "objects": self.object_status(nodes),
            "library": library,
            "conflicts": self.conflicts(),
            "conflict_count": len(self.conflicts()),
            "upload_target_node_id": upload_target,
            "read_order_node_ids": read_order,
            "transparent_library": True,
            "compute": (self.compute.summary()
                        if self.compute is not None else None),
            "notes": [
                "Una sola biblioteca: la app no necesita saber en qué "
                "nodo vive cada foto.",
                "Las réplicas sobrantes y los bytes de un nodo retirado "
                "nunca se borran automáticamente.",
                "LAN HTTP sin cifrar: tráfico entre nodos en claro en "
                "la red de casa.",
            ],
        }

    def set_settings(self, payload: dict) -> dict:
        factor = payload.get("replica_factor")
        if factor is not None and factor not in (1, 2, 3):
            raise ValidationError("replica_factor debe ser 1, 2 o 3",
                                  code="invalid_replica_factor")
        with self.db.connect() as conn:
            if factor is not None:
                conn.execute(
                    "UPDATE cluster_state SET replica_factor=?,"
                    "updated_at=? WHERE id=1", (factor, self._now()))
            if payload.get("cluster_name"):
                conn.execute(
                    "UPDATE cluster_state SET cluster_name=?,"
                    "updated_at=? WHERE id=1",
                    (str(payload["cluster_name"]).strip()[:80],
                     self._now()))
            if payload.get("node_name"):
                conn.execute(
                    "UPDATE cluster_state SET node_name=?,updated_at=? "
                    "WHERE id=1",
                    (str(payload["node_name"]).strip()[:80], self._now()))
        self.scan_catalog(force_cluster=True)
        return self.status()

    # -- QR de unión -----------------------------------------------------
    def create_join_code(self, host_hint: str = "") -> dict:
        """Código de un solo uso para que ESTE nodo se una a otro clúster."""
        now = self._now()
        if self._pending_join and self._pending_join["expires_at"] > now:
            return dict(self._pending_join)
        code = secrets.token_urlsafe(12)  # 96 bits, QR corto
        expires = now + JOIN_CODE_TTL_SECONDS
        with self.db.connect() as conn:
            conn.execute(
                "DELETE FROM cluster_join_codes WHERE expires_at<? "
                "OR used_at IS NOT NULL", (now,))
            conn.execute(
                """INSERT INTO cluster_join_codes(code_hash,created_at,
                   expires_at) VALUES(?,?,?)""",
                (hashlib.sha256(code.encode()).hexdigest(), now, expires))
        base_url = self.base_url(host_hint)
        query = urllib.parse.urlencode({
            "v": "1", "node": self.node_id, "url": base_url,
            "code": code})
        self._pending_join = {
            "qr_text": f"neststore://join?{query}",
            "node_id": self.node_id,
            "base_url": base_url,
            "expires_at": expires,
            "ttl_seconds": JOIN_CODE_TTL_SECONDS,
            "contains_secret": True,
            "warning": "QR de un solo uso (10 min): quien lo escanee "
                       "puede unir este nodo a su clúster.",
        }
        return dict(self._pending_join)

    def join_accept(self, payload: dict) -> dict:
        """Este nodo acepta unirse al clúster que le invita (código QR)."""
        code = str(payload.get("code") or "")
        cluster_id = str(payload.get("cluster_id") or "")
        cluster_key = str(payload.get("cluster_key") or "")
        if not code or not cluster_id or len(cluster_key) < 32:
            raise ValidationError("Invitación de clúster incompleta",
                                  code="invalid_cluster_invite")
        now = self._now()
        code_hash = hashlib.sha256(code.encode()).hexdigest()
        with self._lock, self.db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM cluster_join_codes WHERE code_hash=?",
                (code_hash,)).fetchone()
            if row is None or row["used_at"] is not None \
                    or row["expires_at"] < now:
                raise UnauthorizedError(
                    "Código de unión no válido o caducado",
                    code="invalid_join_code")
            state = conn.execute(
                "SELECT * FROM cluster_state WHERE id=1").fetchone()
            peers = conn.execute(
                "SELECT COUNT(*) c FROM cluster_nodes "
                "WHERE removed_at IS NULL").fetchone()["c"]
            if peers > 0 and state["cluster_id"] != cluster_id:
                raise ConflictError(
                    "Este nodo ya pertenece a otro clúster con nodos; "
                    "evacúalo antes de unirlo a otro",
                    code="already_in_cluster")
            conn.execute(
                "UPDATE cluster_join_codes SET used_at=? WHERE code_hash=?",
                (now, code_hash))
            factor = payload.get("replica_factor")
            conn.execute(
                """UPDATE cluster_state SET cluster_id=?,cluster_name=?,
                   role='member',replica_factor=?,joined_at=?,
                   updated_at=? WHERE id=1""",
                (cluster_id,
                 str(payload.get("cluster_name") or "Casa")[:80],
                 factor if factor in (1, 2, 3) else state["replica_factor"],
                 now, now))
            # Los ajustes locales previos no compiten con los del
            # clúster al que se une: la entidad settings del fundador
            # debe dominar sin conflicto.
            conn.execute(
                "DELETE FROM cluster_catalog WHERE entity_type='cluster'")
            conn.execute(
                "DELETE FROM cluster_conflicts WHERE entity_type='cluster'")
            founder = payload.get("founder") or {}
            if founder.get("node_id"):
                self._upsert_node(conn, founder)
        self._pending_join = None
        self._write_key(cluster_key)
        self.scan_catalog()
        self.refresh_self_replicas()
        return {"joined": True, "cluster_id": cluster_id,
                "node": self.self_info()}

    def add_node(self, payload: dict, host_hint: str = "") -> dict:
        """Admin: une el nodo del QR escaneado a ESTE clúster."""
        if payload.get("qr_text"):
            target = parse_join_qr(str(payload["qr_text"]))
        else:
            target = parse_join_qr(json.dumps({
                "node_id": payload.get("node_id"),
                "url": payload.get("url") or payload.get("base_url"),
                "code": payload.get("code")}))
        if target["node_id"] == self.node_id:
            raise ValidationError("Ese QR es de este mismo nodo",
                                  code="join_self")
        health = self._peer_request(target["url"], "GET", "/health",
                                    auth=False)
        if health.get("server_id") != target["node_id"] or \
                health.get("service_name") not in ("neststore", None) and \
                health.get("service") not in ("neststore", "redmi-drive"):
            raise ValidationError(
                "El nodo del QR no responde como NestStore con esa "
                "identidad", code="join_identity_mismatch")
        state = self.state()
        result = self._peer_request(
            target["url"], "POST", "/api/cluster/peer/join-accept",
            body={
                "code": target["code"],
                "cluster_id": state["cluster_id"],
                "cluster_name": state["cluster_name"],
                "cluster_key": self._read_key(),
                "replica_factor": int(state["replica_factor"]),
                "founder": self.self_info(host_hint),
            }, auth=False)
        node_info = result.get("node") or {}
        node_info.setdefault("node_id", target["node_id"])
        node_info["base_url"] = target["url"]
        with self.db.connect() as conn:
            self._upsert_node(conn, node_info)
        sync = self.sync_with_peer(target["node_id"])
        repair = self.repair_once()
        return {"added": True, "node_id": target["node_id"],
                "sync": sync, "repair": repair,
                "cluster": self.status(host_hint)}

    # -- autenticación entre nodos --------------------------------------
    def verify_peer(self, headers, method: str, path: str,
                    body_sha256: str) -> str:
        node_id = headers.get("X-Cluster-Node", "") or ""
        timestamp_raw = headers.get("X-Cluster-Timestamp", "") or ""
        signature = headers.get("X-Cluster-Signature", "") or ""
        cluster_id = headers.get("X-Cluster-Id", "") or ""
        state = self.state()
        if not node_id or cluster_id != state["cluster_id"]:
            raise UnauthorizedError("Nodo de clúster no autorizado",
                                    code="cluster_unauthorized")
        try:
            timestamp = int(timestamp_raw)
        except ValueError:
            raise UnauthorizedError("Nodo de clúster no autorizado",
                                    code="cluster_unauthorized")
        if abs(self._now() - timestamp) > PEER_CLOCK_SKEW_SECONDS:
            raise UnauthorizedError("Reloj del nodo fuera de ventana",
                                    code="cluster_unauthorized")
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT removed_at FROM cluster_nodes WHERE node_id=?",
                (node_id,)).fetchone()
        if row is None or row["removed_at"] is not None:
            raise UnauthorizedError("Nodo de clúster no autorizado",
                                    code="cluster_unauthorized")
        expected = sign_peer(self._read_key(), method, path, timestamp,
                             body_sha256)
        if not hmac.compare_digest(expected, signature):
            raise UnauthorizedError("Firma de clúster no válida",
                                    code="cluster_unauthorized")
        return node_id

    def _peer_headers(self, method: str, path: str,
                      body: bytes) -> dict:
        timestamp = self._now()
        body_hash = hashlib.sha256(body).hexdigest()
        return {
            "X-Cluster-Node": self.node_id,
            "X-Cluster-Id": self.state()["cluster_id"],
            "X-Cluster-Timestamp": str(timestamp),
            "X-Cluster-Signature": sign_peer(
                self._read_key(), method, path, timestamp, body_hash),
        }

    def _peer_request(self, base_url: str, method: str, path: str,
                      body: dict | None = None, *, auth: bool = True,
                      timeout: float = 15.0):
        raw = json.dumps(body, ensure_ascii=False).encode() \
            if body is not None else b""
        headers = {"Content-Type": "application/json"}
        if auth:
            headers.update(self._peer_headers(method, path, raw))
        parsed = urllib.parse.urlparse(base_url)
        conn = http.client.HTTPConnection(
            parsed.hostname, parsed.port or 80, timeout=timeout)
        try:
            conn.request(method, path, body=raw if raw else None,
                         headers=headers)
            response = conn.getresponse()
            data = response.read()
        finally:
            conn.close()
        try:
            payload = json.loads(data.decode("utf-8")) if data else {}
        except Exception:
            payload = {}
        if response.status >= 400:
            message = payload.get("error") or payload.get("message") \
                or f"HTTP {response.status}"
            raise ValidationError(
                f"El nodo respondió {response.status}: {message}",
                code="peer_request_failed", peer_status=response.status)
        return payload

    # -- sincronización --------------------------------------------------
    def peer_sync(self, node_id: str, payload: dict) -> dict:
        """Respuesta anti-entropía: qué te envío y qué quiero de ti."""
        if payload.get("cluster_id") != self.state()["cluster_id"]:
            raise UnauthorizedError("Clúster distinto",
                                    code="cluster_mismatch")
        self.scan_catalog()
        inventory = self.refresh_self_replicas()
        node_info = payload.get("node") or {}
        node_info["node_id"] = node_id
        with self.db.connect() as conn:
            self._upsert_node(conn, node_info)
            for gossip in payload.get("nodes") or []:
                self._upsert_node(conn, gossip, gossip=True)
        their_digest = payload.get("digest") or {}
        our_digest = self.catalog_digest()
        send_keys, want_keys = [], []
        for key, (vector, digest, deleted) in our_digest.items():
            theirs = their_digest.get(key)
            if theirs is None:
                send_keys.append(key)
            else:
                comparison = vector_compare(vector, theirs[0])
                if comparison in ("dominates", "concurrent") or (
                        comparison == "equal" and digest != theirs[1]):
                    send_keys.append(key)
        for key, (vector, digest, deleted) in their_digest.items():
            ours = our_digest.get(key)
            if ours is None:
                want_keys.append(key)
            else:
                comparison = vector_compare(vector, ours[0])
                if comparison in ("dominates", "concurrent") or (
                        comparison == "equal" and digest != ours[1]):
                    want_keys.append(key)
        result = {
            "node": self.self_info(),
            "entries": self.catalog_entries(send_keys),
            "want": want_keys,
            "replicas": inventory,
            "nodes": [n for n in self.nodes() if not n["is_self"]],
            "replica_factor": int(self.state()["replica_factor"]),
        }
        if self.compute is not None:
            result["compute"] = self.compute.peer_sync(
                payload.get("compute") or {})
        return result

    def peer_push(self, node_id: str, payload: dict) -> dict:
        if payload.get("cluster_id") != self.state()["cluster_id"]:
            raise UnauthorizedError("Clúster distinto",
                                    code="cluster_mismatch")
        node_info = payload.get("node") or {}
        node_info["node_id"] = node_id
        with self.db.connect() as conn:
            self._upsert_node(conn, node_info)
            for gossip in payload.get("nodes") or []:
                self._upsert_node(conn, gossip, gossip=True)
        result = self.apply_entries(payload.get("entries") or [],
                                    from_node=node_id)
        self._record_peer_replicas(node_id, payload.get("replicas") or [])
        if self.compute is not None:
            self.compute.peer_push(payload.get("compute") or {})
        self.scan_catalog()
        return {"node": self.self_info(), **result}

    def sync_with_peer(self, node_id: str) -> dict:
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM cluster_nodes WHERE node_id=?",
                (node_id,)).fetchone()
        if row is None or row["removed_at"] is not None:
            raise NotFoundError("Nodo no encontrado",
                                code="cluster_node_not_found")
        base_url = row["base_url"]
        if not base_url:
            raise ValidationError("Nodo sin URL conocida",
                                  code="cluster_node_no_url")
        self.scan_catalog()
        inventory = self.refresh_self_replicas()
        started = time.monotonic()
        try:
            response = self._peer_request(base_url, "POST",
                                          "/api/cluster/peer/sync", body={
                "cluster_id": self.state()["cluster_id"],
                "node": self.self_info(),
                "digest": self.catalog_digest(),
                "nodes": [n for n in self.nodes() if not n["is_self"]],
                "compute": (self.compute.sync_payload()
                            if self.compute is not None else {}),
            })
            latency_ms = int((time.monotonic() - started) * 1000)
            applied = self.apply_entries(response.get("entries") or [],
                                         from_node=node_id)
            peer_info = response.get("node") or {}
            peer_info["node_id"] = node_id
            peer_info["base_url"] = base_url
            peer_info["last_latency_ms"] = latency_ms
            peer_info["last_seen_at"] = self._now()
            with self.db.connect() as conn:
                self._upsert_node(conn, peer_info)
                for gossip in response.get("nodes") or []:
                    self._upsert_node(conn, gossip, gossip=True)
                conn.execute(
                    "UPDATE cluster_nodes SET sync_ok=sync_ok+1,"
                    "last_latency_ms=?,last_seen_at=? WHERE node_id=?",
                    (latency_ms, self._now(), node_id))
            self._record_peer_replicas(node_id,
                                       response.get("replicas") or [])
            compute_want = []
            if self.compute is not None:
                compute_want = self.compute.apply_sync_response(
                    response.get("compute") or {})
            want = response.get("want") or []
            push_result = self._peer_request(
                base_url, "POST", "/api/cluster/peer/push", body={
                    "cluster_id": self.state()["cluster_id"],
                    "node": self.self_info(),
                    "entries": self.catalog_entries(want),
                    "replicas": inventory,
                    "nodes": [n for n in self.nodes()
                              if not n["is_self"]],
                    "compute": {
                        "entries": (self.compute._entries(compute_want)
                                    if self.compute is not None
                                    else []),
                        **(self.compute.sync_payload()
                           if self.compute is not None else {}),
                    },
                })
            self.scan_catalog()
            return {"node_id": node_id, "ok": True,
                    "latency_ms": latency_ms,
                    "received": applied,
                    "sent": len(want),
                    "push": {k: push_result.get(k) for k in
                             ("applied", "conflicts", "ignored")}}
        except Exception as exc:
            with self.db.connect() as conn:
                # Fallo de sincronización = offline ya, no dentro de
                # la ventana: evacuar/retirar no debe fiarse de un
                # inventario de réplicas stale de un nodo caído.
                conn.execute(
                    "UPDATE cluster_nodes SET sync_fail=sync_fail+1,"
                    "last_seen_at=MIN(COALESCE(last_seen_at,0),?) "
                    "WHERE node_id=?",
                    (self._now() - ONLINE_WINDOW_SECONDS - 1, node_id))
            return {"node_id": node_id, "ok": False,
                    "error": str(exc)[:300]}

    def sync_now(self) -> dict:
        discovered = self.discover_peers()
        results = []
        for node in self.nodes():
            if node["is_self"] or node["removed_at"]:
                continue
            results.append(self.sync_with_peer(node["node_id"]))
        return {"discovered": discovered, "results": results,
                "cluster": self.status()}

    def discover_peers(self, timeout: float = 1.2) -> list[dict]:
        """Descubrimiento LAN de nodos por broadcast UDP existente.

        Actualiza URL/última vez de nodos ya conocidos del clúster;
        un NestStore desconocido se anuncia pero NO se une solo.
        """
        found = []
        sock = None
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            sock.settimeout(timeout)
            request = json.dumps({
                "service": "neststore",
                "nonce": secrets.token_hex(4)}).encode()
            sock.sendto(request, ("255.255.255.255",
                                  self.config.discovery_udp_port))
            deadline = time.monotonic() + timeout
            while time.monotonic() < deadline:
                try:
                    packet, addr = sock.recvfrom(4096)
                except (socket.timeout, OSError):
                    break
                try:
                    payload = json.loads(packet.decode("utf-8"))
                except Exception:
                    continue
                server_id = payload.get("server_id")
                if not server_id or server_id == self.node_id:
                    continue
                port = int(payload.get("port") or 8080)
                entry = {
                    "node_id": server_id,
                    "base_url": f"http://{addr[0]}:{port}",
                    "cluster_id": payload.get("cluster_id"),
                    "version": payload.get("version"),
                    "known": False,
                }
                with self.db.connect() as conn:
                    row = conn.execute(
                        "SELECT node_id FROM cluster_nodes WHERE node_id=? "
                        "AND removed_at IS NULL", (server_id,)).fetchone()
                    if row and payload.get("cluster_id") == \
                            self.state()["cluster_id"]:
                        entry["known"] = True
                        conn.execute(
                            "UPDATE cluster_nodes SET base_url=?,"
                            "last_seen_at=?,updated_at=? WHERE node_id=?",
                            (entry["base_url"], self._now(), self._now(),
                             server_id))
                found.append(entry)
        except OSError:
            return found
        finally:
            if sock is not None:
                try:
                    sock.close()
                except Exception:
                    pass
        return found

    # -- transferencia de objetos ---------------------------------------
    def fetch_object(self, sha256: str, size: int,
                     from_node_id: str) -> bool:
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT base_url FROM cluster_nodes WHERE node_id=?",
                (from_node_id,)).fetchone()
        if row is None or not row["base_url"]:
            return False
        path = f"/api/cluster/peer/objects/{sha256}"
        headers = self._peer_headers("GET", path, b"")
        parsed = urllib.parse.urlparse(row["base_url"])
        conn_http = http.client.HTTPConnection(
            parsed.hostname, parsed.port or 80, timeout=60)
        target = self.storage.object_path_for(sha256)
        target.parent.mkdir(parents=True, exist_ok=True)
        tmp = target.with_name(f".{sha256}.{uuid.uuid4().hex}.tmp")
        digest = hashlib.sha256()
        received = 0
        try:
            conn_http.request("GET", path, headers=headers)
            response = conn_http.getresponse()
            if response.status != 200:
                response.read()
                return False
            with tmp.open("wb") as handle:
                while True:
                    chunk = response.read(1024 * 1024)
                    if not chunk:
                        break
                    digest.update(chunk)
                    received += len(chunk)
                    handle.write(chunk)
                handle.flush()
                os.fsync(handle.fileno())
        except OSError:
            tmp.unlink(missing_ok=True)
            return False
        finally:
            conn_http.close()
        if received != size or digest.hexdigest() != sha256:
            tmp.unlink(missing_ok=True)
            return False
        os.replace(tmp, target)
        with self.db.connect() as conn:
            conn.execute(
                """INSERT OR REPLACE INTO cluster_replicas(
                   sha256,node_id,size,status,verified_at)
                   VALUES(?,?,?,'present',?)""",
                (sha256, self.node_id, size, self._now()))
        return True

    def push_object(self, sha256: str, size: int,
                    to_node_id: str) -> bool:
        source = self.storage.object_path_for(sha256)
        if Storage.object_size_if_regular(source) != size:
            return False
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT base_url FROM cluster_nodes WHERE node_id=?",
                (to_node_id,)).fetchone()
        if row is None or not row["base_url"]:
            return False
        path = f"/api/cluster/peer/objects/{sha256}"
        # La firma usa el SHA del camino (= hash del cuerpo válido);
        # el receptor verifica el hash real al recibir en streaming.
        timestamp = self._now()
        headers = {
            "Content-Type": "application/octet-stream",
            "Content-Length": str(size),
            "X-Cluster-Node": self.node_id,
            "X-Cluster-Id": self.state()["cluster_id"],
            "X-Cluster-Timestamp": str(timestamp),
            "X-Cluster-Signature": sign_peer(
                self._read_key(), "PUT", path, timestamp, sha256),
        }
        parsed = urllib.parse.urlparse(row["base_url"])
        conn_http = http.client.HTTPConnection(
            parsed.hostname, parsed.port or 80, timeout=120)
        try:
            conn_http.putrequest("PUT", path)
            for name, value in headers.items():
                conn_http.putheader(name, value)
            conn_http.endheaders()
            with source.open("rb") as handle:
                while True:
                    chunk = handle.read(1024 * 1024)
                    if not chunk:
                        break
                    conn_http.send(chunk)
            response = conn_http.getresponse()
            response.read()
            ok = response.status in (200, 201)
        except OSError:
            ok = False
        finally:
            conn_http.close()
        if ok:
            with self.db.connect() as conn:
                conn.execute(
                    """INSERT OR REPLACE INTO cluster_replicas(
                       sha256,node_id,size,status,verified_at)
                       VALUES(?,?,?,'present',?)""",
                    (sha256, to_node_id, size, self._now()))
        return ok

    def receive_object(self, sha256: str, temp_path: Path,
                       actual_sha256: str, size: int) -> dict:
        if actual_sha256 != sha256:
            temp_path.unlink(missing_ok=True)
            raise ValidationError("SHA-256 del objeto no coincide",
                                  code="object_hash_mismatch")
        target = self.storage.object_path_for(sha256)
        target.parent.mkdir(parents=True, exist_ok=True)
        os.replace(temp_path, target)
        with self.db.connect() as conn:
            conn.execute(
                """INSERT OR REPLACE INTO cluster_replicas(
                   sha256,node_id,size,status,verified_at)
                   VALUES(?,?,?,'present',?)""",
                (sha256, self.node_id, size, self._now()))
        return {"stored": True, "sha256": sha256, "size": size}

    def peer_object_path(self, sha256: str) -> Path:
        path = self.storage.object_path_for(sha256)
        if not path.is_file():
            raise NotFoundError("Objeto no presente en este nodo",
                                code="object_not_present")
        return path

    def ensure_object(self, sha256: str, size: int) -> Path | None:
        """Objeto local o traído del par más rápido que lo tenga."""
        path = self.storage.object_path_for(sha256)
        if Storage.object_size_if_regular(path) == size:
            return path
        replicas = self.replica_map().get(sha256, set())
        nodes = {n["node_id"]: n for n in self.nodes()}
        holders = [nodes[nid] for nid in replicas
                   if nid in nodes and nid != self.node_id
                   and not nodes[nid]["removed_at"]]
        holders.sort(key=lambda n: (
            n["last_latency_ms"] if n["last_latency_ms"] is not None
            else 9999, n["load_score"]))
        for holder in holders:
            if self.fetch_object(sha256, size, holder["node_id"]):
                return path
        return None

    def peer_repair(self, payload: dict) -> dict:
        """Un par coordinador pide copiar un objeto a un destino."""
        sha256 = str(payload.get("sha256") or "")
        size = int(payload.get("size") or 0)
        target = str(payload.get("target_node_id") or "")
        if len(sha256) != 64 or size < 0 or not target:
            raise ValidationError("Petición de reparación no válida",
                                  code="invalid_repair")
        if target == self.node_id:
            holders = self.replica_map().get(sha256, set()) - {self.node_id}
            for holder in sorted(holders):
                if self.fetch_object(sha256, size, holder):
                    return {"copied": True, "sha256": sha256}
            return {"copied": False, "sha256": sha256}
        return {"copied": self.push_object(sha256, size, target),
                "sha256": sha256}

    # -- reparación / rebalanceo / evacuación ---------------------------
    def repair_once(self, max_objects: int | None = None,
                    max_bytes: int | None = None) -> dict:
        max_objects = max_objects or self.config.cluster_repair_max_objects
        max_bytes = max_bytes or self.config.cluster_repair_max_bytes
        self.scan_catalog()
        self.refresh_self_replicas()
        state = self.state()
        factor = int(state["replica_factor"])
        nodes = self.nodes()
        eligible = [n for n in nodes
                    if not n["removed_at"] and not n["evacuating"]]
        online = {n["node_id"]: n for n in eligible if n["online"]}
        replicas = self.replica_map()
        objects = self.live_objects()
        copied = copied_bytes = checked = 0
        errors: list[str] = []
        # Primero los objetos con menos copias (más riesgo).
        def holder_count(obj):
            holders = replicas.get(obj["sha256"], set()) & set(online)
            if self.local_object_present(obj["sha256"], obj["size"]):
                holders = holders | {self.node_id}
            return len(holders)
        for obj in sorted(objects, key=lambda o: (holder_count(o),
                                                  o["sha256"])):
            if copied >= max_objects or copied_bytes >= max_bytes:
                break
            checked += 1
            sha, size = obj["sha256"], obj["size"]
            holders = replicas.get(sha, set()) & set(online)
            if self.local_object_present(sha, size):
                holders = holders | {self.node_id}
            else:
                holders = holders - {self.node_id}
            needed = min(factor, len(eligible)) - len(holders)
            if needed <= 0 or not holders:
                continue
            ranking = placement_ranking(sha, eligible)
            targets = [nid for nid in ranking
                       if nid in online and nid not in holders][:needed]
            for target in targets:
                if copied >= max_objects or \
                        copied_bytes + size > max_bytes and copied > 0:
                    break
                ok = False
                if target == self.node_id:
                    for holder in sorted(holders):
                        if holder != self.node_id and \
                                self.fetch_object(sha, size, holder):
                            ok = True
                            break
                elif self.node_id in holders:
                    ok = self.push_object(sha, size, target)
                else:
                    holder = sorted(holders)[0]
                    holder_url = online[holder]["base_url"]
                    try:
                        result = self._peer_request(
                            holder_url, "POST",
                            "/api/cluster/peer/repair", body={
                                "sha256": sha, "size": size,
                                "target_node_id": target})
                        ok = bool(result.get("copied"))
                    except Exception as exc:
                        errors.append(str(exc)[:200])
                if ok:
                    copied += 1
                    copied_bytes += size
                    holders = holders | {target}
                    replicas.setdefault(sha, set()).add(target)
                else:
                    errors.append(f"sin copia de {sha[:12]} a {target[:8]}")
        status = self.object_status(nodes)
        return {"checked": checked, "copied": copied,
                "copied_bytes": copied_bytes, "errors": errors[:20],
                "objects": status}

    def evacuate_node(self, node_id: str) -> dict:
        if node_id == self.node_id:
            raise ValidationError(
                "Evacúa este nodo desde otro nodo del clúster",
                code="evacuate_self")
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM cluster_nodes WHERE node_id=?",
                (node_id,)).fetchone()
            if row is None or row["removed_at"] is not None:
                raise NotFoundError("Nodo no encontrado",
                                    code="cluster_node_not_found")
            conn.execute(
                "UPDATE cluster_nodes SET evacuating=1,updated_at=? "
                "WHERE node_id=?", (self._now(), node_id))
        # Avisar a los pares (gossip) y reparar sin contar ese nodo.
        self.sync_now()
        repair = self.repair_once(
            max_objects=10_000, max_bytes=64 * 1024**3)
        progress = self.evacuation_progress(node_id)
        return {"evacuating": True, "node_id": node_id,
                "repair": repair, "progress": progress}

    def evacuation_progress(self, node_id: str) -> dict:
        state = self.state()
        factor = int(state["replica_factor"])
        nodes = self.nodes()
        eligible = [n for n in nodes if not n["removed_at"]
                    and not n["evacuating"]]
        online_ids = {n["node_id"] for n in eligible if n["online"]}
        replicas = self.replica_map()
        blocking = []
        for obj in self.live_objects():
            holders = replicas.get(obj["sha256"], set())
            if self.local_object_present(obj["sha256"], obj["size"]):
                holders = holders | {self.node_id}
            elsewhere = holders & online_ids
            if len(elsewhere) < min(factor, max(1, len(eligible))):
                blocking.append(obj["sha256"])
        return {"node_id": node_id,
                "blocking_objects": len(blocking),
                "complete": len(blocking) == 0,
                "sample_blocking": blocking[:10]}

    def remove_node(self, node_id: str) -> dict:
        if node_id == self.node_id:
            raise ValidationError("No puedes retirar este nodo desde sí mismo",
                                  code="remove_self")
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM cluster_nodes WHERE node_id=?",
                (node_id,)).fetchone()
            if row is None:
                raise NotFoundError("Nodo no encontrado",
                                    code="cluster_node_not_found")
            if row["removed_at"] is not None:
                return {"removed": True, "node_id": node_id,
                        "already_removed": True}
        progress = self.evacuation_progress(node_id)
        if not progress["complete"]:
            raise ConflictError(
                "Evacuación incompleta: aún hay objetos sin las "
                "réplicas deseadas fuera de ese nodo; no se retira",
                code="evacuation_incomplete",
                blocking_objects=progress["blocking_objects"])
        with self.db.connect() as conn:
            conn.execute(
                "UPDATE cluster_nodes SET removed_at=?,evacuating=0,"
                "updated_at=? WHERE node_id=?",
                (self._now(), self._now(), node_id))
            conn.execute(
                "DELETE FROM cluster_replicas WHERE node_id=?",
                (node_id,))
        self.sync_now()
        return {"removed": True, "node_id": node_id,
                "bytes_deleted": False,
                "note": "Los bytes siguen en ese móvil hasta que lo "
                        "borres tú; el clúster ya no lo usa."}

    # -- segundo plano ---------------------------------------------------
    def schedule_repair(self) -> None:
        if self._repair_scheduled.is_set():
            return
        self._repair_scheduled.set()

        def run():
            try:
                time.sleep(2)
                # Catálogo primero (lo subido aquí se ve en todos),
                # reparación después.
                for node in self.nodes():
                    if not node["is_self"] and not node["removed_at"]:
                        self.sync_with_peer(node["node_id"])
                self.repair_once()
            except Exception:
                pass
            finally:
                self._repair_scheduled.clear()
        threading.Thread(target=run, name="cluster-repair",
                         daemon=True).start()

    def start_background(self) -> None:
        interval = int(self.config.cluster_sync_seconds or 0)
        if interval <= 0:
            return

        def run():
            while not self._background_stop.wait(interval):
                try:
                    nodes = [n for n in self.nodes()
                             if not n["is_self"] and not n["removed_at"]]
                    if nodes:
                        self.discover_peers()
                        for node in nodes:
                            self.sync_with_peer(node["node_id"])
                        self.repair_once()
                except Exception:
                    pass
        threading.Thread(target=run, name="cluster-sync",
                         daemon=True).start()
