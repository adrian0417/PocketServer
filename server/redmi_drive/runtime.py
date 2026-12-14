"""Runtime de servicios ligeros sin root (servidor 1.18.0, bloque B).

No es Docker y no finge serlo: sin root en Android/Termux no hay
namespaces/cgroups fiables. Lo que sí hay, y basta en LAN doméstica:

- manifiesto declarativo JSON por servicio (sin secretos, sin shell:
  argv lista), validado al cargar; un manifiesto roto no tumba el Drive
- aislamiento por directorio de datos/logs (0700), puerto propio en
  loopback, entorno mínimo, grupo de procesos y rlimits orientativos
  (memoria/CPU/nofile) donde el SO los deja aplicar
- arranque bajo demanda (API o proxy /svc/{id}/...), parada por
  inactividad, health HTTP, reinicio con backoff para residentes,
  dependencias con detección de ciclos
- token por servicio generado y guardado 0600 fuera del manifiesto;
  solo viaja supervisor->servicio por entorno. El cliente se autentica
  contra el Drive con su token de dispositivo; nunca ve el de servicio.
- el Drive mismo es el servicio residente `drive` (en proceso).

proot/podman: opcionales y no usados. proot añade ptrace (CPU/batería)
sin aislamiento real de red; podman rootless en Termux choca con
cgroups/userns de Android. Si un día el servidor es un Linux de verdad,
un manifiesto puede lanzar podman como comando más, sin cambiar esto.
"""
from __future__ import annotations

import base64
import hashlib
import hmac as _hmac
import json
import os
import re
import secrets
import shutil
import signal
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path

from .portable import Profile, reject_secret_keys

SERVICE_ID_RE = re.compile(r"^[a-z0-9][a-z0-9-]{1,40}$")
PORT_BASE = 18080
PORT_SPAN = 400
MAX_LOG_BYTES = 512 * 1024
_ENV_OK = re.compile(r"^[A-Z][A-Z0-9_]{0,40}$")


@dataclass
class Manifest:
    id: str
    name: str
    description: str = ""
    command: list = field(default_factory=list)  # argv, sin shell
    depends_on: list = field(default_factory=list)
    on_demand: bool = True
    autostart: bool = False
    idle_stop_seconds: int | None = None
    memory_mb: int | None = None
    max_concurrency: int | None = None
    health_path: str = "/health"
    env: dict = field(default_factory=dict)
    builtin: bool = False
    # Catálogo instalable (fase 3 bloque 3): versión, permisos que
    # pide, cuota de datos y hash fijado de sus archivos. El hash se
    # verifica al instalar/actualizar/arrancar; si el código en disco
    # no coincide con el manifiesto del catálogo, no se ejecuta.
    version: str = "1.0.0"
    category: str = "servicio"
    permissions: list = field(default_factory=list)
    quota_mb: int = 256
    files: dict = field(default_factory=dict)  # ruta relativa -> sha256
    installable: bool = True

    def public(self) -> dict:
        return {
            "id": self.id, "name": self.name,
            "description": self.description,
            "depends_on": list(self.depends_on),
            "on_demand": self.on_demand, "autostart": self.autostart,
            "idle_stop_seconds": self.idle_stop_seconds,
            "memory_mb": self.memory_mb,
            "max_concurrency": self.max_concurrency,
            "health_path": self.health_path, "builtin": self.builtin,
            "version": self.version, "category": self.category,
            "permissions": list(self.permissions),
            "quota_mb": self.quota_mb, "installable": self.installable,
            "files_sha256": dict(self.files),
            # command/env no se exponen: rutas locales sin valor para
            # el cliente y superficie de fingerprinting gratuita.
        }


def hmac_compare(a: str, b: str) -> bool:
    return _hmac.compare_digest(a, b)


def validate_manifest(payload) -> Manifest:
    if not isinstance(payload, dict):
        raise ValueError("manifiesto: debe ser un objeto JSON")
    reject_secret_keys(payload, where="manifiesto")
    sid = str(payload.get("id", ""))
    if not SERVICE_ID_RE.match(sid):
        raise ValueError(f"id de servicio no válido: {sid!r}")
    command = payload.get("command") or []
    if not isinstance(command, list) or not command or \
            not all(isinstance(part, str) and part for part in command):
        raise ValueError("command debe ser argv no vacío (sin shell)")
    if any(part in ("sh", "bash", "-c") for part in command[:2]):
        raise ValueError("command sin shell: argv directo, no sh -c")
    depends = payload.get("depends_on") or []
    if not all(isinstance(d, str) and SERVICE_ID_RE.match(d)
               for d in depends):
        raise ValueError("depends_on no válido")
    env = payload.get("env") or {}
    if not isinstance(env, dict) or not all(
            _ENV_OK.match(str(k)) and isinstance(v, str)
            for k, v in env.items()):
        raise ValueError("env: claves MAYÚSCULAS y valores texto")
    idle = payload.get("idle_stop_seconds")
    memory = payload.get("memory_mb")
    concurrency = payload.get("max_concurrency")
    return Manifest(
        id=sid,
        name=str(payload.get("name") or sid)[:80],
        description=str(payload.get("description") or "")[:300],
        command=list(command), depends_on=list(depends),
        on_demand=bool(payload.get("on_demand", True)),
        autostart=bool(payload.get("autostart", False)),
        idle_stop_seconds=(max(30, min(86400, int(idle)))
                           if idle is not None else None),
        memory_mb=(max(32, min(4096, int(memory)))
                   if memory is not None else None),
        max_concurrency=(max(1, min(64, int(concurrency)))
                         if concurrency is not None else None),
        health_path=str(payload.get("health_path") or "/health"),
        env=dict(env),
    )


