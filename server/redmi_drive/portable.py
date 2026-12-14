"""Núcleo portable de plataforma (servidor 1.18.0, bloque A).

Separación deliberada:
- Este módulo es el núcleo: perfiles, capacidades, presupuestos,
  contratos API, configuración declarativa, emparejamiento y planes
  de migración. Solo biblioteca estándar, sin rutas fijas y sin
  asumir Redmi/realme/Termux.
- Los adaptadores (detección Termux/Android/Linux, batería, proot/
  podman) viven aquí como sondas inyectables y degradan a "no consta"
  en vez de fallar: un móvil antiguo sin /sys legible sigue sirviendo.

Nada de esto contiene secretos: la configuración declarativa y los
manifiestos rechazan claves con pinta de credencial.
"""
from __future__ import annotations

import json
import os
import platform as _platform
import shutil
import sqlite3
import sys
import urllib.parse
from dataclasses import asdict, dataclass
from pathlib import Path

API_VERSION = "v1"
API_VERSIONS = ("v1",)
PROFILE_NAMES = ("low", "medium", "high")

_SECRET_HINTS = ("token", "secret", "password", "passphrase", "clave",
                 "credential", "api_key", "apikey", "private_key")


def reject_secret_keys(payload, *, where: str = "config") -> None:
    """Config/manifiestos declarativos nunca llevan credenciales."""
    if isinstance(payload, dict):
        for key, value in payload.items():
            lowered = str(key).lower()
            if any(hint in lowered for hint in _SECRET_HINTS):
                raise ValueError(
                    f"{where}: la clave {key!r} parece un secreto; "
                    "los secretos viven fuera de la config declarativa")
            reject_secret_keys(value, where=where)
    elif isinstance(payload, list):
        for item in payload:
            reject_secret_keys(item, where=where)


@dataclass(frozen=True)
class Profile:
    name: str
    max_concurrent_requests: int
    max_parallel_uploads: int
    chunk_bytes: int
    thumbnail_workers: int
    service_memory_mb: int
    service_max_concurrency: int
    idle_stop_seconds: int
    reserve_bytes: int
    quota_fraction: float  # fracción del espacio libre usable como cuota
    budget_ram_mb: int     # presupuesto orientativo proceso Drive
    budget_cpu_percent: int  # orientativo, no un límite duro sin root
    budget_battery: str

    def as_dict(self) -> dict:
        return asdict(self)


PROFILES = {
    # Móvil antiguo reutilizado (p. ej. 2-4 GB RAM): todo acotado,
    # servicios bajo demanda y parada por inactividad agresiva.
    "low": Profile(
        name="low", max_concurrent_requests=12, max_parallel_uploads=2,
        chunk_bytes=4 * 1024**2, thumbnail_workers=1,
        service_memory_mb=128, service_max_concurrency=2,
        idle_stop_seconds=300, reserve_bytes=6 * 1024**3,
        quota_fraction=0.70, budget_ram_mb=220, budget_cpu_percent=60,
        budget_battery="sin trabajo en segundo plano; servicios solo "
                       "bajo demanda y parada idle a los 5 min"),
    "medium": Profile(
        name="medium", max_concurrent_requests=24, max_parallel_uploads=3,
        chunk_bytes=8 * 1024**2, thumbnail_workers=2,
        service_memory_mb=256, service_max_concurrency=4,
        idle_stop_seconds=900, reserve_bytes=8 * 1024**3,
        quota_fraction=0.75, budget_ram_mb=400, budget_cpu_percent=80,
        budget_battery="servicios bajo demanda; parada idle a los 15 min"),
    "high": Profile(
        name="high", max_concurrent_requests=48, max_parallel_uploads=4,
        chunk_bytes=8 * 1024**2, thumbnail_workers=4,
        service_memory_mb=512, service_max_concurrency=8,
        idle_stop_seconds=1800, reserve_bytes=10 * 1024**3,
        quota_fraction=0.80, budget_ram_mb=700, budget_cpu_percent=100,
        budget_battery="parada idle a los 30 min; apto para 1 servicio "
                       "residente ligero además del Drive"),
}


