"""Cómputo distribuido NestStore (1.30.0, fase 4 bloque B).

Cola de trabajos del clúster replicada por anti-entropía sobre la
misma sincronización HMAC del bloque A: cualquier nodo encola,
cualquier nodo con capacidad y política favorable reclama con
lease + fencing token y ejecuta de forma idempotente.

- Tipos: thumbnail (miniaturas Pillow), duplicates (dHash +
  exactos), ocr (tesseract si está instalado), labels/objetos
  (comando externo configurado; sin él la capacidad no existe y
  el trabajo queda en cola visible, nunca se finge), integrity
  (SHA-256 de la copia local) y transcode (ffmpeg 720p ligero).
- Planificador: capacidad (perfil/CPU/carga), batería, temperatura,
  Wi-Fi declarado y horario; afinidad de datos (quien tiene el
  objeto va primero, con ventana de espera acotada).
- Lease con heartbeat, reintento con backoff exponencial acotado
  y commit con fencing: un ejecutor zombi con token viejo no
  puede pisar el resultado de otro. Los efectos son idempotentes
  (derivados por SHA, análisis por sha+kind+versión), así que una
  doble ejecución concurrente converge al mismo estado.
- Servicios bajo demanda en cualquier nodo: colocación con
  afinidad de datos, migración con snapshot verificado por hash,
  copia standby en otro nodo y failover si el nodo cae.

Límites honestos: sin consenso fuerte (dos nodos aislados pueden
reclamar el mismo trabajo; el fencing + idempotencia lo resuelven
al reconectar), LAN HTTP sin cifrar como el resto del clúster, y
OCR/objetos solo donde la herramienta existe de verdad.
"""
from __future__ import annotations

import base64
import hashlib
import json
import os
import shutil
import subprocess
import threading
import time
import uuid
from pathlib import Path

from ..analysis import ALGO_VERSIONS, dhash64, phash_hex
from ..config import Config
from ..db import Database
from ..errors import (ConflictError, NotFoundError, ValidationError)
from ..storage import Storage

JOB_KINDS = ("thumbnail", "duplicates", "ocr", "labels",
             "integrity", "transcode")
HEAVY_KINDS = ("ocr", "labels", "transcode")
# Capacidad requerida por tipo (None = cualquier nodo).
KIND_CAPABILITY = {
    "thumbnail": "pillow",
    "duplicates": "pillow",
    "ocr": "tesseract",
    "labels": "labels_command",
    "integrity": None,
    "transcode": "ffmpeg",
}
MAX_ENQUEUE_BATCH = 500
MAX_SYNC_JOBS = 1000
AFFINITY_WAIT_SECONDS = 120
PROFILE_PARALLEL = {"low": 1, "medium": 2, "high": 4}
OCR_ALGO_VERSION = "tesseract-v1"
LABELS_ALGO_VERSION = "external-labels-v1"
TRANSCODE_KIND = "video-720p"


# ------------------------------------------------------------------
# Lógica pura del planificador (testeable sin red ni BD)
# ------------------------------------------------------------------

def in_schedule(hour: int, start: int, end: int) -> bool:
    """Ventana horaria [start, end); end<=start cruza medianoche.
    0-24 (o start==end) = siempre."""
    if start == end or (start <= 0 and end >= 24):
        return True
    if start < end:
        return start <= hour < end
    return hour >= start or hour < end


def policy_reasons(node: dict, settings: dict, kind: str,
                   hour: int) -> list[str]:
    """Motivos por los que un nodo NO debe ejecutar ahora ([]=ok).

    node: dict con battery_percent/battery_charging/temperature_c/
    network_type/online/capabilities. Batería/temperatura null =
    el móvil no lo expone: no bloquea (no se inventa el dato).
    """
    reasons: list[str] = []
    if not settings.get("enabled", True):
        reasons.append("cómputo desactivado")
    if not node.get("online", True):
        reasons.append("nodo sin conexión")
    capability = KIND_CAPABILITY.get(kind)
    caps = node.get("capabilities") or {}
    if capability and not caps.get(capability):
        reasons.append(f"sin capacidad {capability}")
    if not in_schedule(hour, int(settings.get("schedule_start_hour", 0)),
                       int(settings.get("schedule_end_hour", 24))):
        reasons.append("fuera de horario")
    battery = node.get("battery_percent")
    charging = bool(node.get("battery_charging"))
    minimum = int(settings.get("min_battery_percent", 20))
    if kind in HEAVY_KINDS:
        minimum = max(minimum, int(
            settings.get("heavy_min_battery_percent", 30)))
    if battery is not None and not charging and battery < minimum:
        reasons.append(f"batería {battery}% < {minimum}%")
    if settings.get("require_charging") and not charging \
            and battery is not None:
        reasons.append("requiere estar cargando")
    if kind in HEAVY_KINDS and settings.get(
            "heavy_requires_charging") and not charging \
            and battery is not None:
        reasons.append("trabajo pesado: requiere estar cargando")
    temp = node.get("temperature_c")
    max_temp = float(settings.get("max_temperature_c", 48))
    if temp is not None and temp > max_temp:
        reasons.append(f"temperatura {temp:.0f}°C > {max_temp:.0f}°C")
    if settings.get("wifi_only") and \
            node.get("network_type") in ("metered", "cellular"):
        reasons.append("red medida (solo Wi-Fi)")
    return reasons


def node_score(node: dict, job: dict) -> float:
    """Puntuación de asignación (mayor = mejor) para un trabajo."""
    score = 0.0
    profile = node.get("profile") or "low"
    score += {"low": 1.0, "medium": 2.0, "high": 3.0}.get(profile, 1.0)
    score += min(4, int(node.get("cpu_count") or 1)) * 0.25
    score -= float(node.get("load_score") or 0.5) * 2.0
    compute = node.get("compute") or {}
    score -= int(compute.get("running") or 0) * 1.5
    battery = node.get("battery_percent")
    if battery is not None:
        score += 0.5 if node.get("battery_charging") \
            else (battery - 50) / 100.0
    temp = node.get("temperature_c")
    if temp is not None and temp > 40:
        score -= (temp - 40) * 0.05
    free = int(node.get("free_bytes") or 0)
    score += min(1.0, free / float(32 * 1024**3))
    # Afinidad de datos: quien ya tiene el objeto no lo transfiere.
    if job.get("affinity_node_id") and \
            job["affinity_node_id"] == node.get("node_id"):
        score += 3.0
    if node.get("is_self"):
        score += 0.1
    return round(score, 4)


def choose_node(job: dict, nodes: list[dict], settings: dict,
                hour: int) -> dict:
    """Mejor nodo elegible para un trabajo + motivos del resto."""
    evaluated = []
    for node in nodes:
        if node.get("removed_at") or node.get("evacuating"):
            continue
        merged = {**node, **(node.get("compute") or {})}
        reasons = policy_reasons(merged, settings, job["kind"], hour)
        evaluated.append({
            "node_id": node["node_id"],
            "name": node.get("name") or node["node_id"][:8],
            "eligible": not reasons,
            "reasons": reasons,
            "score": node_score(node, job) if not reasons else None,
        })
    eligible = [e for e in evaluated if e["eligible"]]
    eligible.sort(key=lambda e: (-e["score"], e["node_id"]))
    return {
        "job_id": job.get("id"),
        "kind": job["kind"],
        "chosen_node_id": eligible[0]["node_id"] if eligible else None,
        "candidates": evaluated,
    }


def backoff_seconds(attempt: int, job_id: str = "") -> int:
    """Backoff exponencial acotado con jitter determinista."""
    base = min(3600, 30 * (2 ** max(0, attempt - 1)))
    jitter = int(hashlib.sha256(
        f"{job_id}:{attempt}".encode()).hexdigest()[:4], 16) % 30
    return base + jitter


def dedupe_key(kind: str, sha256: str | None, params: dict) -> str:
    raw = json.dumps(params or {}, sort_keys=True,
                     separators=(",", ":")).encode()
    digest = hashlib.sha256(raw).hexdigest()[:16]
    return f"{kind}:{sha256 or '-'}:{digest}"