# Catálogo declarativo firmado por hash fijado: cada entrada declara
# versión, permisos, cuota y el SHA-256 exacto de sus archivos. No hay
# PKI ni tienda remota: el catálogo viaja con el servidor (misma
# confianza que el propio código) y el hash detecta corrupción o
# sustitución del archivo en disco antes de ejecutarlo.
_COMMON = "examples/service_common.py"
_COMMON_SHA = ("f1544351cd83331bb800391ac3d74238a0c86bc7b04586254fbf8"
               "90e0c9fe3cd")
CATALOG = [
    {"id": "notas", "name": "Notas", "category": "productividad",
     "version": "1.1.0",
     "description": "Notas de texto en su propio directorio, "
                    "arranque bajo demanda y parada por inactividad.",
     "entry": "examples/notes_service.py",
     "files": {"examples/notes_service.py":
               "e17f320694e32cec5af97c5b06bf12e225c92cab64d7a60da7c10e9"
               "1233caa9b"},
     "permissions": ["data:own"], "quota_mb": 64, "memory_mb": 64},
    {"id": "musica", "name": "Música", "category": "multimedia",
     "version": "1.0.0",
     "description": "Índice y búsqueda del audio del Drive; la "
                    "reproducción va por la ruta autenticada del "
                    "Drive, sin copiar audio al servicio.",
     "entry": "examples/musica_service.py",
     "files": {"examples/musica_service.py":
               "e3820a6b5392e4f1f9f30f182f5029bdec9a2108e3a2755f1de2df"
               "36f653479f", _COMMON: _COMMON_SHA},
     "permissions": ["data:own", "drive:read-audio"],
     "quota_mb": 32, "memory_mb": 64, "depends_on": ["drive"]},
    {"id": "documentos", "name": "Documentos",
     "category": "productividad", "version": "1.0.0",
     "description": "Buscar y abrir documentos del Drive (PDF, "
                    "texto, oficina) sin copiarlos al servicio.",
     "entry": "examples/documentos_service.py",
     "files": {"examples/documentos_service.py":
               "cd14b9acc9dcc7464c65dfec32ea14231b0a4b77539bc7e4f1ef17"
               "eb907d7e9f", _COMMON: _COMMON_SHA},
     "permissions": ["data:own", "drive:read-documents"],
     "quota_mb": 32, "memory_mb": 64, "depends_on": ["drive"]},
    {"id": "sensores", "name": "Sensores", "category": "sistema",
     "version": "1.0.0",
     "description": "Estado del móvil servidor: batería, "
                    "temperatura, RAM, disco y carga si el sistema "
                    "los expone (null si no constan).",
     "entry": "examples/sensores_service.py",
     "files": {"examples/sensores_service.py":
               "9d47b29a078bc486c5fa047bd9d8927c4e550cf101147ba8b94b3b"
               "2129a1318a", _COMMON: _COMMON_SHA},
     "permissions": ["data:own", "system:read-sensors"],
     "quota_mb": 16, "memory_mb": 48},
    {"id": "copias", "name": "Copias", "category": "sistema",
     "version": "1.0.0",
     "description": "Estado de copias de seguridad (solo lectura): "
                    "sin respaldar, umbral y última confirmada. "
                    "Crear/confirmar sigue en la API del Drive.",
     "entry": "examples/copias_service.py",
     "files": {"examples/copias_service.py":
               "5db0f84d3a59f7e8719e809d444cacc324423b68b11d444cdd6311"
               "5a0bb62c9f", _COMMON: _COMMON_SHA},
     "permissions": ["data:own", "backups:read"],
     "quota_mb": 16, "memory_mb": 48, "depends_on": ["drive"]},
]


def catalog_manifests(root: Path) -> dict:
    manifests = {}
    for entry in CATALOG:
        manifests[entry["id"]] = Manifest(
            id=entry["id"], name=entry["name"],
            description=entry["description"],
            command=[sys.executable, str(Path(root) / entry["entry"])],
            depends_on=list(entry.get("depends_on", [])),
            on_demand=True, autostart=False, builtin=True,
            version=entry["version"], category=entry["category"],
            permissions=list(entry["permissions"]),
            quota_mb=entry["quota_mb"], files=dict(entry["files"]),
            memory_mb=entry.get("memory_mb"))
    return manifests


def example_notes_manifest(root: Path) -> Manifest:
    return catalog_manifests(root)["notas"]