@dataclass
class Capabilities:
    ram_bytes: int | None = None
    cpu_count: int | None = None
    disk_total_bytes: int | None = None
    disk_free_bytes: int | None = None
    battery_percent: int | None = None
    battery_charging: bool | None = None
    adapter: str = "generic"  # termux | android | linux | generic
    python_version: str = ""
    sqlite_version: str = ""
    pillow: bool = False
    fts5: bool = False
    proot: bool = False
    podman: bool = False
    writable: bool = True

    def as_dict(self) -> dict:
        return asdict(self)


def _meminfo_ram() -> int | None:
    try:
        for line in Path("/proc/meminfo").read_text().splitlines():
            if line.startswith("MemTotal:"):
                return int(line.split()[1]) * 1024
    except (OSError, ValueError, IndexError):
        pass
    return None


def _battery() -> tuple[int | None, bool | None]:
    """Batería vía /sys si el kernel la expone; si no, no consta."""
    base = Path("/sys/class/power_supply")
    try:
        entries = sorted(base.iterdir()) if base.is_dir() else []
    except OSError:
        entries = []
    for entry in entries:
        try:
            kind = (entry / "type").read_text().strip().lower()
            if kind != "battery":
                continue
            percent = int((entry / "capacity").read_text().strip())
            status = (entry / "status").read_text().strip().lower()
            return max(0, min(100, percent)), status in (
                "charging", "full")
        except (OSError, ValueError):
            continue
    return None, None


def detect_adapter(env: dict | None = None) -> str:
    env = os.environ if env is None else env
    prefix = env.get("PREFIX", "")
    if "com.termux" in prefix or env.get("TERMUX_VERSION"):
        return "termux"
    if env.get("ANDROID_ROOT") or Path("/system/build.prop").exists():
        return "android"
    if sys.platform.startswith("linux"):
        return "linux"
    return "generic"


def detect_capabilities(data_dir: Path | None = None,
                        env: dict | None = None) -> Capabilities:
    caps = Capabilities(
        ram_bytes=_meminfo_ram(),
        cpu_count=os.cpu_count(),
        adapter=detect_adapter(env),
        python_version=_platform.python_version(),
        sqlite_version=sqlite3.sqlite_version,
        proot=shutil.which("proot") is not None,
        podman=shutil.which("podman") is not None,
    )
    try:
        import PIL  # noqa: F401
        caps.pillow = True
    except Exception:
        caps.pillow = False
    try:
        conn = sqlite3.connect(":memory:")
        conn.execute("CREATE VIRTUAL TABLE t USING fts5(x)")
        conn.close()
        caps.fts5 = True
    except Exception:
        caps.fts5 = False
    caps.battery_percent, caps.battery_charging = _battery()
    target = data_dir or Path.cwd()
    while not target.exists() and target.parent != target:
        target = target.parent
    try:
        usage = shutil.disk_usage(target)
        caps.disk_total_bytes = usage.total
        caps.disk_free_bytes = usage.free
    except OSError:
        pass
    if data_dir is not None:
        caps.writable = os.access(data_dir, os.W_OK) if data_dir.exists() \
            else os.access(data_dir.parent, os.W_OK)
    return caps


def choose_profile(caps: Capabilities, override: str = "auto") -> Profile:
    """Perfil por RAM/CPU/almacenamiento/batería; override manda.

    Reglas conservadoras: lo desconocido no sube de perfil. Batería
    baja y sin cargar baja un escalón (el servidor sigue, pero los
    servicios residentes dejan de tener sentido).
    """
    if override in PROFILES:
        return PROFILES[override]
    ram_gb = (caps.ram_bytes or 0) / 1024**3
    cpus = caps.cpu_count or 1
    free_gb = (caps.disk_free_bytes or 0) / 1024**3
    if ram_gb >= 7 and cpus >= 6 and free_gb >= 40:
        name = "high"
    elif ram_gb >= 5 and cpus >= 4 and free_gb >= 15:
        name = "medium"
    else:
        name = "low"
    if (caps.battery_percent is not None and caps.battery_percent < 25
            and caps.battery_charging is False):
        name = {"high": "medium", "medium": "low", "low": "low"}[name]
    return PROFILES[name]