class ComputeService:
    def __init__(self, config: Config, db: Database,
                 storage: Storage, cluster, analysis=None,
                 runtime=None, clock=time.time):
        self.config = config
        self.db = db
        self.storage = storage
        self.cluster = cluster
        self.analysis = analysis
        self.runtime = runtime
        self.clock = clock
        self._lock = threading.RLock()
        self._running: dict[str, threading.Thread] = {}
        self._stop = threading.Event()
        self._caps_cache: dict = {"at": 0.0, "value": None}
        self._ensure_settings()

    # -- utilidades ----------------------------------------------------
    def _now(self) -> int:
        return int(self.clock())

    def _hour(self) -> int:
        return time.localtime(self.clock()).tm_hour

    @property
    def node_id(self) -> str:
        return self.cluster.node_id

    def capabilities(self) -> dict:
        now = time.monotonic()
        if self._caps_cache["value"] is not None and \
                now - self._caps_cache["at"] < 300:
            return dict(self._caps_cache["value"])
        caps = {
            "pillow": bool(self.storage.pillow_available),
            "tesseract": bool(shutil.which("tesseract")),
            "ffmpeg": bool(shutil.which("ffmpeg")),
            "labels_command": bool(self.config.labels_command),
        }
        caps["kinds"] = [k for k in JOB_KINDS
                         if not KIND_CAPABILITY[k]
                         or caps[KIND_CAPABILITY[k]]]
        self._caps_cache.update(at=now, value=caps)
        return dict(caps)

    def max_parallel(self, settings: dict | None = None) -> int:
        settings = settings or self.settings()
        configured = int(settings.get("max_parallel") or 0)
        if configured > 0:
            return max(1, min(8, configured))
        profile = getattr(self.config, "effective_profile", "") \
            or self.config.profile
        return PROFILE_PARALLEL.get(profile, 1)

    # -- ajustes / política ---------------------------------------------
    def _ensure_settings(self) -> None:
        # Lectura primero: settings() se llama dentro de contextos
        # con transacción de escritura ajena; un INSERT OR IGNORE
        # incondicional bloquearía por el lock de SQLite.
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT id FROM cluster_compute_settings WHERE id=1"
            ).fetchone()
            if row is None:
                conn.execute(
                    "INSERT OR IGNORE INTO cluster_compute_settings(id) "
                    "VALUES(1)")

    def settings(self) -> dict:
        self._ensure_settings()
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM cluster_compute_settings WHERE id=1"
            ).fetchone()
        data = dict(row)
        for key in ("enabled", "auto_enqueue", "require_charging",
                    "heavy_requires_charging", "wifi_only"):
            data[key] = bool(data[key])
        data["max_parallel_effective"] = self.max_parallel(data)
        return data

    def set_settings(self, payload: dict) -> dict:
        current = self.settings()
        updates: dict = {}

        def _bool(key):
            if key in payload:
                updates[key] = 1 if payload[key] else 0

        def _int(key, lo, hi):
            if key in payload:
                try:
                    value = int(payload[key])
                except (TypeError, ValueError):
                    raise ValidationError(f"{key} no válido",
                                          code="invalid_compute_settings")
                if not lo <= value <= hi:
                    raise ValidationError(
                        f"{key} debe estar entre {lo} y {hi}",
                        code="invalid_compute_settings")
                updates[key] = value

        for key in ("enabled", "auto_enqueue", "require_charging",
                    "heavy_requires_charging", "wifi_only"):
            _bool(key)
        _int("max_parallel", 0, 8)
        _int("min_battery_percent", 0, 100)
        _int("heavy_min_battery_percent", 0, 100)
        _int("schedule_start_hour", 0, 23)
        _int("schedule_end_hour", 0, 24)
        if "max_temperature_c" in payload:
            try:
                temp = float(payload["max_temperature_c"])
            except (TypeError, ValueError):
                raise ValidationError("max_temperature_c no válido",
                                      code="invalid_compute_settings")
            if not 30 <= temp <= 70:
                raise ValidationError(
                    "max_temperature_c debe estar entre 30 y 70",
                    code="invalid_compute_settings")
            updates["max_temperature_c"] = temp
        if not updates:
            return {"settings": current}
        assignments = ", ".join(f"{k}=?" for k in updates)
        with self.db.connect() as conn:
            conn.execute(
                f"UPDATE cluster_compute_settings SET {assignments},"
                "updated_at=?,origin_node=? WHERE id=1",
                (*updates.values(), self._now(), self.node_id))
        return {"settings": self.settings()}

    def _apply_settings(self, remote: dict | None) -> None:
        """LWW por (updated_at, origin_node): la política viaja."""
        if not remote:
            return
        current = self.settings()
        if (int(remote.get("updated_at") or 0),
                str(remote.get("origin_node") or "")) <= (
                int(current.get("updated_at") or 0),
                str(current.get("origin_node") or "")):
            return
        keys = ("enabled", "auto_enqueue", "max_parallel",
                "min_battery_percent", "heavy_min_battery_percent",
                "require_charging", "heavy_requires_charging",
                "max_temperature_c", "wifi_only",
                "schedule_start_hour", "schedule_end_hour")
        values = []
        for key in keys:
            value = remote.get(key, current.get(key))
            values.append(int(value) if isinstance(value, bool)
                          else value)
        assignments = ", ".join(f"{k}=?" for k in keys)
        with self.db.connect() as conn:
            conn.execute(
                f"UPDATE cluster_compute_settings SET {assignments},"
                "updated_at=?,origin_node=? WHERE id=1",
                (*values, int(remote["updated_at"]),
                 str(remote.get("origin_node") or "")))

    # -- info propia para el gossip del clúster --------------------------
    def self_compute_info(self) -> dict:
        settings = self.settings()
        caps = self.capabilities()
        power = {}
        try:
            power = self.cluster._power_status()
        except Exception:
            pass
        node_view = {
            "online": True,
            "capabilities": caps,
            "battery_percent": power.get("battery_percent"),
            "battery_charging": power.get("battery_charging"),
            "temperature_c": power.get("temperature_c"),
            "network_type": self.config.compute_network_type,
        }
        # Política general (sin tipo): motivos que bloquean todo.
        reasons = [r for r in policy_reasons(
            node_view, settings, "integrity", self._hour())
            if "capacidad" not in r]
        ram_mb = None
        try:
            for line in Path("/proc/meminfo").read_text().splitlines():
                if line.startswith("MemTotal:"):
                    ram_mb = int(line.split()[1]) // 1024
                    break
        except Exception:
            pass
        services = []
        if self.runtime is not None:
            try:
                services = self.runtime.summaries()
            except Exception:
                services = []
        with self._lock:
            running = len([t for t in self._running.values()
                           if t.is_alive()])
        return {
            "capabilities": caps,
            "max_parallel": self.max_parallel(settings),
            "running": running,
            "network_type": self.config.compute_network_type,
            "cpu_count": os.cpu_count() or 1,
            "ram_total_mb": ram_mb,
            "policy_ok": not reasons,
            "policy_reasons": reasons,
            "enabled": settings["enabled"],
            "services": services,
        }

    def summary(self) -> dict:
        counts = self._counts()
        info = self.self_compute_info()
        return {
            "enabled": info["enabled"],
            "policy_ok": info["policy_ok"],
            "policy_reasons": info["policy_reasons"],
            "capabilities": info["capabilities"],
            "running_local": info["running"],
            "jobs": counts,
        }

    def _counts(self) -> dict:
        with self.db.connect() as conn:
            rows = conn.execute(
                "SELECT status, COUNT(*) c FROM cluster_jobs "
                "GROUP BY status").fetchall()
            by_kind = conn.execute(
                "SELECT kind, status, COUNT(*) c FROM cluster_jobs "
                "GROUP BY kind, status").fetchall()
        counts = {r["status"]: r["c"] for r in rows}
        for status in ("queued", "leased", "running", "done",
                       "failed", "cancelled"):
            counts.setdefault(status, 0)
        counts["by_kind"] = {}
        for row in by_kind:
            counts["by_kind"].setdefault(row["kind"], {})[
                row["status"]] = row["c"]
        return counts

    # -- encolado ---------------------------------------------------------
    def _representative(self, conn, sha256: str):
        return conn.execute(
            """SELECT * FROM files WHERE sha256=? AND deleted_at IS NULL
               ORDER BY favorite DESC, created_at ASC, id ASC LIMIT 1""",
            (sha256,)).fetchone()

    def _affinity_for(self, sha256: str | None) -> str | None:
        if not sha256:
            return None
        # El disco local manda: recién subido aún no está en el
        # inventario de réplicas, pero el objeto está aquí.
        if self.storage.object_path_for(sha256).is_file():
            return self.node_id
        holders = self.cluster.replica_map().get(sha256, set())
        if self.node_id in holders:
            return self.node_id
        online = {n["node_id"] for n in self.cluster.nodes()
                  if n["online"] and not n["removed_at"]}
        candidates = sorted(holders & online)
        return candidates[0] if candidates else (
            sorted(holders)[0] if holders else None)

    def enqueue_one(self, kind: str, *, sha256=None, file_id=None,
                    params=None, priority=0, force=False,
                    affinity=None) -> tuple[dict, bool]:
        """Encola idempotente por dedupe_key. Devuelve (job, creado)."""
        if kind not in JOB_KINDS:
            raise ValidationError(
                f"kind no válido ({'|'.join(JOB_KINDS)})",
                code="invalid_job_kind")
        params = params or {}
        if not isinstance(params, dict):
            raise ValidationError("params debe ser un objeto",
                                  code="invalid_job_params")
        with self.db.connect() as conn:
            if file_id and not sha256:
                row = conn.execute(
                    "SELECT sha256 FROM files WHERE id=?",
                    (file_id,)).fetchone()
                if row is None:
                    raise NotFoundError("Archivo no encontrado",
                                        code="file_not_found")
                sha256 = row["sha256"]
            if sha256 and not file_id:
                rep = self._representative(conn, sha256)
                file_id = rep["id"] if rep else None
        if affinity is None:
            affinity = self._affinity_for(sha256)
        key = dedupe_key(kind, sha256, params)
        now = self._now()
        with self._lock, self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            existing = conn.execute(
                "SELECT * FROM cluster_jobs WHERE dedupe_key=?",
                (key,)).fetchone()
            if existing is not None:
                if force and existing["status"] in (
                        "done", "failed", "cancelled"):
                    conn.execute(
                        """UPDATE cluster_jobs SET status='queued',
                           attempts=0, available_at=?, lease_owner=NULL,
                           lease_expires_at=NULL, error=NULL,
                           result_json=NULL, finished_at=NULL,
                           priority=?, affinity_node_id=?,
                           version=version+1, updated_at=?,
                           origin_node=? WHERE id=?""",
                        (now, int(priority), affinity, now,
                         self.node_id, existing["id"]))
                    row = conn.execute(
                        "SELECT * FROM cluster_jobs WHERE id=?",
                        (existing["id"],)).fetchone()
                    return self._job_dict(row), False
                return self._job_dict(existing), False
            job_id = str(uuid.uuid4())
            conn.execute(
                """INSERT INTO cluster_jobs(id,dedupe_key,kind,sha256,
                   file_id,params_json,priority,status,attempts,
                   max_attempts,available_at,affinity_node_id,
                   created_by,created_at,updated_at,origin_node,version)
                   VALUES(?,?,?,?,?,?,?,'queued',0,5,?,?,?,?,?,?,1)""",
                (job_id, key, kind, sha256, file_id,
                 json.dumps(params, ensure_ascii=False), int(priority),
                 now, affinity, self.node_id, now, now, self.node_id))
            row = conn.execute(
                "SELECT * FROM cluster_jobs WHERE id=?",
                (job_id,)).fetchone()
        return self._job_dict(row), True

    def _scope_targets(self, kind: str, limit: int) -> list[dict]:
        """Objetos pendientes para un tipo (lote acotado)."""
        with self.db.connect() as conn:
            if kind == "thumbnail":
                rows = conn.execute(
                    """SELECT sha256, MIN(id) file_id FROM files
                       WHERE deleted_at IS NULL AND mime LIKE 'image/%'
                         AND (thumb_path IS NULL OR preview_path IS NULL)
                       GROUP BY sha256 ORDER BY sha256 LIMIT ?""",
                    (limit,)).fetchall()
            elif kind in ("ocr", "labels", "duplicates"):
                analysis_kind = {"ocr": "ocr", "labels": "labels",
                                 "duplicates": "phash"}[kind]
                versions = [ALGO_VERSIONS[analysis_kind]]
                if kind == "ocr":
                    versions.append(OCR_ALGO_VERSION)
                if kind == "labels":
                    versions.append(LABELS_ALGO_VERSION)
                marks = ",".join("?" * len(versions))
                rows = conn.execute(
                    f"""SELECT f.sha256, MIN(f.id) file_id FROM files f
                        WHERE f.deleted_at IS NULL
                          AND f.mime LIKE 'image/%'
                          AND NOT EXISTS (
                            SELECT 1 FROM analysis_results a
                             WHERE a.sha256=f.sha256 AND a.kind=?
                               AND a.algo_version IN ({marks})
                               AND a.status='done')
                        GROUP BY f.sha256 ORDER BY f.sha256 LIMIT ?""",
                    (analysis_kind, *versions, limit)).fetchall()
            elif kind == "integrity":
                rows = conn.execute(
                    """SELECT sha256, MIN(id) file_id FROM files
                       WHERE deleted_at IS NULL
                       GROUP BY sha256 ORDER BY sha256 LIMIT ?""",
                    (limit,)).fetchall()
            elif kind == "transcode":
                rows = conn.execute(
                    """SELECT f.sha256, MIN(f.id) file_id FROM files f
                       WHERE f.deleted_at IS NULL
                         AND f.mime LIKE 'video/%'
                         AND NOT EXISTS (
                           SELECT 1 FROM cluster_artifacts a
                            WHERE a.sha256=f.sha256 AND a.kind=?)
                       GROUP BY f.sha256 ORDER BY f.sha256 LIMIT ?""",
                    (TRANSCODE_KIND, limit)).fetchall()
            else:
                rows = []
        return [{"sha256": r["sha256"], "file_id": r["file_id"]}
                for r in rows]

    def enqueue(self, payload: dict) -> dict:
        kind = str(payload.get("kind") or "").strip().lower()
        if kind == "objects":  # alias del roadmap
            kind = "labels"
        if kind not in JOB_KINDS:
            raise ValidationError(
                f"kind no válido ({'|'.join(JOB_KINDS)}|objects)",
                code="invalid_job_kind")
        priority = int(payload.get("priority") or 0)
        force = bool(payload.get("force"))
        params = payload.get("params") or {}
        targets: list[dict] = []
        if payload.get("file_id") or payload.get("sha256"):
            targets = [{"file_id": payload.get("file_id"),
                        "sha256": payload.get("sha256")}]
        elif payload.get("file_ids"):
            ids = payload["file_ids"]
            if not isinstance(ids, list) or len(ids) > MAX_ENQUEUE_BATCH:
                raise ValidationError("file_ids no válido o demasiado",
                                      code="invalid_job_targets")
            targets = [{"file_id": fid} for fid in ids]
        else:
            limit = int(payload.get("limit") or 100)
            limit = max(1, min(MAX_ENQUEUE_BATCH, limit))
            targets = self._scope_targets(kind, limit)
        created = existing = 0
        jobs = []
        for target in targets:
            job, was_created = self.enqueue_one(
                kind, sha256=target.get("sha256"),
                file_id=target.get("file_id"), params=params,
                priority=priority, force=force)
            created += 1 if was_created else 0
            existing += 0 if was_created else 1
            if len(jobs) < 50:
                jobs.append(job)
        return {"kind": kind, "created": created,
                "existing": existing, "targets": len(targets),
                "jobs": jobs}

    def enqueue_for_file(self, file_row: dict) -> None:
        """Auto-encolado tras subida: miniatura + duplicados.

        Barato e idempotente; si la política no permite ejecutar
        ahora, el trabajo espera en la cola del clúster.
        """
        try:
            if not self.settings()["auto_enqueue"]:
                return
            mime = str(file_row.get("mime") or "")
            if not mime.startswith("image/"):
                return
            for kind in ("thumbnail", "duplicates"):
                self.enqueue_one(
                    kind, sha256=file_row.get("sha256"),
                    file_id=file_row.get("id"), priority=-1)
        except Exception:
            pass  # nunca bloquear una subida por la cola

    # -- consulta / control ------------------------------------------------
    def _job_dict(self, row) -> dict:
        data = dict(row)
        data["params"] = json.loads(data.pop("params_json") or "{}")
        raw_result = data.pop("result_json")
        data["result"] = json.loads(raw_result) if raw_result else None
        data.pop("dedupe_key", None)
        return data

    def jobs(self, query: dict | None = None) -> dict:
        query = query or {}

        def first(key):
            values = query.get(key)
            if isinstance(values, list):
                return values[0] if values else None
            return values

        clauses, params = [], []
        if first("status"):
            clauses.append("status=?")
            params.append(str(first("status")))
        if first("kind"):
            kind = str(first("kind"))
            clauses.append("kind=?")
            params.append("labels" if kind == "objects" else kind)
        try:
            limit = max(1, min(200, int(first("limit") or 50)))
        except (TypeError, ValueError):
            limit = 50
        where = f"WHERE {' AND '.join(clauses)}" if clauses else ""
        with self.db.connect() as conn:
            rows = conn.execute(
                f"""SELECT * FROM cluster_jobs {where}
                    ORDER BY CASE status WHEN 'running' THEN 0
                      WHEN 'leased' THEN 1 WHEN 'queued' THEN 2
                      ELSE 3 END,
                      priority DESC, created_at DESC LIMIT ?""",
                (*params, limit)).fetchall()
        return {"jobs": [self._job_dict(r) for r in rows],
                "counts": self._counts()}

    def get_job(self, job_id: str) -> dict:
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM cluster_jobs WHERE id=?",
                (job_id,)).fetchone()
        if row is None:
            raise NotFoundError("Trabajo no encontrado",
                                code="job_not_found")
        return self._job_dict(row)

    def cancel_job(self, job_id: str) -> dict:
        now = self._now()
        with self._lock, self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            row = conn.execute(
                "SELECT * FROM cluster_jobs WHERE id=?",
                (job_id,)).fetchone()
            if row is None:
                raise NotFoundError("Trabajo no encontrado",
                                    code="job_not_found")
            if row["status"] in ("done", "cancelled"):
                return {"job": self._job_dict(row), "cancelled": False}
            conn.execute(
                """UPDATE cluster_jobs SET status='cancelled',
                   lease_owner=NULL, lease_expires_at=NULL,
                   finished_at=?, version=version+1, updated_at=?,
                   origin_node=? WHERE id=?""",
                (now, now, self.node_id, job_id))
            row = conn.execute(
                "SELECT * FROM cluster_jobs WHERE id=?",
                (job_id,)).fetchone()
        return {"job": self._job_dict(row), "cancelled": True}

    def retry_job(self, job_id: str) -> dict:
        now = self._now()
        with self._lock, self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            row = conn.execute(
                "SELECT * FROM cluster_jobs WHERE id=?",
                (job_id,)).fetchone()
            if row is None:
                raise NotFoundError("Trabajo no encontrado",
                                    code="job_not_found")
            if row["status"] not in ("failed", "cancelled", "done"):
                raise ConflictError(
                    "Solo se reintenta un trabajo terminado",
                    code="job_not_retryable")
            conn.execute(
                """UPDATE cluster_jobs SET status='queued', attempts=0,
                   available_at=?, lease_owner=NULL,
                   lease_expires_at=NULL, error=NULL, result_json=NULL,
                   finished_at=NULL, version=version+1, updated_at=?,
                   origin_node=? WHERE id=?""",
                (now, now, self.node_id, job_id))
            row = conn.execute(
                "SELECT * FROM cluster_jobs WHERE id=?",
                (job_id,)).fetchone()
        return {"job": self._job_dict(row), "queued": True}

    # -- reclamación con lease/fencing --------------------------------------
    def _requeue_expired(self) -> int:
        now = self._now()
        with self._lock, self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            rows = conn.execute(
                """SELECT id, attempts, max_attempts FROM cluster_jobs
                   WHERE status IN ('leased','running')
                     AND lease_expires_at IS NOT NULL
                     AND lease_expires_at<?""", (now,)).fetchall()
            for row in rows:
                if row["attempts"] >= row["max_attempts"]:
                    conn.execute(
                        """UPDATE cluster_jobs SET status='failed',
                           error='lease caducado sin heartbeat',
                           lease_owner=NULL, lease_expires_at=NULL,
                           finished_at=?, version=version+1,
                           updated_at=?, origin_node=? WHERE id=?""",
                        (now, now, self.node_id, row["id"]))
                else:
                    conn.execute(
                        """UPDATE cluster_jobs SET status='queued',
                           available_at=?, lease_owner=NULL,
                           lease_expires_at=NULL,
                           error='lease caducado: reencolado',
                           version=version+1, updated_at=?,
                           origin_node=? WHERE id=?""",
                        (now + backoff_seconds(row["attempts"],
                                               row["id"]),
                         now, self.node_id, row["id"]))
        return len(rows)

    def _claim_next(self, settings: dict) -> dict | None:
        """Reclama el mejor trabajo ejecutable AQUÍ según política.

        Afinidad: si el objeto vive en otro nodo online, este nodo
        espera AFFINITY_WAIT_SECONDS antes de robárselo (evita
        transferencias innecesarias sin bloquear si aquel no puede).
        """
        now = self._now()
        caps = self.capabilities()
        power = {}
        try:
            power = self.cluster._power_status()
        except Exception:
            pass
        self_view = {
            "online": True, "capabilities": caps,
            "battery_percent": power.get("battery_percent"),
            "battery_charging": power.get("battery_charging"),
            "temperature_c": power.get("temperature_c"),
            "network_type": self.config.compute_network_type,
        }
        # Nodos online ANTES de la transacción: cluster.nodes()
        # lee settings/capacidades y no debe anidarse en el
        # BEGIN IMMEDIATE (deadlock de lock de escritura SQLite).
        online_ids = {n["node_id"] for n in self.cluster.nodes()
                      if n["online"] and not n["removed_at"]}
        with self._lock, self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            rows = conn.execute(
                """SELECT * FROM cluster_jobs
                   WHERE status='queued' AND available_at<=?
                   ORDER BY priority DESC, created_at ASC LIMIT 100""",
                (now,)).fetchall()
            for row in rows:
                job = self._job_dict(row)
                if policy_reasons(self_view, settings, job["kind"],
                                  self._hour()):
                    continue
                affinity = job.get("affinity_node_id")
                if affinity and affinity != self.node_id and \
                        now - int(job["created_at"]) < \
                        AFFINITY_WAIT_SECONDS:
                    if affinity in online_ids:
                        continue
                token = int(row["lease_token"]) + 1
                expires = now + int(self.config.compute_lease_seconds)
                conn.execute(
                    """UPDATE cluster_jobs SET status='running',
                       lease_owner=?, lease_token=?,
                       lease_expires_at=?, heartbeat_at=?,
                       attempts=attempts+1, version=version+1,
                       updated_at=?, origin_node=? WHERE id=?
                       AND status='queued'""",
                    (self.node_id, token, expires, now, now,
                     self.node_id, job["id"]))
                claimed = conn.execute(
                    "SELECT * FROM cluster_jobs WHERE id=?",
                    (job["id"],)).fetchone()
                if claimed["lease_owner"] == self.node_id and \
                        claimed["lease_token"] == token:
                    return self._job_dict(claimed)
        return None

    def _heartbeat(self, job_id: str, token: int) -> bool:
        now = self._now()
        with self.db.connect() as conn:
            cursor = conn.execute(
                """UPDATE cluster_jobs SET heartbeat_at=?,
                   lease_expires_at=?, updated_at=? WHERE id=?
                   AND lease_owner=? AND lease_token=?
                   AND status='running'""",
                (now, now + int(self.config.compute_lease_seconds),
                 now, job_id, self.node_id, token))
            return cursor.rowcount > 0

    def _commit(self, job: dict, result: dict) -> bool:
        """Commit con fencing: token viejo = commit rechazado."""
        now = self._now()
        with self._lock, self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            cursor = conn.execute(
                """UPDATE cluster_jobs SET status='done',
                   result_json=?, error=NULL, lease_owner=NULL,
                   lease_expires_at=NULL, finished_at=?,
                   version=version+1, updated_at=?, origin_node=?
                   WHERE id=? AND lease_owner=? AND lease_token=?
                   AND status='running'""",
                (json.dumps(result, ensure_ascii=False)[:8000], now,
                 now, self.node_id, job["id"], self.node_id,
                 job["lease_token"]))
            return cursor.rowcount > 0

    def _fail(self, job: dict, error: str) -> bool:
        now = self._now()
        attempts = int(job["attempts"])
        exhausted = attempts >= int(job["max_attempts"])
        with self._lock, self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            if exhausted:
                cursor = conn.execute(
                    """UPDATE cluster_jobs SET status='failed',
                       error=?, lease_owner=NULL,
                       lease_expires_at=NULL, finished_at=?,
                       version=version+1, updated_at=?, origin_node=?
                       WHERE id=? AND lease_owner=? AND lease_token=?
                       AND status='running'""",
                    (error[:500], now, now, self.node_id, job["id"],
                     self.node_id, job["lease_token"]))
            else:
                cursor = conn.execute(
                    """UPDATE cluster_jobs SET status='queued',
                       error=?, lease_owner=NULL,
                       lease_expires_at=NULL, available_at=?,
                       version=version+1, updated_at=?, origin_node=?
                       WHERE id=? AND lease_owner=? AND lease_token=?
                       AND status='running'""",
                    (error[:500],
                     now + backoff_seconds(attempts, job["id"]),
                     now, self.node_id, job["id"], self.node_id,
                     job["lease_token"]))
            return cursor.rowcount > 0

    def run_once(self, max_jobs: int | None = None) -> dict:
        """Ejecuta sincrónicamente hasta N trabajos (UI/tests)."""
        settings = self.settings()
        limit = max_jobs or self.max_parallel(settings)
        limit = max(1, min(50, int(limit)))
        requeued = self._requeue_expired()
        done = failed = claimed = 0
        results = []
        for _ in range(limit):
            job = self._claim_next(settings)
            if job is None:
                break
            claimed += 1
            outcome = self._execute_claimed(job)
            results.append(outcome)
            if outcome["status"] == "done":
                done += 1
            else:
                failed += 1
        return {"claimed": claimed, "done": done, "failed": failed,
                "requeued_expired": requeued, "results": results,
                "counts": self._counts()}

    def _execute_claimed(self, job: dict) -> dict:
        stop = threading.Event()

        def beat():
            while not stop.wait(max(5, int(
                    self.config.compute_lease_seconds) // 3)):
                if not self._heartbeat(job["id"], job["lease_token"]):
                    break

        beater = threading.Thread(target=beat, daemon=True,
                                  name="compute-heartbeat")
        beater.start()
        started = time.monotonic()
        try:
            result = self._execute(job)
            committed = self._commit(job, result)
            return {"job_id": job["id"], "kind": job["kind"],
                    "status": "done" if committed else "fenced",
                    "node_id": self.node_id,
                    "duration_ms": int(
                        (time.monotonic() - started) * 1000),
                    "result": result}
        except Exception as exc:
            committed = self._fail(job, str(exc))
            return {"job_id": job["id"], "kind": job["kind"],
                    "status": "failed" if committed else "fenced",
                    "node_id": self.node_id,
                    "duration_ms": int(
                        (time.monotonic() - started) * 1000),
                    "error": str(exc)[:500]}
        finally:
            stop.set()

    def tick(self) -> dict:
        """Un ciclo del worker: reencola caducados y lanza en
        paralelo hasta max_parallel según perfil/política."""
        settings = self.settings()
        requeued = self._requeue_expired()
        launched = 0
        with self._lock:
            alive = {jid: t for jid, t in self._running.items()
                     if t.is_alive()}
            self._running = alive
            slots = self.max_parallel(settings) - len(alive)
        for _ in range(max(0, slots)):
            job = self._claim_next(settings)
            if job is None:
                break
            thread = threading.Thread(
                target=self._execute_claimed, args=(job,),
                daemon=True, name=f"compute-{job['kind']}")
            with self._lock:
                self._running[job["id"]] = thread
            thread.start()
            launched += 1
        return {"requeued_expired": requeued, "launched": launched}

    def start_background(self) -> None:
        interval = int(self.config.compute_poll_seconds or 0)
        if interval <= 0:
            return

        def run():
            while not self._stop.wait(interval):
                try:
                    self.tick()
                except Exception:
                    pass

        threading.Thread(target=run, name="cluster-compute",
                         daemon=True).start()

    # -- ejecutores ---------------------------------------------------------
    def _file_row(self, job: dict):
        with self.db.connect() as conn:
            if job.get("file_id"):
                row = conn.execute(
                    "SELECT * FROM files WHERE id=?",
                    (job["file_id"],)).fetchone()
                if row is not None:
                    return row
            if job.get("sha256"):
                return self._representative(conn, job["sha256"])
        return None

    def _ensure_object_local(self, job: dict, row) -> Path:
        """Objeto local o traído verificado del nodo que lo tenga."""
        sha, size = row["sha256"], int(row["size"])
        path = self.storage.object_path_for(sha)
        if Storage.object_size_if_regular(path) == size:
            return path
        ensured = self.cluster.ensure_object(sha, size)
        if ensured is None:
            raise RuntimeError(
                "objeto no disponible en ningún nodo online")
        return ensured

    def _execute(self, job: dict) -> dict:
        handler = {
            "thumbnail": self._exec_thumbnail,
            "duplicates": self._exec_duplicates,
            "ocr": self._exec_ocr,
            "labels": self._exec_labels,
            "integrity": self._exec_integrity,
            "transcode": self._exec_transcode,
        }[job["kind"]]
        return handler(job)

    def _exec_thumbnail(self, job: dict) -> dict:
        row = self._file_row(job)
        if row is None:
            raise RuntimeError("archivo ya no existe en el catálogo")
        self._ensure_object_local(job, row)
        # Reutiliza el pipeline de derivados existente (idempotente,
        # respeta derivados del cliente y no toca el original).
        self.storage.process_derivatives(row["id"])
        thumb, preview = self.storage.derivative_paths(row["sha256"])
        with self.db.connect() as conn:
            fresh = conn.execute(
                "SELECT thumb_path, preview_path, derivative_error "
                "FROM files WHERE id=?", (row["id"],)).fetchone()
        thumb_ok = bool(fresh and fresh["thumb_path"]
                        and Path(fresh["thumb_path"]).is_file())
        preview_ok = bool(fresh and fresh["preview_path"]
                          and Path(fresh["preview_path"]).is_file())
        if not (thumb_ok and preview_ok):
            raise RuntimeError(
                (fresh["derivative_error"] if fresh else None)
                or "no se generaron miniatura/preview")
        return {"thumb_bytes": Path(fresh["thumb_path"]).stat().st_size,
                "preview_bytes":
                    Path(fresh["preview_path"]).stat().st_size,
                "node_id": self.node_id}

    def _image_for_analysis(self, job: dict, row) -> Path:
        """Preview/miniatura si existe (barato); si no, el original."""
        for candidate in (row["preview_path"], row["thumb_path"]):
            if candidate and Path(candidate).is_file():
                return Path(candidate)
        return self._ensure_object_local(job, row)

    def _exec_duplicates(self, job: dict) -> dict:
        row = self._file_row(job)
        if row is None:
            raise RuntimeError("archivo ya no existe en el catálogo")
        from PIL import Image, ImageOps
        source = self._image_for_analysis(job, row)
        with Image.open(source) as image:
            gray = ImageOps.exif_transpose(image).convert("L") \
                .resize((9, 8))
            pixels = list(gray.getdata())
        value = dhash64([pixels[i * 9:(i + 1) * 9] for i in range(8)])
        if self.analysis is not None:
            self.analysis.submit_results({"results": [{
                "sha256": row["sha256"], "kind": "phash",
                "algo_version": ALGO_VERSIONS["phash"],
                "status": "done", "phash": phash_hex(value)}]})
        with self.db.connect() as conn:
            exact = conn.execute(
                """SELECT COUNT(*) c FROM files WHERE sha256=?
                   AND deleted_at IS NULL""",
                (row["sha256"],)).fetchone()["c"]
        return {"phash": phash_hex(value), "exact_copies": exact,
                "node_id": self.node_id}

    def _exec_ocr(self, job: dict) -> dict:
        row = self._file_row(job)
        if row is None:
            raise RuntimeError("archivo ya no existe en el catálogo")
        exe = shutil.which("tesseract")
        if not exe:
            raise RuntimeError("tesseract no instalado en este nodo")
        source = self._image_for_analysis(job, row)
        text = ""
        last_error = ""
        for lang in ("spa+eng", "eng"):
            try:
                proc = subprocess.run(
                    [exe, str(source), "stdout", "-l", lang,
                     "--psm", "3"],
                    capture_output=True, text=True, timeout=120)
            except subprocess.TimeoutExpired:
                raise RuntimeError("OCR: tesseract agotó 120 s")
            if proc.returncode == 0:
                text = proc.stdout or ""
                break
            last_error = (proc.stderr or "")[:200]
        else:
            raise RuntimeError(f"OCR falló: {last_error}")
        if self.analysis is not None:
            self.analysis.submit_results({"results": [{
                "sha256": row["sha256"], "kind": "ocr",
                "algo_version": OCR_ALGO_VERSION,
                "status": "done", "text": text[:60000]}]})
        # El resultado del trabajo no duplica el texto (privacidad y
        # tamaño de réplica): vive en analysis_results + FTS.
        return {"chars": len(text.strip()), "engine": "tesseract",
                "node_id": self.node_id}

    def _exec_labels(self, job: dict) -> dict:
        row = self._file_row(job)
        if row is None:
            raise RuntimeError("archivo ya no existe en el catálogo")
        command = list(self.config.labels_command or [])
        if not command:
            raise RuntimeError(
                "sin comando de etiquetado en este nodo "
                "(DRIVE_LABELS_CMD); la APK sigue con ML Kit")
        source = self._image_for_analysis(job, row)
        try:
            proc = subprocess.run(
                [*command, str(source)], capture_output=True,
                text=True, timeout=180)
        except subprocess.TimeoutExpired:
            raise RuntimeError("etiquetado: comando agotó 180 s")
        if proc.returncode != 0:
            raise RuntimeError(
                f"etiquetado falló: {(proc.stderr or '')[:200]}")
        try:
            labels = json.loads(proc.stdout or "[]")
        except ValueError:
            labels = [{"label": line.strip(), "confidence": 0.5}
                      for line in (proc.stdout or "").splitlines()
                      if line.strip()]
        if not isinstance(labels, list):
            raise RuntimeError("etiquetado: salida no es una lista")
        if self.analysis is not None:
            self.analysis.submit_results({"results": [{
                "sha256": row["sha256"], "kind": "labels",
                "algo_version": LABELS_ALGO_VERSION,
                "status": "done", "labels": labels[:50]}]})
        return {"labels": len(labels), "node_id": self.node_id}

    def _exec_integrity(self, job: dict) -> dict:
        """Verifica la copia LOCAL (no trae de otro nodo: eso
        enmascararía una réplica ausente o corrupta)."""
        row = self._file_row(job)
        sha = job.get("sha256") or (row["sha256"] if row else None)
        if not sha:
            raise RuntimeError("trabajo de integridad sin objeto")
        size = int(row["size"]) if row else None
        path = self.storage.object_path_for(sha)
        actual_size = Storage.object_size_if_regular(path)
        if actual_size is None:
            result = {"present": False, "ok": False,
                      "node_id": self.node_id}
        elif size is not None and actual_size != size:
            result = {"present": True, "ok": False,
                      "size_mismatch": True,
                      "expected_size": size,
                      "actual_size": actual_size,
                      "node_id": self.node_id}
        else:
            digest = Storage.sha256_file(path)
            result = {"present": True, "ok": digest == sha,
                      "checked_bytes": actual_size,
                      "node_id": self.node_id}
        status = "present" if result["ok"] else (
            "corrupt" if result["present"] else "missing")
        with self.db.connect() as conn:
            conn.execute(
                """INSERT OR REPLACE INTO cluster_replicas(
                   sha256,node_id,size,status,verified_at)
                   VALUES(?,?,?,?,?)""",
                (sha, self.node_id, size or actual_size or 0,
                 status, self._now()))
        if not result["ok"]:
            # Reparación desde un par sano; nunca se borra el objeto.
            try:
                self.cluster.schedule_repair()
            except Exception:
                pass
        return result

    def artifact_path(self, sha256: str, kind: str) -> Path:
        return (self.config.derivatives_dir / "transcoded"
                / f"{sha256}-{kind}.mp4")

    def _exec_transcode(self, job: dict) -> dict:
        row = self._file_row(job)
        if row is None:
            raise RuntimeError("archivo ya no existe en el catálogo")
        exe = shutil.which("ffmpeg")
        if not exe:
            raise RuntimeError("ffmpeg no instalado en este nodo")
        source = self._ensure_object_local(job, row)
        target = self.artifact_path(row["sha256"], TRANSCODE_KIND)
        if target.is_file() and target.stat().st_size > 0:
            digest = Storage.sha256_file(target)
            self._record_artifact(row["sha256"], TRANSCODE_KIND,
                                  target.stat().st_size, digest)
            return {"artifact": TRANSCODE_KIND,
                    "size": target.stat().st_size,
                    "artifact_sha256": digest, "cached": True,
                    "node_id": self.node_id}
        target.parent.mkdir(parents=True, exist_ok=True)
        tmp = target.with_name(f".{target.name}.{uuid.uuid4().hex}.tmp.mp4")
        timeout = max(120, min(3600, int(row["size"]) // (1024 * 1024) * 10))
        command = [
            exe, "-nostdin", "-y", "-i", str(source),
            "-vf", "scale='min(1280,iw)':'min(720,ih)':"
                   "force_original_aspect_ratio=decrease,"
                   "scale=trunc(iw/2)*2:trunc(ih/2)*2",
            "-c:v", "libx264", "-preset", "veryfast", "-crf", "28",
            "-c:a", "aac", "-b:a", "96k", "-movflags", "+faststart",
            str(tmp)]
        try:
            proc = subprocess.run(command, capture_output=True,
                                  text=True, timeout=timeout)
        except subprocess.TimeoutExpired:
            tmp.unlink(missing_ok=True)
            raise RuntimeError(f"transcodificación agotó {timeout} s")
        if proc.returncode != 0 or not tmp.is_file() \
                or tmp.stat().st_size == 0:
            tmp.unlink(missing_ok=True)
            raise RuntimeError(
                "ffmpeg falló: " + (proc.stderr or "")[-300:])
        os.replace(tmp, target)
        digest = Storage.sha256_file(target)
        self._record_artifact(row["sha256"], TRANSCODE_KIND,
                              target.stat().st_size, digest)
        return {"artifact": TRANSCODE_KIND,
                "size": target.stat().st_size,
                "artifact_sha256": digest,
                "source_size": int(row["size"]),
                "node_id": self.node_id}

    def _record_artifact(self, sha256, kind, size, artifact_sha):
        with self.db.connect() as conn:
            conn.execute(
                """INSERT OR REPLACE INTO cluster_artifacts(
                   sha256,kind,node_id,size,artifact_sha256,created_at)
                   VALUES(?,?,?,?,?,?)""",
                (sha256, kind, self.node_id, int(size), artifact_sha,
                 self._now()))

    def ensure_artifact(self, sha256: str, kind: str) -> Path | None:
        """Artefacto local o traído verificado del nodo que lo tenga."""
        local = self.artifact_path(sha256, kind)
        if local.is_file() and local.stat().st_size > 0:
            return local
        def known_rows():
            with self.db.connect() as conn:
                return conn.execute(
                    """SELECT * FROM cluster_artifacts WHERE sha256=?
                       AND kind=? AND node_id<>?""",
                    (sha256, kind, self.node_id)).fetchall()

        rows = known_rows()
        if not rows:
            # Anti-entropía bajo demanda: el artefacto puede existir
            # en un par y aún no haber llegado su metadato.
            try:
                self.cluster.sync_now()
                rows = known_rows()
            except Exception:
                pass
        for row in rows:
            if self._fetch_artifact(row):
                return local
        return None

    def _fetch_artifact(self, row) -> bool:
        import http.client
        import urllib.parse
        with self.db.connect() as conn:
            node = conn.execute(
                "SELECT base_url FROM cluster_nodes WHERE node_id=?",
                (row["node_id"],)).fetchone()
        if node is None or not node["base_url"]:
            return False
        path = f"/api/cluster/peer/artifacts/{row['sha256']}/{row['kind']}"
        headers = self.cluster._peer_headers("GET", path, b"")
        parsed = urllib.parse.urlparse(node["base_url"])
        conn_http = http.client.HTTPConnection(
            parsed.hostname, parsed.port or 80, timeout=120)
        target = self.artifact_path(row["sha256"], row["kind"])
        target.parent.mkdir(parents=True, exist_ok=True)
        tmp = target.with_name(f".{target.name}.{uuid.uuid4().hex}.tmp")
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
        except OSError:
            tmp.unlink(missing_ok=True)
            return False
        finally:
            conn_http.close()
        if received != int(row["size"]) or \
                digest.hexdigest() != row["artifact_sha256"]:
            tmp.unlink(missing_ok=True)
            return False
        os.replace(tmp, target)
        self._record_artifact(row["sha256"], row["kind"], received,
                              digest.hexdigest())
        return True

    def peer_artifact_path(self, sha256: str, kind: str) -> Path:
        if kind != TRANSCODE_KIND or len(sha256) != 64:
            raise NotFoundError("Artefacto no encontrado",
                                code="artifact_not_found")
        path = self.artifact_path(sha256, kind)
        if not path.is_file():
            raise NotFoundError("Artefacto no presente en este nodo",
                                code="artifact_not_present")
        return path

    # -- sincronización (anti-entropía sobre el sync del clúster) -----------
    def _digest(self) -> dict:
        with self.db.connect() as conn:
            rows = conn.execute(
                """SELECT id, version, updated_at FROM cluster_jobs
                   ORDER BY updated_at DESC LIMIT ?""",
                (MAX_SYNC_JOBS,)).fetchall()
        return {r["id"]: [int(r["version"]), int(r["updated_at"])]
                for r in rows}

    def _entries(self, keys: list[str]) -> list[dict]:
        if not keys:
            return []
        keys = keys[:MAX_SYNC_JOBS]
        marks = ",".join("?" * len(keys))
        with self.db.connect() as conn:
            rows = conn.execute(
                f"SELECT * FROM cluster_jobs WHERE id IN ({marks})",
                keys).fetchall()
        entries = []
        for row in rows:
            data = dict(row)
            entries.append(data)
        return entries

    def _apply_entries(self, entries: list[dict]) -> int:
        """Merge LWW por (version, updated_at, origin_node).

        Un lease reclamado en dos nodos a la vez se resuelve aquí:
        gana la versión mayor; el perdedor descubrirá el fencing al
        intentar commit/heartbeat en su copia ya sobrescrita.
        """
        applied = 0
        columns = ("dedupe_key", "kind", "sha256", "file_id",
                   "params_json", "priority", "status", "attempts",
                   "max_attempts", "available_at", "lease_owner",
                   "lease_token", "lease_expires_at", "heartbeat_at",
                   "affinity_node_id", "created_by", "created_at",
                   "updated_at", "finished_at", "result_json", "error",
                   "origin_node", "version")
        with self._lock, self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            for entry in (entries or [])[:MAX_SYNC_JOBS]:
                job_id = str(entry.get("id") or "")
                if not job_id or entry.get("kind") not in JOB_KINDS:
                    continue
                existing = conn.execute(
                    "SELECT * FROM cluster_jobs WHERE id=?",
                    (job_id,)).fetchone()
                if existing is None:
                    # Mismo dedupe encolado en dos nodos: gana el
                    # id menor de forma determinista en ambos.
                    clash = conn.execute(
                        "SELECT id FROM cluster_jobs WHERE dedupe_key=?",
                        (entry.get("dedupe_key"),)).fetchone()
                    if clash is not None:
                        if job_id < clash["id"]:
                            conn.execute(
                                "DELETE FROM cluster_jobs WHERE id=?",
                                (clash["id"],))
                        else:
                            continue
                    names = ["id", *columns]
                    conn.execute(
                        f"INSERT INTO cluster_jobs({', '.join(names)}) "
                        f"VALUES({', '.join('?' * len(names))})",
                        (job_id, *[entry.get(c) for c in columns]))
                    applied += 1
                    continue
                theirs = (int(entry.get("version") or 0),
                          int(entry.get("updated_at") or 0),
                          str(entry.get("origin_node") or ""))
                ours = (int(existing["version"]),
                        int(existing["updated_at"]),
                        str(existing["origin_node"] or ""))
                if theirs <= ours:
                    continue
                assignments = ", ".join(f"{c}=?" for c in columns)
                conn.execute(
                    f"UPDATE cluster_jobs SET {assignments} WHERE id=?",
                    (*[entry.get(c) for c in columns], job_id))
                applied += 1
        return applied

    def _placements(self) -> list[dict]:
        with self.db.connect() as conn:
            rows = conn.execute(
                "SELECT * FROM cluster_service_placements "
                "ORDER BY service_id").fetchall()
        return [dict(r) for r in rows]

    def _apply_placements(self, placements: list[dict]) -> None:
        with self._lock, self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            for item in placements or []:
                sid = str(item.get("service_id") or "")
                if not sid:
                    continue
                existing = conn.execute(
                    """SELECT updated_at, origin_node
                       FROM cluster_service_placements
                       WHERE service_id=?""", (sid,)).fetchone()
                theirs = (int(item.get("updated_at") or 0),
                          str(item.get("origin_node") or ""))
                if existing is not None and theirs <= (
                        int(existing["updated_at"]),
                        str(existing["origin_node"] or "")):
                    continue
                conn.execute(
                    """INSERT OR REPLACE INTO
                       cluster_service_placements(service_id,
                       desired_node_id,actual_node_id,standby_node_id,
                       status,data_version,data_bytes,updated_at,
                       origin_node,last_error)
                       VALUES(?,?,?,?,?,?,?,?,?,?)""",
                    (sid, item.get("desired_node_id"),
                     item.get("actual_node_id"),
                     item.get("standby_node_id"),
                     item.get("status") or "unplaced",
                     item.get("data_version"),
                     int(item.get("data_bytes") or 0),
                     int(item.get("updated_at") or 0),
                     str(item.get("origin_node") or ""),
                     item.get("last_error")))

    def _artifacts(self) -> list[dict]:
        with self.db.connect() as conn:
            rows = conn.execute(
                """SELECT * FROM cluster_artifacts
                   ORDER BY created_at DESC LIMIT 1000""").fetchall()
        return [dict(r) for r in rows]

    def _apply_artifacts(self, artifacts: list[dict]) -> None:
        with self.db.connect() as conn:
            for item in artifacts or []:
                if len(str(item.get("sha256") or "")) != 64:
                    continue
                conn.execute(
                    """INSERT OR REPLACE INTO cluster_artifacts(
                       sha256,kind,node_id,size,artifact_sha256,
                       created_at) VALUES(?,?,?,?,?,?)""",
                    (item["sha256"], item.get("kind"),
                     item.get("node_id"), int(item.get("size") or 0),
                     item.get("artifact_sha256"),
                     int(item.get("created_at") or 0)))

    def sync_payload(self) -> dict:
        return {"digest": self._digest(),
                "settings": self.settings(),
                "placements": self._placements(),
                "artifacts": self._artifacts()}

    def peer_sync(self, payload: dict) -> dict:
        """Respuesta al sync de un par: qué le envío y qué quiero."""
        self._apply_settings(payload.get("settings"))
        self._apply_placements(payload.get("placements") or [])
        self._apply_artifacts(payload.get("artifacts") or [])
        their_digest = payload.get("digest") or {}
        our_digest = self._digest()
        send = [key for key, version in our_digest.items()
                if key not in their_digest
                or tuple(version) > tuple(their_digest[key])]
        want = [key for key, version in their_digest.items()
                if key not in our_digest
                or tuple(version) > tuple(our_digest[key])]
        return {"entries": self._entries(send), "want": want,
                "settings": self.settings(),
                "placements": self._placements(),
                "artifacts": self._artifacts()}

    def peer_push(self, payload: dict) -> dict:
        self._apply_settings(payload.get("settings"))
        self._apply_placements(payload.get("placements") or [])
        self._apply_artifacts(payload.get("artifacts") or [])
        return {"applied": self._apply_entries(
            payload.get("entries") or [])}

    def apply_sync_response(self, response: dict) -> list[str]:
        self._apply_settings(response.get("settings"))
        self._apply_placements(response.get("placements") or [])
        self._apply_artifacts(response.get("artifacts") or [])
        self._apply_entries(response.get("entries") or [])
        return list(response.get("want") or [])

    # -- estado / plan ---------------------------------------------------------
    def plan(self, limit: int = 20) -> dict:
        settings = self.settings()
        nodes = self.cluster.nodes()
        with self.db.connect() as conn:
            rows = conn.execute(
                """SELECT * FROM cluster_jobs WHERE status='queued'
                   ORDER BY priority DESC, created_at ASC LIMIT ?""",
                (max(1, min(100, limit)),)).fetchall()
        return {"hour": self._hour(),
                "assignments": [
                    choose_node(self._job_dict(r), nodes, settings,
                                self._hour()) for r in rows]}

    def status(self, host_hint: str = "") -> dict:
        nodes = self.cluster.nodes(host_hint)
        settings = self.settings()
        recent = self.jobs({"limit": 30})["jobs"]
        return {
            "settings": settings,
            "counts": self._counts(),
            "nodes": [{
                "node_id": n["node_id"], "name": n["name"],
                "online": n["online"], "is_self": n["is_self"],
                "profile": n.get("profile"),
                "battery_percent": n.get("battery_percent"),
                "battery_charging": n.get("battery_charging"),
                "temperature_c": n.get("temperature_c"),
                "load_score": n.get("load_score"),
                "free_bytes": n.get("free_bytes"),
                "compute": n.get("compute") or {},
            } for n in nodes],
            "recent_jobs": recent,
            "plan": self.plan(10)["assignments"],
            "services": self.services_status(nodes),
            "kinds": list(JOB_KINDS),
            "notes": [
                "OCR solo donde tesseract está instalado; objetos "
                "solo con comando de etiquetado configurado. Sin "
                "capacidad, el trabajo espera visible en la cola.",
                "Un trabajo reclamado por dos nodos aislados se "
                "resuelve por fencing token; los efectos son "
                "idempotentes.",
            ],
        }

    # -- servicios bajo demanda en cualquier nodo ------------------------------
    def services_status(self, nodes: list[dict] | None = None) -> list[dict]:
        nodes = nodes if nodes is not None else self.cluster.nodes()
        placements = {p["service_id"]: p for p in self._placements()}
        by_id: dict[str, dict] = {}
        for node in nodes:
            if node.get("removed_at"):
                continue
            compute = node.get("compute") or {}
            for svc in compute.get("services") or []:
                entry = by_id.setdefault(svc["id"], {
                    "id": svc["id"], "name": svc.get("name") or svc["id"],
                    "version": svc.get("version"),
                    "nodes": {}})
                entry["nodes"][node["node_id"]] = {
                    "node_name": node.get("name"),
                    "online": node["online"],
                    "installed": bool(svc.get("installed")),
                    "enabled": bool(svc.get("enabled")),
                    "status": svc.get("status"),
                    "data_bytes": int(svc.get("data_bytes") or 0),
                }
        result = []
        for sid in sorted(by_id):
            entry = by_id[sid]
            placement = placements.get(sid) or {}
            entry["desired_node_id"] = placement.get("desired_node_id")
            entry["actual_node_id"] = placement.get("actual_node_id")
            entry["standby_node_id"] = placement.get("standby_node_id")
            entry["placement_status"] = placement.get(
                "status") or "unplaced"
            entry["data_version"] = placement.get("data_version")
            entry["data_bytes"] = placement.get("data_bytes") or 0
            entry["last_error"] = placement.get("last_error")
            result.append(entry)
        return result

    def _save_placement(self, sid: str, **fields) -> dict:
        current = {p["service_id"]: p
                   for p in self._placements()}.get(sid, {})
        merged = {**current, **fields}
        with self._lock, self.db.connect() as conn:
            conn.execute(
                """INSERT OR REPLACE INTO cluster_service_placements(
                   service_id,desired_node_id,actual_node_id,
                   standby_node_id,status,data_version,data_bytes,
                   updated_at,origin_node,last_error)
                   VALUES(?,?,?,?,?,?,?,?,?,?)""",
                (sid, merged.get("desired_node_id"),
                 merged.get("actual_node_id"),
                 merged.get("standby_node_id"),
                 merged.get("status") or "unplaced",
                 merged.get("data_version"),
                 int(merged.get("data_bytes") or 0),
                 self._now(), self.node_id,
                 merged.get("last_error")))
        return {p["service_id"]: p
                for p in self._placements()}[sid]

    def _peer_url(self, node_id: str) -> str | None:
        for node in self.cluster.nodes():
            if node["node_id"] == node_id:
                return node.get("base_url") or None
        return None

    def _choose_service_node(self, sid: str,
                             nodes: list[dict]) -> dict | None:
        """Afinidad de datos primero, después capacidad/política."""
        settings = self.settings()
        placement = {p["service_id"]: p
                     for p in self._placements()}.get(sid, {})
        best = None
        for node in nodes:
            if not node["online"] or node.get("removed_at") \
                    or node.get("evacuating"):
                continue
            compute = node.get("compute") or {}
            svc = next((s for s in compute.get("services") or []
                        if s["id"] == sid), None)
            if svc is None:
                continue
            merged = {**node, **compute}
            reasons = [r for r in policy_reasons(
                merged, settings, "integrity", self._hour())
                if "capacidad" not in r]
            if reasons:
                continue
            score = node_score(node, {"affinity_node_id": None})
            if int(svc.get("data_bytes") or 0) > 0:
                score += 4.0  # ya tiene los datos
            if placement.get("actual_node_id") == node["node_id"]:
                score += 2.0  # no migrar sin motivo
            if svc.get("installed"):
                score += 0.5
            if best is None or score > best[0]:
                best = (score, node)
        return best[1] if best else None

    def place_service(self, sid: str, payload: dict) -> dict:
        """Coloca/migra un servicio: snapshot verificado al destino,
        arranque bajo demanda allí y parada en el origen (sus datos
        quedan como copia, nunca se borran)."""
        if sid == "drive":
            raise ValidationError(
                "Drive es residente en cada nodo, no se migra",
                code="service_not_migratable")
        nodes = self.cluster.nodes()
        known = {s["id"] for s in self.services_status(nodes)}
        if sid not in known:
            raise NotFoundError("Servicio no encontrado",
                                code="service_not_found")
        target_id = str(payload.get("node_id") or "auto")
        if target_id == "auto":
            target = self._choose_service_node(sid, nodes)
            if target is None:
                raise ConflictError(
                    "Ningún nodo online cumple la política para "
                    "este servicio", code="no_eligible_node")
            target_id = target["node_id"]
        placement = {p["service_id"]: p
                     for p in self._placements()}.get(sid, {})
        source_id = placement.get("actual_node_id")
        # Origen de datos: actual si online; si no, standby; si no,
        # el nodo con más datos del servicio.
        online_ids = {n["node_id"] for n in nodes if n["online"]}
        data_source = None
        for candidate in (source_id,
                          placement.get("standby_node_id")):
            if candidate and candidate in online_ids \
                    and candidate != target_id:
                data_source = candidate
                break
        if data_source is None and target_id not in (
                source_id, placement.get("standby_node_id")):
            best_bytes = 0
            for svc in self.services_status(nodes):
                if svc["id"] != sid:
                    continue
                for nid, info in svc["nodes"].items():
                    if nid != target_id and info["online"] and \
                            info["data_bytes"] > best_bytes:
                        best_bytes = info["data_bytes"]
                        data_source = nid
        snapshot = None
        if data_source is not None:
            snapshot = self._export_from(data_source, sid)
        elif source_id and source_id not in online_ids and \
                target_id != placement.get("standby_node_id"):
            # El nodo con los datos cayó y no hay standby: se coloca
            # vacío declarando la pérdida de acceso (no de datos:
            # siguen en el nodo caído hasta que vuelva).
            snapshot = {"files": {}, "sha256": None, "bytes": 0,
                        "source_offline": True}
        # Parar el origen antes de arrancar el destino: migración,
        # no dos instancias escribiendo a la vez. Si la importación
        # falla, el origen se rearranca con sus datos intactos.
        stopped_source = False
        effective_source = source_id or data_source
        if effective_source and effective_source != target_id \
                and effective_source in online_ids:
            try:
                self._peer_service_action(effective_source, sid, "stop")
                stopped_source = True
            except Exception:
                pass
        try:
            result = self._import_to(
                target_id, sid, snapshot,
                start=bool(payload.get("start", True)))
        except Exception:
            if stopped_source:
                try:
                    self._peer_service_action(
                        effective_source, sid, "start")
                except Exception:
                    pass
            raise
        standby = data_source or source_id
        if standby == target_id:
            standby = next((n["node_id"] for n in nodes
                            if n["online"]
                            and n["node_id"] != target_id), None)
        saved = self._save_placement(
            sid, desired_node_id=target_id, actual_node_id=target_id,
            standby_node_id=standby, status="placed",
            data_version=(snapshot or {}).get("sha256")
            or result.get("data_version"),
            data_bytes=(snapshot or {}).get("bytes")
            or result.get("data_bytes") or 0,
            last_error=None)
        # Standby fresco en otro nodo si el origen no lo es ya.
        if standby and standby != data_source:
            try:
                fresh = self._export_from(target_id, sid)
                self._import_to(standby, sid, fresh, start=False)
            except Exception:
                pass
        return {"service_id": sid, "placed_on": target_id,
                "migrated_from": data_source,
                "placement": saved, "target": result}

    def _export_from(self, node_id: str, sid: str) -> dict:
        if node_id == self.node_id:
            return self.runtime.export_data(sid)
        url = self._peer_url(node_id)
        if not url:
            raise ConflictError("Nodo sin URL conocida",
                                code="cluster_node_no_url")
        return self.cluster._peer_request(
            url, "POST", f"/api/cluster/peer/services/{sid}/export",
            body={}, timeout=60)

    def _import_to(self, node_id: str, sid: str,
                   snapshot: dict | None, *, start: bool) -> dict:
        if node_id == self.node_id:
            return self.peer_service_import(sid, {
                "snapshot": snapshot, "start": start})
        url = self._peer_url(node_id)
        if not url:
            raise ConflictError("Nodo sin URL conocida",
                                code="cluster_node_no_url")
        return self.cluster._peer_request(
            url, "POST", f"/api/cluster/peer/services/{sid}/import",
            body={"snapshot": snapshot, "start": start}, timeout=60)

    def _peer_service_action(self, node_id: str, sid: str,
                             action: str) -> dict:
        if node_id == self.node_id:
            return self.peer_service_action(sid, action)
        url = self._peer_url(node_id)
        return self.cluster._peer_request(
            url, "POST",
            f"/api/cluster/peer/services/{sid}/{action}", body={})

    # -- endpoints peer de servicios (HMAC en el handler) ---------------------
    def peer_service_export(self, sid: str) -> dict:
        if self.runtime is None:
            raise ConflictError("Runtime no disponible",
                                code="runtime_unavailable")
        return self.runtime.export_data(sid)

    def peer_service_import(self, sid: str, payload: dict) -> dict:
        if self.runtime is None:
            raise ConflictError("Runtime no disponible",
                                code="runtime_unavailable")
        snapshot = payload.get("snapshot")
        result = self.runtime.import_data(sid, snapshot)
        if payload.get("start"):
            started = self.runtime.start(sid, reason="cluster_place")
            result["status"] = started.get("status")
        return result

    def peer_service_action(self, sid: str, action: str) -> dict:
        if self.runtime is None:
            raise ConflictError("Runtime no disponible",
                                code="runtime_unavailable")
        if action == "stop":
            return self.runtime.stop(sid, reason="cluster_migrate")
        if action == "start":
            return self.runtime.start(sid, reason="cluster_place")
        raise ValidationError("Acción no válida",
                              code="invalid_service_action")

    def peer_service_invoke(self, sid: str, payload: dict) -> dict:
        if self.runtime is None:
            raise ConflictError("Runtime no disponible",
                                code="runtime_unavailable")
        body = base64.b64decode(payload.get("body_b64") or "")
        status, data, content_type = self.runtime.invoke(
            sid, str(payload.get("path") or ""), 
            str(payload.get("method") or "GET"), body,
            str(payload.get("content_type") or ""),
            device_id=payload.get("device_id"),
            is_admin=bool(payload.get("is_admin")))
        return {"status": status,
                "body_b64": base64.b64encode(data).decode(),
                "content_type": content_type}

    def invoke_service(self, sid: str, path: str, method: str,
                       body: bytes, content_type: str = "",
                       device_id=None, is_admin: bool = False):
        """Proxy /svc con colocación: nodo actual, failover si cayó,
        o local si no hay colocación (comportamiento clásico)."""
        placement = {p["service_id"]: p
                     for p in self._placements()}.get(sid)
        if not placement or not placement.get("actual_node_id"):
            return None  # sin colocación: runtime local
        target_id = placement["actual_node_id"]
        nodes = {n["node_id"]: n for n in self.cluster.nodes()}
        target = nodes.get(target_id)
        if target is None or not target["online"]:
            # Failover: recolocar en el mejor nodo online (desde
            # standby si existe) y servir desde ahí.
            try:
                placed = self.place_service(sid, {"node_id": "auto"})
                target_id = placed["placed_on"]
            except Exception:
                return None  # último recurso: local
        if target_id == self.node_id:
            return None
        url = self._peer_url(target_id)
        if not url:
            return None
        try:
            result = self.cluster._peer_request(
                url, "POST", f"/api/cluster/peer/services/{sid}/invoke",
                body={"path": path, "method": method,
                      "body_b64": base64.b64encode(body).decode(),
                      "content_type": content_type,
                      "device_id": device_id, "is_admin": is_admin},
                timeout=30)
        except Exception:
            # El nodo constaba online pero no responde: se marca
            # offline ya y se hace failover desde el standby.
            with self.db.connect() as conn:
                conn.execute(
                    "UPDATE cluster_nodes SET last_seen_at=? "
                    "WHERE node_id=?",
                    (self._now() - 100000, target_id))
            try:
                placed = self.place_service(sid, {"node_id": "auto"})
            except Exception:
                return None
            if placed["placed_on"] == self.node_id:
                return None  # sirve el runtime local ya importado
            return self.invoke_service(
                sid, path, method, body, content_type,
                device_id=device_id, is_admin=is_admin)
        if method in ("POST", "PUT", "PATCH", "DELETE"):
            # Standby al día tras mutar (acotado, en segundo plano).
            threading.Thread(
                target=self._replicate_standby, args=(sid, target_id),
                daemon=True, name="service-standby").start()
        return (int(result["status"]),
                base64.b64decode(result.get("body_b64") or ""),
                result.get("content_type") or "application/json")

    def _replicate_standby(self, sid: str, actual_id: str) -> None:
        try:
            placement = {p["service_id"]: p
                         for p in self._placements()}.get(sid, {})
            standby = placement.get("standby_node_id")
            if not standby or standby == actual_id:
                nodes = self.cluster.nodes()
                standby = next((n["node_id"] for n in nodes
                                if n["online"]
                                and n["node_id"] != actual_id), None)
            if not standby:
                return
            snapshot = self._export_from(actual_id, sid)
            self._import_to(standby, sid, snapshot, start=False)
            self._save_placement(
                sid, standby_node_id=standby,
                data_version=snapshot.get("sha256"),
                data_bytes=snapshot.get("bytes") or 0)
        except Exception:
            pass