class ServiceRuntime:
    def __init__(self, *, root: Path, data_dir: Path, profile: Profile,
                 drive_port: int, enabled: bool = True,
                 idle_stop_seconds: int | None = None, clock=time.time,
                 adapter: str = "generic", index_provider=None):
        self.root = Path(root).resolve()
        self.base = Path(data_dir) / "services"
        self.profile = profile
        self.drive_port = drive_port
        self.enabled = enabled
        self.default_idle = idle_stop_seconds or profile.idle_stop_seconds
        self.adapter = adapter
        self.index_provider = index_provider
        self.clock = clock
        self._lock = threading.RLock()
        self._procs: dict[str, subprocess.Popen] = {}
        self._state: dict[str, dict] = {}
        self._manifests: dict[str, Manifest] = {}
        self._load_errors: dict[str, str] = {}
        self._semaphores: dict[str, threading.BoundedSemaphore] = {}
        self._catalog_state: dict[str, dict] = {}
        self._monitor_stop = threading.Event()
        self.reload()

    # -- registro ------------------------------------------------------
    def reload(self) -> None:
        manifests = {
            "drive": Manifest(
                id="drive", name="NestStore",
                description="Servicio por defecto de PocketServer: "
                            "archivos, galería, subidas y backups. "
                            "Residente en proceso.",
                command=[], on_demand=False, autostart=True,
                builtin=True),
            **catalog_manifests(self.root),
        }
        errors: dict[str, str] = {}
        if self.base.is_dir():
            for path in sorted(self.base.glob("*/service.json")):
                try:
                    manifest = validate_manifest(json.loads(
                        path.read_text(encoding="utf-8")))
                    if manifest.id in manifests:
                        raise ValueError(
                            f"id duplicado/reservado: {manifest.id}")
                    manifests[manifest.id] = manifest
                except Exception as exc:  # un manifiesto roto no tumba
                    errors[path.parent.name] = str(exc)[:200]
        # Dependencias: existentes y sin ciclos.
        for manifest in list(manifests.values()):
            for dep in manifest.depends_on:
                if dep not in manifests:
                    errors[manifest.id] = f"dependencia desconocida: {dep}"
        cycle = self._find_cycle(manifests)
        if cycle:
            errors[cycle] = "ciclo de dependencias"
        with self._lock:
            self._manifests = manifests
            self._load_errors = errors
            self._catalog_state = self._load_catalog_state(manifests)
            for sid in manifests:
                self._state.setdefault(sid, {
                    "status": "running" if sid == "drive" else "stopped",
                    "started_at": int(self.clock()) if sid == "drive"
                    else None,
                    "last_used_at": None, "restarts": 0,
                    "backoff_until": None, "last_error": None,
                })

    @staticmethod
    def _find_cycle(manifests: dict) -> str | None:
        visiting, done = set(), set()

        def visit(sid):
            if sid in done:
                return None
            if sid in visiting:
                return sid
            visiting.add(sid)
            for dep in manifests.get(sid, Manifest(sid, sid)).depends_on:
                found = visit(dep)
                if found:
                    return found
            visiting.discard(sid)
            done.add(sid)
            return None

        for sid in manifests:
            found = visit(sid)
            if found:
                return found
        return None

    def _dir(self, sid: str) -> Path:
        return self.base / sid

    def _port(self, sid: str) -> int:
        if sid == "drive":
            return self.drive_port
        digest = int(hashlib.sha256(sid.encode()).hexdigest()[:6], 16)
        return PORT_BASE + digest % PORT_SPAN

    def _token(self, sid: str, *, rotate: bool = False) -> str:
        path = self._dir(sid) / "private" / "service-token.txt"
        if rotate or not path.exists():
            path.parent.mkdir(parents=True, exist_ok=True)
            try:
                path.parent.chmod(0o700)
            except OSError:
                pass
            path.write_text(secrets.token_urlsafe(32) + "\n",
                            encoding="utf-8")
            try:
                path.chmod(0o600)
            except OSError:
                pass
        return path.read_text(encoding="utf-8").strip()

    # -- catálogo instalable (fase 3 bloque 3) -------------------------
    def _state_path(self) -> Path:
        return self.base / "catalog-state.json"

    def _load_catalog_state(self, manifests) -> dict:
        stored = {}
        try:
            raw = json.loads(self._state_path().read_text(
                encoding="utf-8"))
            if isinstance(raw, dict):
                stored = raw
        except (OSError, ValueError):
            stored = {}
        state = {}
        for sid, manifest in manifests.items():
            entry = stored.get(sid) if isinstance(
                stored.get(sid), dict) else {}
            if sid == "drive":
                installed, enabled = True, True
            elif entry:
                installed = bool(entry.get("installed"))
                enabled = bool(entry.get("enabled", installed))
            else:
                # Migración: un servicio con datos/token previos (p.
                # ej. Notas ya en uso) queda instalado y activado sin
                # tocar sus datos; el resto nace disponible.
                legacy = self._dir(sid).is_dir() and any(
                    self._dir(sid).rglob("*"))
                installed = enabled = bool(legacy)
            state[sid] = {
                "installed": installed, "enabled": enabled,
                "installed_version": entry.get(
                    "installed_version",
                    manifest.version if installed else None),
                "installed_at": entry.get("installed_at"),
                "granted_permissions": list(entry.get(
                    "granted_permissions", manifest.permissions)),
                "allowed_devices": list(entry.get(
                    "allowed_devices", [])),
            }
        return state

    def _save_catalog_state(self) -> None:
        self.base.mkdir(parents=True, exist_ok=True)
        tmp = self._state_path().with_suffix(".tmp")
        tmp.write_text(json.dumps(self._catalog_state,
                                  ensure_ascii=False, indent=1),
                       encoding="utf-8")
        tmp.replace(self._state_path())

    def verify_files(self, sid: str) -> bool:
        manifest = self._manifests.get(sid)
        if manifest is None or not manifest.files:
            return sid == "drive"
        for relative, expected in manifest.files.items():
            path = self.root / relative
            try:
                digest = hashlib.sha256(
                    path.read_bytes()).hexdigest()
            except OSError:
                return False
            if not hmac_compare(digest, expected):
                return False
        return True

    def _require_catalog(self, sid: str) -> Manifest:
        manifest = self._manifests.get(sid)
        if manifest is None:
            raise KeyError(sid)
        return manifest

    def install(self, sid: str, permissions=None) -> dict:
        manifest = self._require_catalog(sid)
        if sid == "drive":
            return self.describe(sid)
        if not self.verify_files(sid):
            raise RuntimeError(
                f"hash del catálogo no coincide para {sid}: "
                "no se instala código no verificado")
        granted = (list(manifest.permissions) if permissions is None
                   else [p for p in permissions
                         if p in manifest.permissions])
        with self._lock:
            for name in ("data", "logs", "private"):
                directory = self._dir(sid) / name
                directory.mkdir(parents=True, exist_ok=True)
                try:
                    directory.chmod(0o700)
                except OSError:
                    pass
            self._token(sid)
            entry = self._catalog_state[sid]
            entry.update(installed=True, enabled=True,
                         installed_version=manifest.version,
                         installed_at=int(self.clock()),
                         granted_permissions=granted)
            self._save_catalog_state()
        return self.describe(sid)

    def uninstall(self, sid: str, *, delete_data: bool = False) -> dict:
        self._require_catalog(sid)
        if sid == "drive":
            raise RuntimeError("el Drive no se desinstala desde el "
                               "catálogo")
        if self._alive(sid):
            self.stop(sid, reason="uninstall")
        with self._lock:
            entry = self._catalog_state[sid]
            entry.update(installed=False, enabled=False,
                         installed_version=None)
            self._save_catalog_state()
        if delete_data:
            # Solo con petición explícita: por defecto los datos del
            # servicio se conservan y reinstalar los recupera.
            shutil.rmtree(self._dir(sid), ignore_errors=True)
        return self.describe(sid)

    def set_enabled(self, sid: str, enabled: bool) -> dict:
        self._require_catalog(sid)
        if sid == "drive":
            raise RuntimeError("el Drive es residente: siempre activo")
        with self._lock:
            entry = self._catalog_state[sid]
            if enabled and not entry["installed"]:
                raise RuntimeError(f"{sid} no está instalado")
            entry["enabled"] = bool(enabled)
            self._save_catalog_state()
        if not enabled and self._alive(sid):
            self.stop(sid, reason="disabled")
        return self.describe(sid)

    def update(self, sid: str) -> dict:
        manifest = self._require_catalog(sid)
        if sid == "drive":
            return self.describe(sid)
        with self._lock:
            entry = self._catalog_state[sid]
            if not entry["installed"]:
                raise RuntimeError(f"{sid} no está instalado")
        if not self.verify_files(sid):
            raise RuntimeError(
                f"hash del catálogo no coincide para {sid}: "
                "actualización rechazada, se conserva la anterior")
        was_running = self._alive(sid)
        if was_running:
            self.stop(sid, reason="update")
        with self._lock:
            self._catalog_state[sid]["installed_version"] = \
                manifest.version
            self._save_catalog_state()
        if was_running:
            self.start(sid, reason="update")
        return self.describe(sid)

    def set_permissions(self, sid: str, *, granted=None,
                        allowed_devices=None) -> dict:
        manifest = self._require_catalog(sid)
        with self._lock:
            entry = self._catalog_state[sid]
            if granted is not None:
                entry["granted_permissions"] = [
                    p for p in granted if p in manifest.permissions]
            if allowed_devices is not None:
                entry["allowed_devices"] = [
                    str(d)[:64] for d in allowed_devices][:32]
            self._save_catalog_state()
        return self.describe(sid)

    def _data_bytes(self, sid: str) -> int:
        total = 0
        base = self._dir(sid)
        if base.is_dir():
            for path in base.rglob("*"):
                try:
                    if path.is_file():
                        total += path.stat().st_size
                except OSError:
                    pass
                if total > 4 * 1024**3:
                    break
        return total

    def logs(self, sid: str, lines: int = 80) -> dict:
        self._require_catalog(sid)
        path = self._dir(sid) / "logs" / "service.log"
        try:
            text = path.read_text(encoding="utf-8",
                                  errors="replace")
        except OSError:
            text = ""
        tail = text.splitlines()[-max(1, min(400, lines)):]
        return {"id": sid, "lines": tail,
                "log_bytes": len(text.encode())}

    def _refresh_index(self, sid: str) -> None:
        """Snapshot de solo lectura para musica/documentos/copias,
        solo con el permiso concedido; sin permiso va vacío."""
        needed = {"musica": "drive:read-audio",
                  "documentos": "drive:read-documents",
                  "copias": "backups:read"}.get(sid)
        if needed is None:
            return
        granted = needed in self._catalog_state.get(
            sid, {}).get("granted_permissions", [])
        payload = {"generated_at": int(self.clock()),
                   "permission_denied": not granted, "items": []}
        if granted and self.index_provider is not None:
            try:
                provided = self.index_provider(sid) or {}
                payload.update(provided)
                payload["permission_denied"] = False
            except Exception:
                payload["error"] = "index_unavailable"
        data = self._dir(sid) / "data"
        data.mkdir(parents=True, exist_ok=True)
        tmp = data / "index.json.tmp"
        tmp.write_text(json.dumps(payload, ensure_ascii=False),
                       encoding="utf-8")
        tmp.replace(data / "index.json")

    # -- estado --------------------------------------------------------
    def _alive(self, sid: str) -> bool:
        if sid == "drive":
            return True
        proc = self._procs.get(sid)
        return proc is not None and proc.poll() is None

    def _health(self, sid: str) -> bool:
        if sid == "drive":
            return True
        if not self._alive(sid):
            return False
        manifest = self._manifests[sid]
        url = f"http://127.0.0.1:{self._port(sid)}{manifest.health_path}"
        try:
            with urllib.request.urlopen(url, timeout=1.5) as response:
                return response.status == 200
        except Exception:
            return False

    def describe(self, sid: str) -> dict:
        manifest = self._manifests.get(sid)
        if manifest is None:
            raise KeyError(sid)
        with self._lock:
            state = dict(self._state.get(sid, {}))
            alive = self._alive(sid)
            if sid != "drive" and state.get("status") == "running" \
                    and not alive:
                state["status"] = "crashed"
            catalog_entry = self._catalog_state.get(sid, {})
            data_bytes = 0 if sid == "drive" else self._data_bytes(sid)
            return {
                **manifest.public(),
                "installed": catalog_entry.get("installed", False),
                "enabled": catalog_entry.get("enabled", False),
                "installed_version": catalog_entry.get(
                    "installed_version"),
                "available_version": manifest.version,
                "update_available": bool(
                    catalog_entry.get("installed")
                    and catalog_entry.get("installed_version")
                    != manifest.version),
                "granted_permissions": catalog_entry.get(
                    "granted_permissions", []),
                "allowed_devices": catalog_entry.get(
                    "allowed_devices", []),
                "data_bytes": data_bytes,
                "quota_bytes": manifest.quota_mb * 1024**2,
                "quota_exceeded": data_bytes
                    > manifest.quota_mb * 1024**2,
                "hash_verified": self.verify_files(sid),
                "status": state.get("status", "stopped"),
                "healthy": self._health(sid) if alive else False,
                "port": self._port(sid),
                "lan_exposed": False,
                "proxy_path": f"/svc/{sid}/" if sid != "drive" else "/",
                "started_at": state.get("started_at"),
                "last_used_at": state.get("last_used_at"),
                "restarts": state.get("restarts", 0),
                "last_error": state.get("last_error"),
                "effective_idle_stop_seconds":
                    manifest.idle_stop_seconds or self.default_idle,
                "effective_memory_mb":
                    manifest.memory_mb or self.profile.service_memory_mb,
                "effective_max_concurrency":
                    manifest.max_concurrency
                    or self.profile.service_max_concurrency,
            }

    def catalog(self) -> dict:
        with self._lock:
            ids = list(self._manifests)
            errors = dict(self._load_errors)
        return {
            "platform": "PocketServer",
            "default_service": "drive",
            "default_service_name": "NestStore",
            "configurable_services": True,
            "enabled": self.enabled,
            "profile": self.profile.name,
            "services": [self.describe(sid) for sid in ids],
            "manifest_errors": errors,
            "isolation": "directorio/puerto/entorno/grupo de procesos "
                         "por servicio; sin root no hay namespaces ni "
                         "cgroups duros (límites orientativos)",
            "network": "servicios en 127.0.0.1; acceso LAN solo por el "
                       "proxy autenticado del Drive, sin abrir router",
            "catalog_note": "catálogo declarativo con hash SHA-256 "
                            "fijado por archivo, verificado al "
                            "instalar/actualizar/arrancar; sin tienda "
                            "remota ni Docker",
        }

    # -- clúster: resúmenes y migración de datos (1.30.0) ---------------
    def summaries(self) -> list[dict]:
        """Resumen ligero por servicio para el gossip del clúster:
        sin health-check ni escaneo recursivo de datos."""
        result = []
        with self._lock:
            for sid, manifest in self._manifests.items():
                if sid == "drive":
                    continue
                entry = self._catalog_state.get(sid, {})
                state = self._state.get(sid, {})
                data_dir = self._dir(sid) / "data"
                data_bytes = 0
                if data_dir.is_dir():
                    for path in data_dir.rglob("*"):
                        try:
                            if path.is_file() and path.name != "index.json":
                                data_bytes += path.stat().st_size
                        except OSError:
                            pass
                result.append({
                    "id": sid, "name": manifest.name,
                    "version": manifest.version,
                    "installed": bool(entry.get("installed")),
                    "enabled": bool(entry.get("enabled")),
                    "status": state.get("status", "stopped"),
                    "data_bytes": data_bytes,
                })
        return result

    @staticmethod
    def _snapshot_digest(files: dict) -> str:
        digest = hashlib.sha256()
        for relative in sorted(files):
            raw = base64.b64decode(files[relative])
            digest.update(relative.encode())
            digest.update(b"\0")
            digest.update(hashlib.sha256(raw).digest())
        return digest.hexdigest()

    def export_data(self, sid: str) -> dict:
        """Snapshot de datos del servicio (sin token/logs/índice).

        Acotado a 8 MiB: los servicios del catálogo guardan estado
        pequeño (notas); un servicio con datos enormes no se migra
        por esta vía y lo declara con error, no se trunca en silencio.
        """
        self._require_catalog(sid)
        if sid == "drive":
            raise RuntimeError("Drive no se exporta como servicio")
        data_dir = self._dir(sid) / "data"
        files: dict[str, str] = {}
        total = 0
        if data_dir.is_dir():
            for path in sorted(data_dir.rglob("*")):
                if not path.is_file():
                    continue
                relative = str(path.relative_to(data_dir))
                if relative == "index.json" or relative.endswith(".tmp"):
                    continue
                raw = path.read_bytes()
                total += len(raw)
                if total > 8 * 1024**2 or len(files) >= 512:
                    raise RuntimeError(
                        f"datos de {sid} demasiado grandes para "
                        "migrar por snapshot (máx 8 MiB/512 archivos)")
                files[relative] = base64.b64encode(raw).decode()
        return {"service_id": sid, "files": files, "bytes": total,
                "sha256": self._snapshot_digest(files)}

    def import_data(self, sid: str, snapshot: dict | None) -> dict:
        """Instala/activa si hace falta e importa el snapshot.

        Snapshot vacío/nulo = solo asegurar instalación (nunca
        borra datos locales existentes). Con snapshot, su hash se
        verifica antes de tocar disco y el conjunto de datos pasa
        a ser exactamente el del origen (migración, no mezcla).
        """
        manifest = self._require_catalog(sid)
        if sid == "drive":
            raise RuntimeError("Drive no se importa como servicio")
        entry = self._catalog_state.get(sid, {})
        if not entry.get("installed"):
            self.install(sid)
        elif not entry.get("enabled"):
            self.set_enabled(sid, True)
        files = (snapshot or {}).get("files") or {}
        if not files:
            return {"service_id": sid, "imported": False,
                    "data_bytes": self._data_bytes(sid),
                    "data_version": None}
        if len(files) > 512:
            raise RuntimeError("snapshot demasiado grande")
        total = 0
        decoded: dict[str, bytes] = {}
        for relative, encoded in files.items():
            parts = Path(relative).parts
            if not relative or relative.startswith("/") or \
                    ".." in parts or relative == "index.json":
                raise RuntimeError(f"ruta de snapshot no válida: "
                                   f"{relative!r}")
            raw = base64.b64decode(encoded)
            total += len(raw)
            if total > 8 * 1024**2:
                raise RuntimeError("snapshot demasiado grande")
            decoded[relative] = raw
        expected = (snapshot or {}).get("sha256")
        digest = self._snapshot_digest(files)
        if expected and not hmac_compare(digest, str(expected)):
            raise RuntimeError(
                "hash del snapshot no coincide: no se importa")
        was_running = self._alive(sid)
        if was_running:
            self.stop(sid, reason="cluster_import")
        data_dir = self._dir(sid) / "data"
        data_dir.mkdir(parents=True, exist_ok=True)
        for relative, raw in decoded.items():
            target = data_dir / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            tmp = target.with_name(f".{target.name}.import-tmp")
            tmp.write_bytes(raw)
            tmp.replace(target)
        # El conjunto importado manda: fuera archivos que el origen
        # no tenía (salvo el índice regenerable).
        for path in sorted(data_dir.rglob("*"), reverse=True):
            if path.is_file():
                relative = str(path.relative_to(data_dir))
                if relative != "index.json" and relative not in decoded:
                    path.unlink(missing_ok=True)
            elif path.is_dir() and path != data_dir:
                try:
                    path.rmdir()
                except OSError:
                    pass
        return {"service_id": sid, "imported": True,
                "data_bytes": total, "data_version": digest,
                "was_running": was_running}

    # -- ciclo de vida ---------------------------------------------------
    def start(self, sid: str, *, reason: str = "manual") -> dict:
        if not self.enabled:
            raise RuntimeError("runtime de servicios desactivado")
        manifest = self._manifests.get(sid)
        if manifest is None:
            raise KeyError(sid)
        if sid in self._load_errors:
            raise RuntimeError(self._load_errors[sid])
        if sid == "drive":
            return self.describe(sid)
        entry = self._catalog_state.get(sid, {})
        if not entry.get("installed"):
            raise RuntimeError(f"{sid} no está instalado: instálalo "
                               "desde el catálogo")
        if not entry.get("enabled"):
            raise RuntimeError(f"{sid} está desactivado")
        if manifest.files and not self.verify_files(sid):
            raise RuntimeError(
                f"hash del catálogo no coincide para {sid}: "
                "no se ejecuta código no verificado")
        if self._data_bytes(sid) > manifest.quota_mb * 1024**2:
            raise RuntimeError(
                f"{sid} supera su cuota de {manifest.quota_mb} MiB")
        self._refresh_index(sid)
        for dep in manifest.depends_on:
            self.start(dep, reason=f"dependencia de {sid}")
        with self._lock:
            if self._alive(sid):
                self._touch(sid)
                return self.describe(sid)
            state = self._state[sid]
            backoff = state.get("backoff_until") or 0
            if self.clock() < backoff and reason == "restart":
                return self.describe(sid)
            service_dir = self._dir(sid)
            data = service_dir / "data"
            logs = service_dir / "logs"
            for directory in (data, logs):
                directory.mkdir(parents=True, exist_ok=True)
                try:
                    directory.chmod(0o700)
                except OSError:
                    pass
            # Sustituciones acotadas en argv: {python} {root} {data}.
            command = [
                part.replace("{python}", sys.executable)
                    .replace("{root}", str(self.root))
                    .replace("{data}", str(data))
                for part in manifest.command]
            env = {
                "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
                "HOME": str(service_dir),
                "SERVICE_ID": sid,
                "SERVICE_PORT": str(self._port(sid)),
                "SERVICE_DATA_DIR": str(data),
                "SERVICE_TOKEN": self._token(sid),
                "PYTHONUNBUFFERED": "1",
                **manifest.env,
            }
            log_path = logs / "service.log"
            if log_path.exists() and log_path.stat().st_size > MAX_LOG_BYTES:
                log_path.replace(logs / "service.log.1")
            log_handle = log_path.open("ab")
            memory_mb = manifest.memory_mb or self.profile.service_memory_mb

            def limits():  # orientativos: si el SO no deja, se sigue
                try:
                    import resource
                    # RLIMIT_AS en Android/Termux mata el arranque de
                    # Python/bionic (MapShadow): su memoria virtual es
                    # enorme aunque el RSS sea pequeño. Ahí el límite
                    # de memoria queda orientativo/documentado, sin
                    # rlimit duro; en Linux genérico sí se aplica.
                    if self.adapter not in ("termux", "android"):
                        cap = max(memory_mb * 1024**2 * 4, 512 * 1024**2)
                        resource.setrlimit(resource.RLIMIT_AS, (cap, cap))
                    resource.setrlimit(resource.RLIMIT_NOFILE, (256, 256))
                except Exception:
                    pass

            try:
                proc = subprocess.Popen(
                    command, cwd=str(data), env=env,
                    stdout=log_handle, stderr=subprocess.STDOUT,
                    stdin=subprocess.DEVNULL, start_new_session=True,
                    preexec_fn=limits if os.name == "posix" else None)
            except OSError as exc:
                state.update(status="crashed", last_error=str(exc)[:200])
                raise RuntimeError(f"no se pudo arrancar {sid}: {exc}")
            finally:
                log_handle.close()
            self._procs[sid] = proc
            state.update(status="starting",
                         started_at=int(self.clock()),
                         last_used_at=int(self.clock()),
                         last_error=None)
        # Espera acotada a health fuera del lock (otros servicios siguen).
        deadline = self.clock() + 8
        while self.clock() < deadline:
            if self._health(sid):
                with self._lock:
                    self._state[sid]["status"] = "running"
                return self.describe(sid)
            if not self._alive(sid):
                break
            time.sleep(0.1)
        with self._lock:
            self._state[sid].update(
                status="crashed" if not self._alive(sid) else "unhealthy",
                last_error="health no respondió al arrancar")
        return self.describe(sid)

    def stop(self, sid: str, *, reason: str = "manual") -> dict:
        if sid == "drive":
            raise RuntimeError("el Drive es residente: no se para desde "
                               "el catálogo (pararlo cortaría la API)")
        if sid not in self._manifests:
            raise KeyError(sid)
        with self._lock:
            proc = self._procs.pop(sid, None)
            state = self._state[sid]
            state.update(status="stopped", last_error=None)
            if reason == "idle":
                state["last_error"] = "parado por inactividad"
        if proc is not None and proc.poll() is None:
            try:
                os.killpg(proc.pid, signal.SIGTERM)
            except (OSError, ProcessLookupError):
                proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except (OSError, ProcessLookupError):
                    proc.kill()
                proc.wait(timeout=5)
        return self.describe(sid)

    def restart(self, sid: str) -> dict:
        self.stop(sid, reason="restart")
        return self.start(sid, reason="restart")

    def rotate_token(self, sid: str) -> dict:
        if sid == "drive" or sid not in self._manifests:
            raise KeyError(sid)
        was_running = self._alive(sid)
        if was_running:
            self.stop(sid, reason="rotate")
        self._token(sid, rotate=True)
        if was_running:
            self.start(sid, reason="rotate")
        result = self.describe(sid)
        result["token_rotated"] = True  # el valor nunca sale por la API
        return result

    def _touch(self, sid: str) -> None:
        self._state[sid]["last_used_at"] = int(self.clock())

    # -- proxy bajo demanda ----------------------------------------------
    def invoke(self, sid: str, path: str, method: str, body: bytes,
               content_type: str = "", device_id=None,
               is_admin: bool = False) -> tuple[int, bytes, str]:
        if sid == "drive" or sid not in self._manifests:
            raise KeyError(sid)
        allowed = self._catalog_state.get(sid, {}).get(
            "allowed_devices", [])
        if allowed and not is_admin and device_id not in allowed:
            raise PermissionError(
                f"dispositivo no autorizado para {sid}")
        self._refresh_index(sid)
        manifest = self._manifests[sid]
        limit = manifest.max_concurrency \
            or self.profile.service_max_concurrency
        semaphore = self._semaphores.setdefault(
            sid, threading.BoundedSemaphore(limit))
        if not semaphore.acquire(timeout=3):
            raise RuntimeError(f"servicio {sid} saturado "
                               f"(concurrencia {limit})")
        try:
            if not self._alive(sid):
                started = self.start(sid, reason="on_demand")
                if started["status"] != "running":
                    raise RuntimeError(
                        f"servicio {sid} no arrancó: "
                        f"{started.get('last_error') or started['status']}")
            with self._lock:
                self._touch(sid)
            safe_path = "/" + path.lstrip("/")
            if ".." in safe_path.split("/"):
                raise ValueError("ruta no válida")
            url = f"http://127.0.0.1:{self._port(sid)}{safe_path}"
            request = urllib.request.Request(
                url, data=body if method in ("POST", "PUT", "PATCH")
                else None, method=method,
                headers={"Authorization": f"Bearer {self._token(sid)}",
                         **({"Content-Type": content_type}
                            if content_type else {})})
            try:
                with urllib.request.urlopen(request, timeout=15) as resp:
                    return resp.status, resp.read(2 * 1024**2), \
                        resp.headers.get("Content-Type",
                                         "application/json")
            except urllib.error.HTTPError as exc:
                return exc.code, exc.read(2 * 1024**2), \
                    exc.headers.get("Content-Type", "application/json")
        finally:
            semaphore.release()

    # -- monitor: idle stop + restart con backoff -------------------------
    def tick(self) -> None:
        """Un ciclo de monitor (testeable sin dormir)."""
        now = self.clock()
        for sid, manifest in list(self._manifests.items()):
            if sid == "drive":
                continue
            with self._lock:
                state = dict(self._state.get(sid, {}))
                alive = self._alive(sid)
            idle = manifest.idle_stop_seconds or self.default_idle
            if alive and not manifest.autostart:
                last = state.get("last_used_at") or state.get("started_at")
                if last and now - last >= idle:
                    self.stop(sid, reason="idle")
                    continue
            entry = self._catalog_state.get(sid, {})
            if not alive and manifest.autostart and self.enabled \
                    and entry.get("installed") \
                    and entry.get("enabled"):
                if state.get("status") in ("running", "starting",
                                           "crashed", "unhealthy"):
                    restarts = state.get("restarts", 0) + 1
                    backoff = min(300, 5 * 2 ** min(restarts - 1, 6))
                    with self._lock:
                        self._state[sid].update(
                            restarts=restarts, status="crashed",
                            backoff_until=now + backoff)
                    if now >= (state.get("backoff_until") or 0):
                        try:
                            self.start(sid, reason="restart")
                        except Exception:
                            pass

    def start_monitor(self) -> None:
        def run():
            for manifest in list(self._manifests.values()):
                if manifest.autostart and manifest.id != "drive" \
                        and self.enabled:
                    try:
                        self.start(manifest.id, reason="autostart")
                    except Exception:
                        pass
            while not self._monitor_stop.wait(20):
                try:
                    self.tick()
                except Exception:
                    pass

        threading.Thread(target=run, name="service-runtime",
                         daemon=True).start()

    def shutdown(self) -> None:
        self._monitor_stop.set()
        for sid in list(self._procs):
            try:
                self.stop(sid, reason="shutdown")
            except Exception:
                pass