def recommended_quota(profile: Profile, caps: Capabilities,
                      current_used_bytes: int = 0) -> int:
    """Cuota adaptativa: fracción del libre+usado menos reserva.

    Nunca por debajo de lo ya usado ni de 1 GiB; es una recomendación
    para bootstrap/diagnóstico, no reescribe la cuota configurada de
    un servidor en marcha (eso sorprendería a mitad de subida).
    """
    free = caps.disk_free_bytes or 0
    usable = max(0, free + current_used_bytes - profile.reserve_bytes)
    quota = int(usable * profile.quota_fraction) + current_used_bytes
    return max(quota, current_used_bytes, 1024**3)


# ----------------------------------------------------------------------
# Configuración declarativa simple (JSON, sin secretos)
# ----------------------------------------------------------------------

DEFAULT_DECLARATIVE = {
    "schema": 1,
    "profile": "auto",
    "services": {"enabled": True, "idle_stop_seconds": None},
    "discovery": {"mdns": True, "udp_broadcast": True},
}


def validate_declarative(payload) -> dict:
    if not isinstance(payload, dict):
        raise ValueError("config declarativa: debe ser un objeto JSON")
    reject_secret_keys(payload, where="config declarativa")
    merged = json.loads(json.dumps(DEFAULT_DECLARATIVE))
    profile = payload.get("profile", "auto")
    if profile not in ("auto",) + PROFILE_NAMES:
        raise ValueError(f"profile no válido: {profile!r}")
    merged["profile"] = profile
    services = payload.get("services") or {}
    if not isinstance(services, dict):
        raise ValueError("services debe ser un objeto")
    if "enabled" in services:
        merged["services"]["enabled"] = bool(services["enabled"])
    idle = services.get("idle_stop_seconds")
    if idle is not None:
        idle = int(idle)
        if not 30 <= idle <= 86400:
            raise ValueError("idle_stop_seconds fuera de rango 30..86400")
        merged["services"]["idle_stop_seconds"] = idle
    discovery = payload.get("discovery") or {}
    if isinstance(discovery, dict):
        for key in ("mdns", "udp_broadcast"):
            if key in discovery:
                merged["discovery"][key] = bool(discovery[key])
    return merged


def load_declarative(path: Path) -> dict:
    """Ausente = defaults; presente pero roto = error explícito."""
    if not path.exists():
        return validate_declarative({})
    return validate_declarative(
        json.loads(path.read_text(encoding="utf-8")))


# ----------------------------------------------------------------------
# Contratos, emparejamiento, compatibilidad, migración
# ----------------------------------------------------------------------

def api_contracts() -> dict:
    """Contrato versionado: /api/v1/* es estable; /api/* es alias."""
    return {
        "api_version": API_VERSION,
        "versions": list(API_VERSIONS),
        "base": "/api/v1",
        "auth": "Authorization: Bearer <token de dispositivo o frase "
                "maestra>; gestión de dispositivos/servicios "
                "sensibles exige scope admin",
        "routes": [
            "GET /health (público, identidad no secreta)",
            "GET /api/v1/platform",
            "GET /api/v1/services",
            "GET /api/v1/services/{id}",
            "POST /api/v1/services/{id}/start|stop|restart",
            "POST /api/v1/services/{id}/rotate-token (admin)",
            "ANY /svc/{id}/{path} (proxy autenticado, arranca bajo demanda)",
            "GET /api/v1/pairing (payload QR sin secretos)",
            "GET /api/v1/setup (asistente servidor: hardware/perfil/"
            "almacenamiento/batería/red/compatibilidad/recuperación)",
            "GET /api/v1/compatibility",
            "Drive: /api/files, /api/uploads, /api/albums, ... "
            "(alias sin versión, mismo contrato v1)",
        ],
        "compatibility": "clientes anteriores siguen usando /api/*; "
                         "un cliente nuevo debe fijar server_id tras "
                         "/health antes de enviar credenciales",
    }


def pairing_payload(*, server_id: str, base_url: str, version: str,
                    profile: str) -> dict:
    """Payload QR/frase: descubre e identifica, NO lleva la frase.

    El cliente escanea (o teclea la URL), verifica /health contra
    server_id y entonces pide la frase maestra una sola vez para
    emparejar su propio token revocable. Meter la frase en el QR
    convertiría una foto del QR en acceso permanente.
    """
    query = urllib.parse.urlencode({
        "v": "1", "server_id": server_id, "url": base_url,
        "version": version, "profile": profile,
    })
    from . import LEGACY_PAIRING_SCHEME, PAIRING_SCHEME
    return {
        "qr_text": f"{PAIRING_SCHEME}://pair?{query}",
        "legacy_qr_text": f"{LEGACY_PAIRING_SCHEME}://pair?{query}",
        "base_url": base_url,
        "server_id": server_id,
        "version": version,
        "profile": profile,
        "steps": [
            "1. Misma Wi-Fi; escanea el QR o escribe la URL",
            "2. La app verifica /health y fija server_id",
            "3. Introduce la frase maestra una vez: se crea un token "
            "de dispositivo revocable y la frase no se guarda",
        ],
        "contains_secret": False,
    }


def compatibility_report(caps: Capabilities, profile: Profile) -> dict:
    checks = []

    def check(name, ok, detail):
        checks.append({"name": name, "ok": bool(ok), "detail": detail})

    major_minor = tuple(int(p) for p in caps.python_version.split(".")[:2]
                        if p.isdigit())
    check("python>=3.10", major_minor >= (3, 10), caps.python_version)
    check("sqlite", bool(caps.sqlite_version), caps.sqlite_version)
    check("fts5 (opcional, búsqueda)", caps.fts5,
          "disponible" if caps.fts5 else "no; búsqueda degrada a LIKE")
    check("pillow (opcional, miniaturas servidor)", caps.pillow,
          "disponible" if caps.pillow else
          "no; miniaturas las genera el cliente")
    check("datos escribibles", caps.writable, caps.adapter)
    check("espacio libre>=2GiB",
          (caps.disk_free_bytes or 0) >= 2 * 1024**3,
          f"{(caps.disk_free_bytes or 0) / 1024**3:.1f} GiB libres")
    check("proot (opcional, no requerido)", caps.proot,
          "presente" if caps.proot else "ausente; runtime sin root "
          "usa procesos aislados por directorio, no lo necesita")
    check("podman (opcional, no requerido)", caps.podman,
          "presente" if caps.podman else "ausente; en Termux/Android "
          "suele exigir root o fallar por cgroups, no se usa")
    required_ok = all(c["ok"] for c in checks
                      if not c["name"].endswith("(opcional, no requerido)")
                      and "opcional" not in c["name"])
    return {
        "adapter": caps.adapter,
        "profile": profile.name,
        "compatible": required_ok,
        "checks": checks,
        "capabilities": caps.as_dict(),
        "budgets": {
            "ram_mb_drive_orientativo": profile.budget_ram_mb,
            "cpu_percent_orientativo": profile.budget_cpu_percent,
            "battery": profile.budget_battery,
            "note": "presupuestos orientativos medidos/estimados; sin "
                    "root no hay cgroups duros en Android/Termux",
        },
    }


def migration_plan(source: Path, dest: Path) -> dict:
    """Plan de migración/importación sin tocar nada (dry-run).

    Reconoce un directorio de datos Drive (catalog.sqlite3 + objects)
    o un paquete de backup .tar.gz. La importación real la hace
    tools/migrate_import.py con --apply y destino vacío.
    """
    source, dest = Path(source), Path(dest)
    kind = "unknown"
    files = bytes_total = 0
    if source.is_file() and source.name.endswith((".tar.gz", ".tgz")):
        kind = "backup_package"
        files, bytes_total = 1, source.stat().st_size
    elif source.is_dir() and (source / "catalog.sqlite3").exists():
        kind = "data_dir"
        for path in source.rglob("*"):
            if path.is_file() and path.name not in (
                    "token.txt", "server-id.txt"):
                files += 1
                bytes_total += path.stat().st_size
    dest_state = "absent"
    if dest.exists():
        dest_state = "empty" if dest.is_dir() and not any(dest.iterdir()) \
            else "non_empty"
    return {
        "kind": kind,
        "source": str(source),
        "dest": str(dest),
        "files": files,
        "bytes": bytes_total,
        "dest_state": dest_state,
        "secrets_copied": False,
        "notes": [
            "token.txt/server-id.txt y tokens de servicio NO se copian: "
            "el destino genera identidad y frase nuevas y se re-empareja",
            "destino no vacío = importación rechazada (nunca sobrescribir)",
            "tras importar: verificar /health, conteo de catálogo y "
            "una descarga de muestra antes de retirar el origen",
        ],
        "ready": kind != "unknown" and dest_state in ("absent", "empty"),
    }


# ----------------------------------------------------------------------
# Asistente de instalación servidor (fase 3, bloque 2)
# ----------------------------------------------------------------------

def lan_addresses() -> list[str]:
    """IPs LAN propias sin salir a Internet (solo interfaces locales)."""
    import socket
    found: list[str] = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None,
                                       socket.AF_INET):
            ip = info[4][0]
            if ip not in found and not ip.startswith("127."):
                found.append(ip)
    except OSError:
        pass
    return found


def setup_report(caps: Capabilities, profile: Profile, *,
                 version: str, port: int = 8080,
                 data_dir: str = "", catalog_files: int | None = None,
                 paired_devices: int | None = None) -> dict:
    """Informe del asistente servidor: detectar y guiar, sin secretos.

    Reutiliza capacidades/perfil/compatibilidad existentes (DRY): aquí
    solo se ordena como pasos con estado y recuperación ante fallos.
    """
    compat = compatibility_report(caps, profile)
    free_gb = (caps.disk_free_bytes or 0) / 1024**3
    steps = [
        {"id": "hardware", "title": "Hardware detectado",
         "ok": caps.ram_bytes is not None,
         "detail": f"RAM {(caps.ram_bytes or 0) / 1024**3:.1f} GiB · "
                   f"{caps.cpu_count or '?'} CPU · adaptador {caps.adapter}"},
        {"id": "profile", "title": "Perfil recomendado",
         "ok": True,
         "detail": f"{profile.name}: hasta "
                   f"{profile.max_parallel_uploads} subidas en paralelo, "
                   f"servicios bajo demanda, parada idle "
                   f"{profile.idle_stop_seconds // 60} min"},
        {"id": "storage", "title": "Almacenamiento",
         "ok": free_gb >= 2,
         "detail": f"{free_gb:.1f} GiB libres · cuota recomendada "
                   f"{recommended_quota(profile, caps) / 1024**3:.1f} GiB"
                   + (f" · datos en {data_dir}" if data_dir else "")},
        {"id": "battery", "title": "Batería",
         "ok": caps.battery_percent is None or caps.battery_percent >= 25
               or bool(caps.battery_charging),
         "detail": ("no consta (sin /sys legible); deja el móvil "
                    "enchufado y sin restricciones de batería para "
                    "Termux" if caps.battery_percent is None else
                    f"{caps.battery_percent}%"
                    + (" cargando" if caps.battery_charging else
                       " sin cargar: enchúfalo para uso continuo"))},
        {"id": "network", "title": "Red local",
         "ok": True,
         "detail": "escucha en LAN puerto " + str(port) +
                   (" · IPs " + ", ".join(lan_addresses())
                    if lan_addresses() else
                    " · IP no detectada: usa la que muestra tu Wi-Fi") +
                   "; no abras puertos del router"},
        {"id": "pairing", "title": "Emparejar el móvil nuevo",
         "ok": True,
         "detail": "QR/texto de /api/v1/pairing (sin frase dentro) o "
                   "descubrimiento automático en la misma Wi-Fi; la "
                   "frase maestra se introduce una vez en la app"},
    ]
    recovery = [
        "Si la app no encuentra el servidor: misma Wi-Fi, servidor "
        "encendido y diagnóstico de descubrimiento en Ajustes (dice "
        "servicio/identidad/timeout/401 y la URL probada).",
        "Si el móvil servidor se reinicia: Termux:Boot + supervisor "
        "relanzan; revisa ~/logs/boot.log y el log del servidor.",
        "Si cambias de móvil servidor: copia el directorio de datos "
        "o restaura un paquete de backup; identidad y frase nuevas "
        "implican re-emparejar (los datos no se pierden).",
        "Nunca borres el directorio de datos para «arreglar»: el "
        "bootstrap es idempotente y conserva identidad, frase y "
        "catálogo; repítelo sin miedo.",
    ]
    return {
        "brand": "NestStore", "version": version,
        "adapter": caps.adapter, "profile": profile.name,
        "compatible": compat["compatible"],
        "capabilities": caps.as_dict(),
        "compatibility": compat,
        "recommended_quota_bytes": recommended_quota(profile, caps),
        "catalog_files": catalog_files,
        "paired_devices": paired_devices,
        "steps": steps, "recovery": recovery,
        "contains_secret": False,
    }
