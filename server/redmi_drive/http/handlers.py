from __future__ import annotations

import hashlib
import json
import threading
import time as _time
from dataclasses import dataclass, field
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler
from pathlib import Path
from urllib.parse import parse_qs, quote, unquote, urlparse

from .. import __version__
from ..auth import AuthContext, Authenticator, redact_log
from ..i18n import catalog as i18n_catalog, localized_error, resolve_locale
from ..metrics import MetricsRegistry
from ..errors import (DriveError, ForbiddenError, NotFoundError,
                      PayloadTooLargeError, RateLimitedError,
                      ValidationError)
from ..services.sharing import stream_zip
from ..validation import parse_bool, parse_range  # noqa: F401
from .router import Router
from .share_page import render_share_page, render_share_unavailable
from .web import INDEX_HTML, SETUP_HTML

# Sent on EVERY response (success, error, HEAD, file/range). The web UI
# is a single inline page, so its CSP allows inline script/style but
# nothing external; API/file responses get a deny-all CSP.
WEB_CSP = (
    "default-src 'none'; script-src 'unsafe-inline'; "
    "style-src 'unsafe-inline'; img-src blob: data:; connect-src 'self'; "
    "base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
)
API_CSP = "default-src 'none'; frame-ancestors 'none'"
SHARE_CSP = ("default-src 'none'; style-src 'unsafe-inline'; "
             "base-uri 'none'; form-action 'none'; frame-ancestors 'none'")


def security_headers(path: str, content_type: str = "") -> dict:
    headers = {
        "X-Content-Type-Options": "nosniff",
        "X-Frame-Options": "DENY",
        "Referrer-Policy": "no-referrer",
        "Content-Security-Policy": (
            SHARE_CSP if path.startswith("/s/")
            else WEB_CSP if content_type.startswith("text/html")
            else API_CSP
        ),
    }
    # API payloads (including downloads and the one-time pairing token)
    # and the web shell must never be stored by caches/history proxies.
    if path.startswith("/api/") or path.startswith("/s/") or path in ("/", "/health", "/setup"):
        headers["Cache-Control"] = "no-store"
    return headers


@dataclass
class Request:
    method: str
    path: str
    query: dict
    headers: object
    params: dict
    body: bytes = b""
    client_ip: str = ""
    auth: AuthContext | None = None
    head_only: bool = False
    # Objeto de clúster en streaming (1.29.0): temporal ya hasheado.
    stream_path: object | None = None
    stream_sha256: str = ""
    stream_size: int = 0
    peer_node_id: str = ""
    principal: object | None = None

    def json(self) -> dict:
        if not self.body:
            return {}
        try:
            payload = json.loads(self.body.decode("utf-8"))
        except Exception:
            raise ValidationError("JSON no válido")
        if not isinstance(payload, dict):
            raise ValidationError("JSON debe ser un objeto")
        return payload

    def first(self, key: str):
        values = self.query.get(key)
        return values[0] if values else None


@dataclass
class Response:
    status: int = 200
    payload: dict | None = None
    body: bytes | None = None
    content_type: str = "application/json; charset=utf-8"
    file_path: Path | None = None
    download_name: str | None = None
    # Slice de archivo (1.27.0, MP4 embebido en motion photo):
    # Range y Content-Length se calculan sobre el slice, no sobre
    # el objeto entero. disposition inline = reproducir en el
    # cliente; attachment = descargar (defecto histórico).
    file_offset: int = 0
    file_length: int | None = None
    disposition: str = "attachment"
    headers: dict = field(default_factory=dict)
    # Streaming (ZIP compartido): iterable de chunks sin Content-Length
    # conocido; la conexión se cierra al terminar.
    stream: object | None = None


def json_response(payload: dict, status: int = 200) -> Response:
    return Response(status=status, payload=payload)


def _if_none_match_matches(header: str | None, etag: str) -> bool:
    """Comparación débil RFC 9110 de If-None-Match para GET/HEAD:
    lista separada por comas, prefijo W/ ignorado y ``*`` casa con
    cualquier representación actual."""
    if not header:
        return False
    for candidate in header.split(","):
        candidate = candidate.strip()
        if candidate == "*":
            return True
        if candidate.startswith(("W/", "w/")):
            candidate = candidate[2:].strip()
        if candidate == etag:
            return True
    return False


_BATTERY_CACHE: dict = {"at": 0.0, "value": None}


def _battery_status():
    """Batería si el sistema la expone; None honesto si no.

    Orden: termux-battery-status (Termux:API, si Adrian lo instaló),
    /sys/class/power_supply (Linux; en Android sin root suele no ser
    legible). Caché 60 s: el panel no debe lanzar procesos en bucle.
    """
    now = _time.monotonic()
    if now - _BATTERY_CACHE["at"] < 60:
        return _BATTERY_CACHE["value"]
    value = None
    try:
        import shutil
        import subprocess
        exe = shutil.which("termux-battery-status")
        if exe:
            out = subprocess.run([exe], capture_output=True, text=True,
                                 timeout=3)
            data = json.loads(out.stdout or "{}")
            if isinstance(data.get("percentage"), (int, float)):
                value = {
                    "percent": int(data["percentage"]),
                    "charging": str(data.get("status", "")).upper()
                    in ("CHARGING", "FULL"),
                    "source": "termux-api",
                }
    except Exception:
        value = None
    if value is None:
        try:
            for supply in Path("/sys/class/power_supply").iterdir():
                capacity = supply / "capacity"
                if capacity.is_file():
                    percent = int(capacity.read_text().strip())
                    status_file = supply / "status"
                    status = (status_file.read_text().strip()
                              if status_file.is_file() else "")
                    value = {"percent": percent,
                             "charging": status in ("Charging", "Full"),
                             "source": "sysfs"}
                    break
        except Exception:
            value = None
    _BATTERY_CACHE.update(at=now, value=value)
    return value


class DriveApplication:
    """Composition root for services used by HTTP handlers."""

    def __init__(self, *, config, db, auth: Authenticator, files, folders,
                 uploads, backups, stats, discovery, updates=None,
                 derivatives=None, devices=None, albums=None,
                 taken_at=None, shares=None, search=None,
                 activity=None, home=None, versions=None,
                 annotations=None, cleanup=None, analysis=None, c2=None, c3=None,
                 platform_info=None, runtime=None, reliability=None,
                 experience=None, motion=None, cluster=None, compute=None, family=None,
                 block_d=None):
        self.config = config
        self.db = db
        self.auth = auth
        self.files = files
        self.folders = folders
        self.albums = albums
        self.taken_at = taken_at
        self.shares = shares
        self.search = search
        self.activity = activity
        self.home = home
        self.versions = versions
        self.annotations = annotations
        self.cleanup = cleanup
        self.analysis = analysis
        self.c2 = c2
        self.c3 = c3
        self.reliability = reliability
        self.experience = experience
        self.motion = motion
        self.cluster = cluster
        self.compute = compute
        self.family = family
        self.block_d = block_d
        self.uploads = uploads
        self.backups = backups
        self.derivatives = derivatives
        self.devices = devices
        self.stats = stats
        self.discovery = discovery
        self.updates = updates
        self.platform_info = platform_info
        self.runtime = runtime
        self.metrics = MetricsRegistry()
        limit = 12
        if platform_info is not None:
            limit = platform_info["profile_obj"].max_concurrent_requests
        self._request_semaphore = threading.BoundedSemaphore(limit)
        self.router = self._build_router()

    def _build_router(self) -> Router:
        r = Router()
        # The ONLY public routes. Everything else needs a Bearer
        # credential (master passphrase or device token) with scope.
        r.add("GET", "/", lambda req: Response(
            body=INDEX_HTML.encode(), content_type="text/html; charset=utf-8"),
            required_scope=None)
        r.add("GET", "/health", lambda req: json_response(self.stats.health()),
              required_scope=None)
        # Asistente servidor (fase 3 bloque 2): shell pública sin
        # datos; el diagnóstico exige Bearer como el resto de la API.
        r.add("GET", "/setup", lambda req: Response(
            body=SETUP_HTML.encode(),
            content_type="text/html; charset=utf-8"),
            required_scope=None)
        r.add("GET", "/api/stats", lambda req: json_response(self.stats.stats()))
        # 1.16.0: diagnóstico local resumido (métricas en memoria sin
        # secretos/IP/query, presupuestos y tamaño de catálogo).
        r.add("GET", "/api/diagnostics",
              lambda req: json_response(self.diagnostics()))
        # Plataforma portable + runtime (1.18.0): contrato v1 y alias
        # sin versión. Lectura/arranque/parada con scope drive (token
        # de dispositivo); rotar token de servicio exige admin.
        for prefix in ("/api/v1", "/api"):
            r.add("GET", f"{prefix}/platform",
                  lambda req: json_response(self.platform_payload()))
            r.add("GET", f"{prefix}/compatibility",
                  lambda req: json_response(self.compatibility_payload()))
            r.add("GET", f"{prefix}/pairing",
                  lambda req: json_response(self.pairing_payload(req)))
            r.add("GET", f"{prefix}/setup",
                  lambda req: json_response(self.setup_payload(req)))
            r.add("GET", f"{prefix}/services",
                  lambda req: json_response(self.services_catalog()))
            r.add("GET", f"{prefix}/services/{{id}}",
                  lambda req: json_response(
                      self.service_describe(req.params["id"])))
            for action in ("start", "stop", "restart", "install",
                           "uninstall", "update", "enable", "disable"):
                r.add("POST", f"{prefix}/services/{{id}}/{action}",
                      lambda req, action=action: json_response(
                          self.service_action(req.params["id"], action,
                                              req)))
            r.add("POST", f"{prefix}/services/{{id}}/permissions",
                  lambda req: json_response(self.service_permissions(
                      req.params["id"], req)))
            r.add("GET", f"{prefix}/services/{{id}}/logs",
                  lambda req: json_response(self.service_logs(
                      req.params["id"], req)))
            r.add("POST", f"{prefix}/services/{{id}}/rotate-token",
                  lambda req: json_response(
                      self.service_action(req.params["id"], "rotate")),
                  required_scope="admin")
        # Proxy autenticado a servicios en loopback: arranca bajo
        # demanda. Nunca expone el puerto del servicio a la LAN.
        for method in ("GET", "POST", "PUT", "PATCH", "DELETE"):
            r.add(method, "/svc/{id}/{path:path}", self._service_proxy)
            r.add(method, "/svc/{id}", self._service_proxy_root)
        # Más Drive (1.14.0): Inicio, búsqueda avanzada y actividad.
        r.add("GET", "/api/home",
              lambda req: json_response(self.home.home()))
        r.add("GET", "/api/search",
              lambda req: json_response(self.search.search(req.query)))
        # Experiencia + idiomas (1.26.0, bloque 5): inicio por
        # servicios, búsqueda global agregada y catálogo ES/EN.
        # ?lang= manda sobre Accept-Language; fallback español.
        for prefix in ("/api", "/api/v1"):
            r.add("GET", f"{prefix}/experience/home",
                  lambda req: json_response(self.experience_home(req)))
            r.add("GET", f"{prefix}/experience/search",
                  lambda req: json_response(
                      self.experience_search(req)))
            r.add("GET", f"{prefix}/i18n",
                  lambda req: json_response(
                      i18n_catalog(self._locale(req))))
        r.add("GET", "/api/activity",
              lambda req: json_response(
                  self.activity.list_activity(req.query)))
        # Más Drive 3B (1.15.0): limpieza/duplicados, offline,
        # versiones, etiquetas/comentarios. Scope drive; la limpieza
        # nunca purga y offline es solo manifiesto de caché.
        r.add("GET", "/api/cleanup",
              lambda req: json_response(self.cleanup.cleanup(req.query)))
        r.add("POST", "/api/cleanup/actions",
              lambda req: json_response(self.cleanup.cleanup_action(
                  req.json(), auth=req.auth, ip=req.client_ip)))
        r.add("GET", "/api/offline/manifest",
              lambda req: json_response(
                  self.cleanup.offline_manifest(req.query)))
        # Bloque C1 (1.19.0): análisis derivado local + similares.
        # Scope drive; nada borra (papelera lógica con confirmación
        # vía cleanup trash_similar conservando el keeper).
        r.add("GET", "/api/cleanup/similar",
              lambda req: json_response(
                  self.analysis.similar_groups(req.query)))
        r.add("GET", "/api/analysis/status",
              lambda req: json_response(self.analysis.status()))
        r.add("GET", "/api/analysis/pending",
              lambda req: json_response(
                  self.analysis.pending(req.query)))
        r.add("POST", "/api/analysis/results",
              lambda req: json_response(self.analysis.submit_results(
                  req.json(), auth=req.auth)))
        r.add("POST", "/api/analysis/phash/backfill",
              lambda req: json_response(
                  self.analysis.phash_backfill(req.json())))
        r.add("GET", "/api/files/{id}/analysis",
              lambda req: json_response(
                  self.analysis.file_analysis(req.params["id"])))
        r.add("POST", "/api/files/{id}/auto-labels",
              lambda req: json_response(self.analysis.decide_label(
                  req.params["id"], req.json(), auth=req.auth)))
        r.add("GET", "/api/tags",
              lambda req: json_response(
                  self.annotations.list_all_tags()))
        for target in ("files", "albums"):
            kind = "file" if target == "files" else "album"
            r.add("GET", f"/api/{target}/{{id}}/tags",
                  lambda req, kind=kind: json_response(
                      self.annotations.get_tags(
                          kind, req.params["id"])))
            r.add("POST", f"/api/{target}/{{id}}/tags",
                  lambda req, kind=kind: json_response(
                      self.annotations.add_tags(
                          kind, req.params["id"], req.json(),
                          auth=req.auth), 201))
            r.add("PUT", f"/api/{target}/{{id}}/tags",
                  lambda req, kind=kind: json_response(
                      self.annotations.set_tags(
                          kind, req.params["id"], req.json(),
                          auth=req.auth)))
            r.add("POST", f"/api/{target}/{{id}}/tags/remove",
                  lambda req, kind=kind: json_response(
                      self.annotations.remove_tags(
                          kind, req.params["id"], req.json(),
                          auth=req.auth)))
            r.add("GET", f"/api/{target}/{{id}}/comments",
                  lambda req, kind=kind: json_response(
                      self.annotations.list_comments(
                          kind, req.params["id"])))
            r.add("POST", f"/api/{target}/{{id}}/comments",
                  lambda req, kind=kind: json_response(
                      self.annotations.add_comment(
                          kind, req.params["id"], req.json(),
                          auth=req.auth), 201))
        r.add("PATCH", "/api/comments/{id}",
              lambda req: json_response(
                  self.annotations.update_comment(
                      req.params["id"], req.json(), auth=req.auth)))
        r.add("DELETE", "/api/comments/{id}",
              lambda req: json_response(
                  self.annotations.delete_comment(
                      req.params["id"], auth=req.auth)))
        r.add("GET", "/api/files/{id}/versions",
              lambda req: json_response(
                  self.versions.list_versions(req.params["id"])))
        r.add("GET", "/api/files/{id}/versions/{version_id}/download",
              lambda req: self._version_download(req))
        r.add("POST", "/api/files/{id}/versions/{version_id}/restore",
              lambda req: json_response(
                  self.versions.restore_version(
                      req.params["id"], req.params["version_id"],
                      auth=req.auth, ip=req.client_ip)))
        # Compartir temporal LAN (1.12.0): la página/descarga pública
        # solo existe con token válido en la ruta; errores genéricos.
        # La gestión exige scope drive como el resto de la API.
        r.add("GET", "/s/{token}", self._share_page, required_scope=None)
        r.add("GET", "/s/{token}/download", self._share_download,
              required_scope=None)
        r.add("POST", "/api/shares",
              lambda req: json_response(self.shares.create_share(
                  req.json(), auth=req.auth, ip=req.client_ip), 201))
        r.add("GET", "/api/shares",
              lambda req: json_response(self.shares.list_shares(req.query)))
        r.add("POST", "/api/shares/{id}/revoke",
              lambda req: json_response(self.shares.revoke_share(
                  req.params["id"], auth=req.auth, ip=req.client_ip)))
        # Devices: pair/list/rename-other/revoke-other are admin (master
        # only); me* routes accept a device token (or master, per contract).
        # "me"/"pair" are registered before {id} so they win matching.
        r.add("POST", "/api/devices/pair",
              lambda req: json_response(
                  self.devices.pair(req.json(), ip=req.client_ip), 201),
              required_scope="admin")
        r.add("GET", "/api/devices",
              lambda req: json_response(self.devices.list_devices()),
              required_scope="admin")
        r.add("GET", "/api/devices/me",
              lambda req: json_response(self.devices.me(req.auth)))
        r.add("PATCH", "/api/devices/me",
              lambda req: json_response(
                  self.devices.rename_me(req.auth, req.json(), ip=req.client_ip)))
        r.add("POST", "/api/devices/me/revoke",
              lambda req: json_response(
                  self.devices.revoke_me(req.auth, ip=req.client_ip)))
        r.add("PATCH", "/api/devices/{id}",
              lambda req: json_response(self.devices.rename(
                  req.params["id"], req.json(), ip=req.client_ip)),
              required_scope="admin")
        r.add("POST", "/api/devices/{id}/revoke",
              lambda req: json_response(self.devices.revoke(
                  req.params["id"], ip=req.client_ip)),
              required_scope="admin")
        # App updates (authenticated; package served only from updates dir)
        r.add("GET", "/api/app-update", lambda req: json_response(self.updates.manifest_payload()))
        r.add("GET", "/api/app-update/download", lambda req: self._app_update_download())
        # Trash summary + bulk trash/restore/purge (1.8.0). Same
        # "drive" scope as individual trash/restore/purge: a device
        # token can already purge file by file, so admin-only bulk
        # would not add protection. Registered before {id} routes.
        r.add("GET", "/api/trash", lambda req: json_response(self.files.trash_summary()))
        for action, method in (("trash", "trash_all"),
                               ("restore", "restore_all"),
                               ("purge", "purge_trash")):
            r.add("POST", f"/api/files/bulk/{action}",
                  lambda req, method=method: json_response(getattr(
                      self.files, method)(
                      req.json(), auth=req.auth, ip=req.client_ip)))
        # Timeline por fecha de captura + acciones en bloque por ids
        # (1.10.0, scope drive). bulk-actions se registra antes de
        # {id}; no confundir con /api/files/bulk/trash|restore|purge
        # (todo el catálogo), que sigue intacto arriba.
        r.add("GET", "/api/timeline",
              lambda req: json_response(self.files.list_timeline(req.query)))
        # Índice timeline completo para el scrubber (1.28.0, scope
        # drive): secciones mes/año con offset/cursor de salto y
        # ETag/If-None-Match. Alias v1 como el resto de la API nueva;
        # el cursor devuelto se usa en GET /api/timeline.
        for prefix in ("/api", "/api/v1"):
            r.add("GET", f"{prefix}/timeline/index",
                  lambda req: self._timeline_index(req))
        r.add("POST", "/api/files/bulk-actions",
              lambda req: json_response(self.files.bulk_actions(
                  req.json(), auth=req.auth, ip=req.client_ip)))
        # Reconcile de fecha de captura por SHA-256 (1.10.1, scope
        # drive): el cliente declara mediastore/date_modified y el
        # servidor aplica solo si mejora la fuente almacenada. Antes
        # de {id} para que "taken-at" no se lea como un id.
        r.add("POST", "/api/files/taken-at/reconcile",
              lambda req: json_response(self.taken_at.reconcile(
                  req.json(), auth=req.auth, ip=req.client_ip)))
        # Hashes vivos verificados para liberar espacio local
        # (1.11.0, scope drive): una entrada por sha256 vivo con
        # objeto físico comprobado por tamaño; sin nombres ni rutas.
        # Antes de {id} para que "live-hashes" no se lea como un id.
        r.add("GET", "/api/files/live-hashes",
              lambda req: json_response(
                  self.files.list_live_hashes(req.query)))
        # Álbumes (1.10.0; tematizados 1.13.0, scope drive;
        # mutaciones auditadas sin contenido).
        r.add("GET", "/api/albums",
              lambda req: json_response(self.albums.list_albums()))
        r.add("POST", "/api/albums",
              lambda req: json_response(self.albums.create_album(
                  req.json(), auth=req.auth, ip=req.client_ip), 201))
        r.add("GET", "/api/albums/{id}",
              lambda req: json_response(
                  self.albums.get_album(req.params["id"])))
        r.add("PATCH", "/api/albums/{id}",
              lambda req: json_response(self.albums.update_album(
                  req.params["id"], req.json(),
                  auth=req.auth, ip=req.client_ip)))
        r.add("DELETE", "/api/albums/{id}",
              lambda req: json_response(self.albums.delete_album(
                  req.params["id"], auth=req.auth, ip=req.client_ip)))
        r.add("GET", "/api/albums/{id}/files",
              lambda req: json_response(self.albums.list_album_files(
                  req.params["id"], req.query)))
        r.add("POST", "/api/albums/{id}/files",
              lambda req: json_response(self.albums.add_files(
                  req.params["id"], req.json(),
                  auth=req.auth, ip=req.client_ip)))
        r.add("POST", "/api/albums/{id}/files/remove",
              lambda req: json_response(self.albums.remove_files(
                  req.params["id"], req.json(),
                  auth=req.auth, ip=req.client_ip)))
        # Files CRUD
        r.add("GET", "/api/files", lambda req: json_response(self.files.list_files(req.query)))
        r.add("GET", "/api/files/{id}", lambda req: json_response(
            self.files.get_file_dict(
                req.params["id"],
                include_location=req.first("include_location")
                in ("1", "true", "yes"))))
        r.add("PATCH", "/api/files/{id}", lambda req: json_response(
            self.files.update_file(req.params["id"], req.json(),
                                   auth=req.auth, ip=req.client_ip)))
        r.add("DELETE", "/api/files/{id}", lambda req: json_response(
            self.files.trash_file(req.params["id"], auth=req.auth,
                                  ip=req.client_ip)))
        r.add("POST", "/api/files/{id}/restore", lambda req: json_response(
            self.files.restore_file(req.params["id"], auth=req.auth,
                                    ip=req.client_ip)))
        r.add("DELETE", "/api/files/{id}/purge", lambda req: json_response(
            self.files.purge_file(req.params["id"], auth=req.auth,
                                  ip=req.client_ip)))
        r.add("GET", "/api/files/{id}/transcoded",
              lambda req: self._file_transcoded(req))
        for action in ("download", "thumbnail", "preview"):
            r.add("GET", f"/api/files/{{id}}/{action}",
                  lambda req, action=action: self._file_binary(req.params["id"], action))
        # Foto en movimiento (1.27.0): MP4 embebido con Range sobre
        # el slice; ?download=1 lo sirve como adjunto .mp4. Scope
        # drive como el resto de binarios de archivo.
        r.add("GET", "/api/files/{id}/motion",
              lambda req: self._file_motion(req))
        # Client-supplied derivatives (video/PDF frames, image backfill)
        for kind in ("thumbnail", "preview"):
            r.add("PUT", f"/api/files/{{id}}/derivatives/{kind}",
                  lambda req, kind=kind: self._put_derivative(req, kind))
        # Folders CRUD
        r.add("GET", "/api/folders", lambda req: json_response(self.folders.list_folders(req.first("parent_id"))))
        r.add("POST", "/api/folders", lambda req: json_response(
            self.folders.create_folder(req.json(), auth=req.auth), 201))
        r.add("GET", "/api/folders/{id}", lambda req: json_response(self.folders.get_folder(req.params["id"])))
        r.add("PATCH", "/api/folders/{id}", lambda req: json_response(
            self.folders.update_folder(req.params["id"], req.json(),
                                       auth=req.auth)))
        r.add("DELETE", "/api/folders/{id}", lambda req: json_response(
            self.folders.delete_folder(req.params["id"],
                                       auth=req.auth)))
        # Uploads workflow + cancel/cleanup
        r.add("POST", "/api/uploads", self._create_upload)
        r.add("GET", "/api/uploads/{id}", lambda req: json_response(self.uploads.get_upload(req.params["id"])))
        r.add("PATCH", "/api/uploads/{id}", self._append_chunk)
        r.add("POST", "/api/uploads/{id}/complete", self._complete_upload)
        r.add("DELETE", "/api/uploads/{id}", lambda req: json_response(self.uploads.cancel_upload(req.params["id"])))
        r.add("POST", "/api/maintenance/uploads/cleanup", self._cleanup_uploads)
        # Backups CRUD

        # Bloque C2 (1.20.0): lugares opt-in, editor (receta), sync
        # selectiva e invitados LAN. Gestión scope drive; rutas de
        # invitado públicas en el router pero autenticadas por token
        # rg1 acotado dentro del servicio (401/403 si no).
        r.add("GET", "/api/locations/status",
              lambda req: json_response(self.c2.location_status()))
        r.add("POST", "/api/locations/settings",
              lambda req: json_response(self.c2.set_location_enabled(
                  req.json(), ip=req.client_ip)))
        r.add("POST", "/api/locations/ingest",
              lambda req: json_response(self.c2.ingest_locations(
                  req.json(), ip=req.client_ip)))
        r.add("POST", "/api/locations/scan",
              lambda req: json_response(self.c2.scan_locations(
                  req.json(), ip=req.client_ip)))
        r.add("GET", "/api/locations/clusters",
              lambda req: json_response(
                  self.c2.location_clusters(req.query)))
        r.add("DELETE", "/api/files/{id}/location",
              lambda req: json_response(self.c2.delete_location(
                  req.params["id"], ip=req.client_ip)))
        r.add("POST", "/api/files/{id}/edit-recipe",
              lambda req: json_response(self.c2.save_recipe(
                  req.params["id"], req.json(), auth=req.auth), 201))
        r.add("GET", "/api/files/{id}/edit-recipes",
              lambda req: json_response(
                  self.c2.list_recipes(req.params["id"])))
        r.add("GET", "/api/sync/selective/pins",
              lambda req: json_response(
                  self.c2.list_pins(auth=req.auth)))
        r.add("PUT", "/api/sync/selective/pins",
              lambda req: json_response(self.c2.set_pin(
                  req.json(), auth=req.auth)))
        r.add("DELETE", "/api/sync/selective/pins/{target_type}/{id}",
              lambda req: json_response(self.c2.delete_pin(
                  req.params["target_type"], req.params["id"],
                  auth=req.auth)))
        r.add("GET", "/api/sync/selective/manifest",
              lambda req: json_response(
                  self.c2.selective_manifest(auth=req.auth)))
        r.add("POST", "/api/guests",
              lambda req: json_response(self.c2.create_guest(
                  req.json(), auth=req.auth, ip=req.client_ip), 201))
        r.add("GET", "/api/guests",
              lambda req: json_response(self.c2.list_guests()))
        r.add("POST", "/api/guests/{id}/revoke",
              lambda req: json_response(self.c2.revoke_guest(
                  req.params["id"], ip=req.client_ip)))
        r.add("GET", "/api/guest/files",
              lambda req: json_response(self.c2.guest_list(
                  req.headers, ip=req.client_ip)),
              required_scope=None)
        r.add("GET", "/api/guest/files/{id}/download",
              self._guest_download, required_scope=None)
        r.add("POST", "/api/guest/upload", self._guest_upload,
              required_scope=None)
        r.add("PATCH", "/api/guest/files/{id}",
              lambda req: json_response(self.c2.guest_edit(
                  req.headers, req.params["id"], req.json(),
                  ip=req.client_ip)), required_scope=None)
        r.add("GET", "/api/backups", lambda req: json_response(self.backups.list_backups(req.query)))
        r.add("GET", "/api/backups/schedule",
              lambda req: json_response(self.c3.schedule_status()))
        r.add("PUT", "/api/backups/schedule",
              lambda req: json_response(self.c3.set_schedule(
                  req.json(), ip=req.client_ip)))
        r.add("POST", "/api/backups", lambda req: json_response(self.backups.create_backup(), 201))
        r.add("GET", "/api/backups/{id}", lambda req: json_response(self.backups.get_backup_dict(req.params["id"])))
        r.add("GET", "/api/backups/{id}/download", lambda req: self._backup_download(req.params["id"]))
        r.add("POST", "/api/backups/{id}/confirm", lambda req: json_response(
            self.backups.confirm_backup(
                req.params["id"],
                (req.json().get("evidence") or req.json()),
                auth=req.auth)))
        # Bloque C3 (1.21.0): backup cifrado/programado, restore
        # dry-run, multi-dispositivo y personas desactivadas.
        r.add("POST", "/api/backups/{id}/encrypt",
              lambda req: json_response(self.c3.encrypt_backup(
                  req.params["id"], req.json(), auth=req.auth,
                  ip=req.client_ip)))
        r.add("POST", "/api/backups/{id}/verify-encrypted",
              lambda req: json_response(self.c3.verify_encrypted(
                  req.params["id"], req.json())))
        r.add("GET", "/api/backups/{id}/encrypted/download",
              lambda req: self._encrypted_backup_download(
                  req.params["id"]))
        r.add("POST", "/api/backups/{id}/restore-dry-run",
              lambda req: json_response(self.c3.restore_dry_run(
                  req.params["id"])))
        r.add("GET", "/api/devices/overview",
              lambda req: json_response(self.c3.devices_overview()),
              required_scope="admin")
        r.add("GET", "/api/devices/me/profile",
              lambda req: json_response(self.c3.get_my_profile(req.auth)))
        r.add("PUT", "/api/devices/me/profile",
              lambda req: json_response(self.c3.set_my_profile(
                  req.json(), auth=req.auth)))
        # Personas (1.32.0): opt-in solo local, desactivado por
        # defecto; las rutas legacy delegan en el bloque D con el
        # principal familiar (miembros: la puerta central los corta).
        r.add("GET", "/api/people/status",
              lambda req: json_response(
                  self._require_block_d().people_status(req.principal)))
        r.add("POST", "/api/people/enable",
              lambda req: json_response(
                  self._require_block_d().people_enable(
                      req.principal, req.json(), ip=req.client_ip)))
        r.add("DELETE", "/api/people/data",
              lambda req: json_response(
                  self._require_block_d().people_erase(
                      req.principal, {}, ip=req.client_ip)))
        # Fiabilidad (1.25.0, bloque 4): copia externa guiada,
        # integridad periódica, ensayo de restauración, salud,
        # migración verificada y expansión SD/USB solo-plan.
        # Alias /api y /api/v1, todo autenticado.
        for prefix in ("/api/v1", "/api"):
            r.add("GET", f"{prefix}/reliability",
                  lambda req: json_response(
                      self._require_reliability().status()))
            r.add("PUT", f"{prefix}/reliability/settings",
                  lambda req: json_response(
                      self._require_reliability().set_settings(
                          req.json(), ip=req.client_ip)))
            r.add("POST", f"{prefix}/reliability/external-copy/snooze",
                  lambda req: json_response(
                      self._require_reliability().snooze_external(
                          req.json(), ip=req.client_ip)))
            r.add("POST", f"{prefix}/reliability/integrity/run",
                  lambda req: json_response(
                      self._require_reliability().run_integrity(
                          req.json(), ip=req.client_ip,
                          auth=req.auth)))
            r.add("GET", f"{prefix}/reliability/migration/export",
                  lambda req: json_response(
                      self._require_reliability().migration_export()))
            r.add("POST",
                  f"{prefix}/reliability/migration/import/verify",
                  lambda req: json_response(
                      self._require_reliability()
                      .migration_import_verify(req.json())))
            r.add("GET", f"{prefix}/reliability/expansion",
                  lambda req: json_response(
                      self._require_reliability().expansion_status()))
            r.add("POST", f"{prefix}/reliability/expansion/plan",
                  lambda req: json_response(
                      self._require_reliability().expansion_plan(
                          req.json())))
        r.add("POST", "/api/backups/{id}/restore-rehearsal",
              lambda req: json_response(
                  self._require_reliability().restore_rehearsal(
                      req.params["id"], ip=req.client_ip,
                      auth=req.auth)))
        # Clúster doméstico (1.29.0, fase 4 bloque A). Lectura y
        # sincronización con scope drive; unir nodos, factor de
        # réplica y evacuar/retirar exigen admin (frase maestra).
        # Las rutas peer son públicas en el router pero exigen firma
        # HMAC del clúster dentro del handler (401 si no); join-accept
        # exige el código QR de un solo uso.
        for prefix in ("/api", "/api/v1"):
            r.add("GET", f"{prefix}/cluster",
                  lambda req: json_response(self._require_cluster().status(
                      req.headers.get("Host", ""))))
            r.add("GET", f"{prefix}/cluster/conflicts",
                  lambda req: json_response(
                      {"conflicts": self._require_cluster().conflicts()}))
            r.add("POST", f"{prefix}/cluster/conflicts/resolve",
                  lambda req: json_response(
                      self._require_cluster().resolve_conflict(req.json())))
            r.add("POST", f"{prefix}/cluster/sync-now",
                  lambda req: json_response(
                      self._require_cluster().sync_now()))
            r.add("POST", f"{prefix}/cluster/repair",
                  lambda req: json_response(
                      self._require_cluster().repair_once()))
            r.add("POST", f"{prefix}/cluster/rebalance",
                  lambda req: json_response(
                      self._require_cluster().repair_once()))
            r.add("POST", f"{prefix}/cluster/settings",
                  lambda req: json_response(
                      self._require_cluster().set_settings(req.json())),
                  required_scope="admin")
            r.add("POST", f"{prefix}/cluster/join-code",
                  lambda req: json_response(
                      self._require_cluster().create_join_code(
                          req.headers.get("Host", ""))),
                  required_scope="admin")
            r.add("GET", f"{prefix}/cluster/join-qr.png",
                  lambda req: self._cluster_join_qr(req, "png"),
                  required_scope="admin")
            r.add("GET", f"{prefix}/cluster/join-qr.svg",
                  lambda req: self._cluster_join_qr(req, "svg"),
                  required_scope="admin")
            r.add("POST", f"{prefix}/cluster/nodes/add",
                  lambda req: json_response(
                      self._require_cluster().add_node(
                          req.json(), req.headers.get("Host", ""))),
                  required_scope="admin")
            r.add("POST", f"{prefix}/cluster/nodes/{{id}}/evacuate",
                  lambda req: json_response(
                      self._require_cluster().evacuate_node(
                          req.params["id"])),
                  required_scope="admin")
            r.add("POST", f"{prefix}/cluster/nodes/{{id}}/remove",
                  lambda req: json_response(
                      self._require_cluster().remove_node(
                          req.params["id"])),
                  required_scope="admin")
            r.add("GET", f"{prefix}/cluster/nodes/{{id}}/evacuation",
                  lambda req: json_response(
                      self._require_cluster().evacuation_progress(
                          req.params["id"])))
            # Cómputo distribuido (1.30.0): cola/plan/servicios.
            # Lectura y encolado con scope drive; política y
            # colocación de servicios exigen admin (frase maestra).
            r.add("GET", f"{prefix}/cluster/compute",
                  lambda req: json_response(
                      self._require_compute().status(
                          req.headers.get("Host", ""))))
            r.add("POST", f"{prefix}/cluster/compute/settings",
                  lambda req: json_response(
                      self._require_compute().set_settings(
                          req.json())),
                  required_scope="admin")
            r.add("GET", f"{prefix}/cluster/compute/plan",
                  lambda req: json_response(
                      self._require_compute().plan()))
            r.add("GET", f"{prefix}/cluster/jobs",
                  lambda req: json_response(
                      self._require_compute().jobs(req.query)))
            r.add("POST", f"{prefix}/cluster/jobs",
                  lambda req: json_response(
                      self._require_compute().enqueue(req.json())))
            r.add("POST", f"{prefix}/cluster/jobs/run-once",
                  lambda req: json_response(
                      self._require_compute().run_once(
                          (req.json() or {}).get("max_jobs"))))
            r.add("GET", f"{prefix}/cluster/jobs/{{id}}",
                  lambda req: json_response(
                      {"job": self._require_compute().get_job(
                          req.params["id"])}))
            r.add("POST", f"{prefix}/cluster/jobs/{{id}}/cancel",
                  lambda req: json_response(
                      self._require_compute().cancel_job(
                          req.params["id"])))
            r.add("POST", f"{prefix}/cluster/jobs/{{id}}/retry",
                  lambda req: json_response(
                      self._require_compute().retry_job(
                          req.params["id"])))
            r.add("GET", f"{prefix}/cluster/services",
                  lambda req: json_response(
                      {"services":
                       self._require_compute().services_status()}))
            r.add("POST", f"{prefix}/cluster/services/{{id}}/place",
                  lambda req: json_response(
                      self._require_compute().place_service(
                          req.params["id"], req.json() or {})),
                  required_scope="admin")

        # Familia y permisos (1.31.0, fase 4 bloque C). Lectura y
        # subida acotada para cualquier principal; gestión solo
        # admin (lo exige el servicio). Aceptar invitación es
        # pública con código de un solo uso. La puerta de dispatch
        # deniega las rutas legacy a miembros no-admin.
        for prefix in ("/api", "/api/v1"):
            r.add("GET", f"{prefix}/family",
                  lambda req: json_response(self._require_family()
                      .overview(req.principal, ip=req.client_ip)))
            r.add("GET", f"{prefix}/family/me",
                  lambda req: json_response(self._require_family()
                      .me(req.principal, ip=req.client_ip)))
            r.add("GET", f"{prefix}/family/files",
                  lambda req: json_response(self._require_family()
                      .list_files(req.principal, req.query,
                                  ip=req.client_ip)))
            r.add("GET", f"{prefix}/family/files/{{id}}",
                  lambda req: json_response(self._require_family()
                      .get_file(req.principal, req.params["id"])))
            for _action in ("download", "thumbnail", "preview"):
                r.add("GET",
                      f"{prefix}/family/files/{{id}}/{_action}",
                      lambda req, _action=_action:
                      self._family_binary(req, _action))
            r.add("POST", f"{prefix}/family/upload",
                  self._family_upload)
            r.add("POST", f"{prefix}/family/users",
                  lambda req: json_response(self._require_family()
                      .create_user(req.principal, req.json(),
                                   ip=req.client_ip), 201))
            r.add("PATCH", f"{prefix}/family/users/{{id}}",
                  lambda req: json_response(self._require_family()
                      .update_user(req.principal, req.params["id"],
                                   req.json(), ip=req.client_ip)))
            r.add("POST",
                  f"{prefix}/family/users/{{id}}/revoke-devices",
                  lambda req: json_response(self._require_family()
                      .revoke_user_devices(
                          req.principal, req.params["id"],
                          ip=req.client_ip)))
            r.add("POST", f"{prefix}/family/spaces",
                  lambda req: json_response(self._require_family()
                      .create_space(req.principal, req.json(),
                                    ip=req.client_ip), 201))
            r.add("POST", f"{prefix}/family/spaces/{{id}}/members",
                  lambda req: json_response(self._require_family()
                      .set_space_member(
                          req.principal, req.params["id"], req.json(),
                          ip=req.client_ip)))
            r.add("POST", f"{prefix}/family/permissions",
                  lambda req: json_response(self._require_family()
                      .set_permission(req.principal, req.json(),
                                      ip=req.client_ip)))
            r.add("POST", f"{prefix}/family/shared-album",
                  lambda req: json_response(self._require_family()
                      .shared_album(req.principal, req.json(),
                                    ip=req.client_ip), 201))
            r.add("POST", f"{prefix}/family/invitations",
                  lambda req: json_response(self._require_family()
                      .create_invitation(
                          req.principal, req.json(), ip=req.client_ip,
                          host_hint=req.headers.get("Host", "")), 201))
            r.add("POST", f"{prefix}/family/invitations/{{id}}/revoke",
                  lambda req: json_response(self._require_family()
                      .revoke_invitation(
                          req.principal, req.params["id"],
                          ip=req.client_ip)))
            r.add("GET", f"{prefix}/family/audit",
                  lambda req: json_response(self._require_family()
                      .audit_list(req.principal, req.query)))
            r.add("GET", f"{prefix}/family/remote",
                  lambda req: json_response(
                      {"remote": self._require_family()
                       .remote_status()}))
            r.add("PUT", f"{prefix}/family/remote",
                  lambda req: json_response(self._require_family()
                      .set_remote(req.principal, req.json(),
                                  ip=req.client_ip)))
            r.add("POST", f"{prefix}/family/remote",
                  lambda req: json_response(self._require_family()
                      .set_remote(req.principal, req.json(),
                                  ip=req.client_ip)))

        # Experiencia bloque D (1.32.0): recuerdos/álbumes
        # inteligentes, personas opt-in locales, música, documentos
        # y mapa de nodos. Todo bajo /api/family/* para que la
        # puerta central aplique permisos a miembros no-admin.
        for prefix in ("/api", "/api/v1"):
            base = f"{prefix}/family/experience"
            r.add("GET", base, lambda req: json_response(
                self._require_block_d().overview(
                    req.principal, req.headers.get("Host", ""))))
            r.add("GET", f"{base}/memories",
                  lambda req: json_response(
                      self._require_block_d().memories(
                          req.principal, req.query)))
            r.add("GET", f"{base}/memories/{{key}}/files",
                  lambda req: json_response(
                      self._require_block_d().memory_files(
                          req.principal, req.params["key"],
                          req.query)))
            r.add("POST", f"{base}/memories/preference",
                  lambda req: json_response(
                      self._require_block_d().set_memory_preference(
                          req.principal, req.json(),
                          ip=req.client_ip)))
            r.add("GET", f"{base}/smart-albums",
                  lambda req: json_response(
                      self._require_block_d().list_smart_albums(
                          req.principal)))
            r.add("POST", f"{base}/smart-albums",
                  lambda req: json_response(
                      self._require_block_d().create_smart_album(
                          req.principal, req.json(),
                          ip=req.client_ip), 201))
            r.add("GET", f"{base}/smart-albums/{{id}}",
                  lambda req: json_response(
                      self._require_block_d().get_smart_album(
                          req.principal, req.params["id"],
                          req.query)))
            r.add("PATCH", f"{base}/smart-albums/{{id}}",
                  lambda req: json_response(
                      self._require_block_d().update_smart_album(
                          req.principal, req.params["id"],
                          req.json(), ip=req.client_ip)))
            r.add("DELETE", f"{base}/smart-albums/{{id}}",
                  lambda req: json_response(
                      self._require_block_d().delete_smart_album(
                          req.principal, req.params["id"],
                          ip=req.client_ip)))
            r.add("POST", f"{base}/smart-albums/{{id}}/override",
                  lambda req: json_response(
                      self._require_block_d().smart_album_override(
                          req.principal, req.params["id"],
                          req.json(), ip=req.client_ip)))
            r.add("POST", f"{base}/smart-albums/{{id}}/materialize",
                  lambda req: json_response(
                      self._require_block_d()
                      .materialize_smart_album(
                          req.principal, req.params["id"],
                          req.json(), ip=req.client_ip), 201))
            r.add("GET", f"{base}/people/status",
                  lambda req: json_response(
                      self._require_block_d().people_status(
                          req.principal)))
            r.add("POST", f"{base}/people/enable",
                  lambda req: json_response(
                      self._require_block_d().people_enable(
                          req.principal, req.json(),
                          ip=req.client_ip)))
            r.add("POST", f"{base}/people/disable",
                  lambda req: json_response(
                      self._require_block_d().people_disable(
                          req.principal, ip=req.client_ip)))
            r.add("DELETE", f"{base}/people/data",
                  lambda req: json_response(
                      self._require_block_d().people_erase(
                          req.principal, req.json(),
                          ip=req.client_ip)))
            r.add("POST", f"{base}/people/erase",
                  lambda req: json_response(
                      self._require_block_d().people_erase(
                          req.principal, req.json(),
                          ip=req.client_ip)))
            r.add("GET", f"{base}/people",
                  lambda req: json_response(
                      self._require_block_d().list_people(
                          req.principal)))
            r.add("POST", f"{base}/people",
                  lambda req: json_response(
                      self._require_block_d().create_person(
                          req.principal, req.json(),
                          ip=req.client_ip), 201))
            r.add("GET", f"{base}/people/{{id}}",
                  lambda req: json_response(
                      self._require_block_d().get_person(
                          req.principal, req.params["id"],
                          req.query)))
            r.add("PATCH", f"{base}/people/{{id}}",
                  lambda req: json_response(
                      self._require_block_d().update_person(
                          req.principal, req.params["id"],
                          req.json(), ip=req.client_ip)))
            r.add("DELETE", f"{base}/people/{{id}}",
                  lambda req: json_response(
                      self._require_block_d().delete_person(
                          req.principal, req.params["id"],
                          ip=req.client_ip)))
            r.add("POST", f"{base}/people/{{id}}/files",
                  lambda req: json_response(
                      self._require_block_d().person_tag_file(
                          req.principal, req.params["id"],
                          req.json(), ip=req.client_ip)))
            r.add("POST", f"{base}/people/{{id}}/files/remove",
                  lambda req: json_response(
                      self._require_block_d().person_untag_file(
                          req.principal, req.params["id"],
                          req.json(), ip=req.client_ip)))
            r.add("GET", f"{base}/music",
                  lambda req: json_response(
                      self._require_block_d().music_library(
                          req.principal, req.query)))
            r.add("GET", f"{base}/music/tracks/{{id}}/cover",
                  lambda req: self._music_cover(req))
            r.add("GET", f"{base}/music/playlists",
                  lambda req: json_response(
                      self._require_block_d().list_playlists(
                          req.principal)))
            r.add("POST", f"{base}/music/playlists",
                  lambda req: json_response(
                      self._require_block_d().create_playlist(
                          req.principal, req.json(),
                          ip=req.client_ip), 201))
            r.add("GET", f"{base}/music/playlists/{{id}}",
                  lambda req: json_response(
                      self._require_block_d().get_playlist(
                          req.principal, req.params["id"])))
            r.add("PATCH", f"{base}/music/playlists/{{id}}",
                  lambda req: json_response(
                      self._require_block_d().update_playlist(
                          req.principal, req.params["id"],
                          req.json(), ip=req.client_ip)))
            r.add("DELETE", f"{base}/music/playlists/{{id}}",
                  lambda req: json_response(
                      self._require_block_d().delete_playlist(
                          req.principal, req.params["id"],
                          ip=req.client_ip)))
            r.add("POST", f"{base}/music/playlists/{{id}}/items",
                  lambda req: json_response(
                      self._require_block_d().playlist_add(
                          req.principal, req.params["id"],
                          req.json(), ip=req.client_ip)))
            r.add("POST",
                  f"{base}/music/playlists/{{id}}/items/remove",
                  lambda req: json_response(
                      self._require_block_d().playlist_remove(
                          req.principal, req.params["id"],
                          req.json(), ip=req.client_ip)))
            r.add("GET", f"{base}/music/queue",
                  lambda req: json_response(
                      self._require_block_d().music_queue(
                          req.principal, req.query)))
            r.add("PUT", f"{base}/music/queue",
                  lambda req: json_response(
                      self._require_block_d().set_music_queue(
                          req.principal, req.json(),
                          ip=req.client_ip)))
            r.add("POST", f"{base}/music/played",
                  lambda req: json_response(
                      self._require_block_d().music_played(
                          req.principal, req.json(),
                          ip=req.client_ip)))
            r.add("GET", f"{base}/music/offline-manifest",
                  lambda req: json_response(
                      self._require_block_d()
                      .music_offline_manifest(req.principal,
                                              req.query)))
            r.add("GET", f"{base}/documents",
                  lambda req: json_response(
                      self._require_block_d().documents_library(
                          req.principal, req.query)))
            r.add("GET", f"{base}/documents/{{id}}/preview",
                  lambda req: json_response(
                      self._require_block_d().document_preview(
                          req.principal, req.params["id"])))
            r.add("PUT", f"{base}/documents/{{id}}/content",
                  lambda req: json_response(
                      self._require_block_d().document_edit(
                          req.principal, req.params["id"],
                          req.json(), ip=req.client_ip)))
            r.add("POST", f"{base}/documents/{{id}}/bookmark",
                  lambda req: json_response(
                      self._require_block_d().document_bookmark(
                          req.principal, req.params["id"],
                          req.json(), ip=req.client_ip)))
            r.add("GET", f"{base}/node-map",
                  lambda req: json_response(
                      self._require_block_d().node_map(
                          req.principal,
                          req.headers.get("Host", ""))))
        r.add("POST", "/api/family/invite/accept",
              lambda req: json_response(self._require_family()
                  .accept_invitation(req.json(), ip=req.client_ip),
                  201),
              required_scope=None)
        r.add("POST", "/api/v1/family/invite/accept",
              lambda req: json_response(self._require_family()
                  .accept_invitation(req.json(), ip=req.client_ip),
                  201),
              required_scope=None)
        r.add("POST", "/api/cluster/peer/join-accept",
              lambda req: json_response(
                  self._require_cluster().join_accept(req.json())),
              required_scope=None)
        r.add("POST", "/api/cluster/peer/sync",
              lambda req: json_response(self._require_cluster().peer_sync(
                  self._peer_auth(req), req.json())),
              required_scope=None)
        r.add("POST", "/api/cluster/peer/push",
              lambda req: json_response(self._require_cluster().peer_push(
                  self._peer_auth(req), req.json())),
              required_scope=None)
        r.add("POST", "/api/cluster/peer/repair",
              lambda req: (self._peer_auth(req), json_response(
                  self._require_cluster().peer_repair(req.json())))[1],
              required_scope=None)
        r.add("GET", "/api/cluster/peer/objects/{sha}",
              lambda req: self._cluster_peer_object_get(req),
              required_scope=None)
        r.add("PUT", "/api/cluster/peer/objects/{sha}",
              lambda req: json_response(self._cluster_peer_object_put(req)),
              required_scope=None)
        r.add("GET", "/api/cluster/peer/artifacts/{sha}/{kind}",
              lambda req: self._cluster_peer_artifact_get(req),
              required_scope=None)
        for _action in ("export", "import", "invoke", "start", "stop"):
            r.add("POST",
                  f"/api/cluster/peer/services/{{id}}/{_action}",
                  lambda req, _action=_action: json_response(
                      self._cluster_peer_service(req, _action)),
                  required_scope=None)
        return r



    def _require_block_d(self):
        if self.block_d is None:
            raise NotFoundError("Experiencia no disponible",
                                code="experience_unavailable")
        return self.block_d

    def _music_cover(self, req: Request) -> Response:
        body, mime = self._require_block_d().music_cover(
            req.principal, req.params["id"])
        return Response(body=body, content_type=mime,
                        disposition="inline")

    def _require_family(self):
        if self.family is None:
            raise NotFoundError("Familia no disponible",
                                code="family_unavailable")
        return self.family

    def _family_binary(self, req: Request, action: str) -> Response:
        self._require_family().check_file_access(
            req.principal, req.params["id"], ip=req.client_ip)
        return self._file_binary(req.params["id"], action)

    def _family_upload(self, req: Request) -> Response:
        return json_response(self._require_family().upload(
            req.principal, req.query, req.body,
            content_type=req.headers.get("Content-Type", ""),
            ip=req.client_ip), 201)

    def _require_cluster(self):
        if self.cluster is None:
            raise NotFoundError("Clúster no disponible",
                                code="cluster_unavailable")
        return self.cluster

    def _require_compute(self):
        if self.compute is None:
            raise NotFoundError("Cómputo no disponible",
                                code="compute_unavailable")
        return self.compute

    def _cluster_peer_artifact_get(self, req: Request) -> Response:
        self._peer_auth(req)
        path = self._require_compute().peer_artifact_path(
            req.params["sha"], req.params["kind"])
        return Response(file_path=path, content_type="video/mp4",
                        download_name=path.name)

    def _cluster_peer_service(self, req: Request, action: str) -> dict:
        self._peer_auth(req)
        compute = self._require_compute()
        sid = req.params["id"]
        if action == "export":
            return compute.peer_service_export(sid)
        if action == "import":
            return compute.peer_service_import(sid, req.json() or {})
        if action == "invoke":
            return compute.peer_service_invoke(sid, req.json() or {})
        return compute.peer_service_action(sid, action)

    def _peer_auth(self, req: Request) -> str:
        body_hash = hashlib.sha256(req.body or b"").hexdigest()
        return self._require_cluster().verify_peer(
            req.headers, req.method, req.path, body_hash)

    def _cluster_join_qr(self, req: Request, kind: str) -> Response:
        from ..qr import render_png, render_svg
        join = self._require_cluster().create_join_code(
            req.headers.get("Host", ""))
        headers = {"X-Join-Expires-At": str(join["expires_at"]),
                   "X-Node-Id": join["node_id"]}
        if kind == "svg":
            return Response(body=render_svg(join["qr_text"]),
                            content_type="image/svg+xml", headers=headers)
        return Response(body=render_png(join["qr_text"]),
                        content_type="image/png", headers=headers)

    def _cluster_peer_object_get(self, req: Request) -> Response:
        self._peer_auth(req)
        path = self._require_cluster().peer_object_path(req.params["sha"])
        return Response(file_path=path,
                        content_type="application/octet-stream",
                        download_name=req.params["sha"])

    def _cluster_peer_object_put(self, req: Request) -> dict:
        # Firma ya verificada al leer el cuerpo en streaming.
        if not req.peer_node_id or req.stream_path is None:
            from ..errors import UnauthorizedError
            raise UnauthorizedError("Nodo de clúster no autorizado",
                                    code="cluster_unauthorized")
        return self._require_cluster().receive_object(
            req.params["sha"], req.stream_path, req.stream_sha256,
            req.stream_size)

    def _require_reliability(self):
        if self.reliability is None:
            raise NotFoundError("Fiabilidad no disponible",
                                code="reliability_unavailable")
        return self.reliability

    def _timeline_index(self, req: Request) -> Response:
        """Índice timeline con ETag fuerte (1.28.0).

        El ETag es el SHA-256 del cuerpo exacto: si el cliente
        revalida con If-None-Match y el índice (con esos filtros) no
        cambió, 304 sin cuerpo. Cache-Control private,no-cache en
        vez del no-store general de /api/: permite guardar y
        revalidar en el propio cliente, nunca en cachés compartidas
        (la respuesta exige Bearer y lleva conteos del catálogo)."""
        payload = self.files.timeline_index(req.query)
        body = json.dumps(payload, ensure_ascii=False).encode()
        etag = '"' + hashlib.sha256(body).hexdigest() + '"'
        headers = {"ETag": etag,
                   "Cache-Control": "private, no-cache"}
        if _if_none_match_matches(req.headers.get("If-None-Match"), etag):
            return Response(status=304, body=b"", headers=headers)
        return Response(status=200, body=body, headers=headers)


    def _guest_download(self, req: Request) -> Response:
        path, mime, name = self.c2.guest_file_binary(
            req.headers, req.params["id"], ip=req.client_ip)
        return Response(file_path=path, content_type=mime,
                        download_name=name)

    def _guest_upload(self, req: Request) -> Response:
        return json_response(self.c2.guest_upload(
            req.headers, req.query, req.body,
            content_type=req.headers.get("Content-Type", ""),
            ip=req.client_ip), 201)

    def _version_download(self, req: Request) -> Response:
        path, mime, download_name = self.versions.version_binary(
            req.params["id"], req.params["version_id"])
        return Response(file_path=path, content_type=mime,
                        download_name=download_name)

    def _share_page(self, req: Request) -> Response:
        import time as _time
        token = req.params["token"]
        try:
            target = self.shares.public_info(token, ip=req.client_ip)
        except RateLimitedError:
            raise
        except DriveError as exc:
            if exc.status != 404:
                raise
            return Response(
                status=404, body=render_share_unavailable(
                    locale=self._locale(req)).encode(),
                content_type="text/html; charset=utf-8")
        return Response(
            body=render_share_page(
                target, token, now=int(_time.time()),
                locale=self._locale(req)).encode(),
            content_type="text/html; charset=utf-8")

    def _share_download(self, req: Request) -> Response:
        target = self.shares.claim_download(
            req.params["token"], ip=req.client_ip,
            head_only=req.head_only,
            range_header=req.headers.get("Range"))
        if target.kind == "file":
            return Response(file_path=target.file_path,
                            content_type=target.mime,
                            download_name=target.download_name)
        return Response(
            stream=stream_zip(target.entries),
            content_type="application/zip",
            download_name=target.download_name)

    def _create_upload(self, req: Request) -> Response:
        payload, status = self.uploads.create_upload(
            req.json(), auth=req.auth)
        return json_response(payload, status)

    def _complete_upload(self, req: Request) -> Response:
        payload, status = self.uploads.complete_upload(
            req.params["id"], auth=req.auth)
        if self.compute is not None and isinstance(payload, dict):
            file_row = payload.get("file") or {}
            self.compute.enqueue_for_file(file_row)
        return json_response(payload, status)

    def _append_chunk(self, req: Request) -> Response:
        try:
            offset = int(req.headers.get("Upload-Offset", "-1"))
        except ValueError:
            raise ValidationError("Upload-Offset no válido")
        return json_response(self.uploads.append_chunk(req.params["id"], offset, req.body))

    def _cleanup_uploads(self, req: Request) -> Response:
        payload = req.json()
        max_age = int(payload.get("max_age_seconds", 7 * 24 * 3600))
        return json_response(self.uploads.cleanup_orphans(max_age))

    def _file_binary(self, file_id: str, action: str) -> Response:
        path, mime, download_name = self.files.file_binary(file_id, action)
        if path.is_file():
            return Response(file_path=path, content_type=mime,
                            download_name=download_name)
        # Clúster (1.29.0): el catálogo es de todos, el objeto puede
        # vivir en otro nodo; se trae verificado y queda reparado.
        if self.cluster is not None:
            row = self.files.get_file(file_id, include_trashed=False)
            ensured = self.cluster.ensure_object(row["sha256"],
                                                 int(row["size"]))
            if ensured is not None:
                if action == "download":
                    return Response(file_path=ensured, content_type=mime,
                                    download_name=download_name)
                try:
                    self.stats.storage.process_derivatives(file_id)
                except Exception:
                    pass
                path2, mime2, name2 = self.files.file_binary(file_id, action)
                if path2.is_file():
                    return Response(file_path=path2, content_type=mime2,
                                    download_name=name2)
                if row["mime"].startswith("image/"):
                    return Response(file_path=ensured,
                                    content_type=row["mime"])
        raise NotFoundError("Archivo no encontrado",
                            code="object_not_present")

    def _file_transcoded(self, req: Request) -> Response:
        compute = self._require_compute()
        row = self.files.get_file(req.params["id"],
                                  include_trashed=False)
        path = compute.ensure_artifact(row["sha256"], "video-720p")
        if path is None:
            raise NotFoundError(
                "Sin transcodificado 720p: encola un trabajo "
                "transcode en el clúster",
                code="transcoded_not_available")
        return Response(file_path=path, content_type="video/mp4",
                        download_name=f"{row['name']}-720p.mp4")

    def _file_motion(self, req: Request) -> Response:
        download = parse_bool(req.first("download"), False)
        if download == "all":
            raise ValidationError("download no válido",
                                  code="invalid_download")
        path, offset, length, filename, disposition = \
            self.files.motion_binary(req.params["id"],
                                     download=bool(download))
        return Response(file_path=path, content_type="video/mp4",
                        download_name=filename, file_offset=offset,
                        file_length=length, disposition=disposition)

    def _put_derivative(self, req: Request, kind: str) -> Response:
        if self.derivatives is None:
            raise NotFoundError("Derivados del cliente no disponibles",
                                code="derivatives_unavailable")
        payload = self.derivatives.put_derivative(
            req.params["id"], kind, req.body,
            req.headers.get("Content-Type"),
            req.headers.get("X-Derivative-Sha256"),
        )
        return json_response(payload)

    def _app_update_download(self) -> Response:
        path, filename = self.updates.download()
        return Response(file_path=path, content_type="application/vnd.android.package-archive",
                        download_name=filename)

    def _encrypted_backup_download(self, backup_id: str) -> Response:
        path, backup = self.c3.download_encrypted(backup_id)
        return Response(
            file_path=path, content_type="application/octet-stream",
            download_name=backup["encrypted_filename"],
            headers={
                "X-Backup-Id": backup["id"],
                "X-Backup-SHA256": backup["encrypted_sha256"] or "",
                "X-Backup-Size": str(backup["encrypted_size"] or ""),
                "X-Backup-Format": "RDBK1",
            },
        )

    def _backup_download(self, backup_id: str) -> Response:
        path, backup = self.backups.download_backup(backup_id)
        return Response(
            file_path=path, content_type="application/gzip",
            download_name=backup["filename"],
            headers={
                "X-Backup-Id": backup["id"],
                "X-Backup-SHA256": backup["sha256"],
                "X-Backup-Size": str(backup["size"]),
            },
        )

    # -- plataforma portable / runtime (1.18.0) -----------------------
    def _require_runtime(self):
        if self.runtime is None:
            raise NotFoundError("Runtime de servicios no disponible",
                                code="runtime_unavailable")
        return self.runtime

    def platform_payload(self) -> dict:
        if self.platform_info is None:
            raise NotFoundError("Plataforma no disponible",
                                code="platform_unavailable")
        info = self.platform_info
        return {
            "server_version": __version__,
            "server_id": self.config.server_id,
            "adapter": info["capabilities"].adapter,
            "profile": info["profile_obj"].as_dict(),
            "profile_source": info["profile_source"],
            "capabilities": info["capabilities"].as_dict(),
            "recommended_quota_bytes": info["recommended_quota_bytes"],
            "configured_quota_bytes": self.config.quota_bytes,
            "contracts": info["contracts"],
            "budgets_note": "RAM/CPU/batería orientativos: sin root no "
                            "hay cgroups duros en Android/Termux",
        }

    def compatibility_payload(self) -> dict:
        if self.platform_info is None:
            raise NotFoundError("Plataforma no disponible",
                                code="platform_unavailable")
        return self.platform_info["compatibility"]

    def _locale(self, req: Request) -> str:
        return resolve_locale(
            lang=req.first("lang"),
            accept_language=req.headers.get("Accept-Language", ""))

    def _require_experience(self):
        if self.experience is None:
            raise NotFoundError("Experiencia no disponible",
                                code="experience_unavailable")
        return self.experience

    def experience_home(self, req: Request) -> dict:
        return self._require_experience().home(self._locale(req))

    def experience_search(self, req: Request) -> dict:
        return self._require_experience().global_search(
            req.query, self._locale(req))

    def pairing_payload(self, req: Request) -> dict:
        from ..portable import pairing_payload as build_pairing
        host = req.headers.get("Host", "") or f"127.0.0.1:{self.config.port}"
        profile = (self.platform_info["profile_obj"].name
                   if self.platform_info else "auto")
        return build_pairing(server_id=self.config.server_id,
                             base_url=f"http://{host}",
                             version=__version__, profile=profile)

    def setup_payload(self, req: Request) -> dict:
        """Asistente servidor: hardware/perfil/batería/red/recuperación."""
        from ..portable import detect_capabilities, setup_report
        if self.platform_info is None:
            raise NotFoundError("Plataforma no disponible",
                                code="platform_unavailable")
        # Capacidades frescas (batería/espacio cambian); perfil el
        # ya elegido al arrancar para no contradecir al runtime.
        caps = detect_capabilities(self.config.data_dir)
        report = setup_report(
            caps, self.platform_info["profile_obj"],
            version=__version__, port=self.config.port,
            data_dir=str(self.config.data_dir))
        report["pairing"] = self.pairing_payload(req)
        return report

    def services_catalog(self) -> dict:
        return self._require_runtime().catalog()

    def service_describe(self, sid: str) -> dict:
        try:
            return self._require_runtime().describe(sid)
        except KeyError:
            raise NotFoundError("Servicio no encontrado",
                                code="service_not_found")

    def service_action(self, sid: str, action: str, req=None) -> dict:
        runtime = self._require_runtime()
        body = {}
        if req is not None and req.body:
            try:
                body = req.json() or {}
            except Exception:
                body = {}
        try:
            if action == "start":
                return runtime.start(sid)
            if action == "stop":
                return runtime.stop(sid)
            if action == "restart":
                return runtime.restart(sid)
            if action == "rotate":
                return runtime.rotate_token(sid)
            if action == "install":
                return runtime.install(
                    sid, permissions=body.get("permissions"))
            if action == "uninstall":
                # delete_data solo si viene explícito a true.
                return runtime.uninstall(
                    sid, delete_data=body.get("delete_data") is True)
            if action == "update":
                return runtime.update(sid)
            if action == "enable":
                return runtime.set_enabled(sid, True)
            if action == "disable":
                return runtime.set_enabled(sid, False)
        except KeyError:
            raise NotFoundError("Servicio no encontrado",
                                code="service_not_found")
        except RuntimeError as exc:
            raise ValidationError(str(exc), code="service_action_failed")
        raise ValidationError("Acción no válida")

    def service_permissions(self, sid: str, req) -> dict:
        body = req.json() or {}
        try:
            return self._require_runtime().set_permissions(
                sid, granted=body.get("granted_permissions"),
                allowed_devices=body.get("allowed_devices"))
        except KeyError:
            raise NotFoundError("Servicio no encontrado",
                                code="service_not_found")

    def service_logs(self, sid: str, req) -> dict:
        try:
            lines = int(req.first("lines") or 80)
        except (TypeError, ValueError):
            lines = 80
        try:
            return self._require_runtime().logs(sid, lines)
        except KeyError:
            raise NotFoundError("Servicio no encontrado",
                                code="service_not_found")

    def _service_proxy_root(self, req: Request) -> Response:
        req.params["path"] = ""
        return self._service_proxy(req)

    def _service_proxy(self, req: Request) -> Response:
        runtime = self._require_runtime()
        sid = req.params["id"]
        path = req.params.get("path", "")
        # Query acotada y sin credenciales: el token del cliente no
        # viaja al servicio; el supervisor pone el suyo.
        query = "&".join(
            f"{k}={v[0]}" for k, v in req.query.items()
            if k.lower() not in ("token", "authorization", "secret"))
        full = path + (f"?{query}" if query else "")
        try:
            auth = req.auth
            if self.compute is not None:
                routed = self.compute.invoke_service(
                    sid, full, req.method, req.body,
                    req.headers.get("Content-Type", ""),
                    device_id=getattr(auth, "device_id", None),
                    is_admin=bool(auth and auth.has("admin")))
                if routed is not None:
                    status, body, content_type = routed
                    return Response(status=status, body=body,
                                    content_type=content_type)
            status, body, content_type = runtime.invoke(
                sid, full, req.method, req.body,
                req.headers.get("Content-Type", ""),
                device_id=getattr(auth, "device_id", None),
                is_admin=bool(auth and auth.has("admin")))
        except PermissionError as exc:
            raise ForbiddenError(str(exc),
                                 code="service_device_forbidden")
        except KeyError:
            raise NotFoundError("Servicio no encontrado",
                                code="service_not_found")
        except (RuntimeError, ValueError) as exc:
            raise ValidationError(str(exc), code="service_invoke_failed")
        return Response(status=status, body=body,
                        content_type=content_type)

    def diagnostics(self) -> dict:
        with self.db.connect() as conn:
            row = conn.execute(
                """SELECT
                     SUM(CASE WHEN deleted_at IS NULL THEN 1 ELSE 0 END)
                       AS live_files,
                     SUM(CASE WHEN deleted_at IS NOT NULL THEN 1 ELSE 0 END)
                       AS trashed_files
                   FROM files""").fetchone()
            folders = conn.execute(
                "SELECT COUNT(*) c FROM folders WHERE deleted_at IS NULL"
            ).fetchone()["c"]
            albums = conn.execute(
                "SELECT COUNT(*) c FROM albums").fetchone()["c"]
            schema = conn.execute(
                "SELECT MAX(version) v FROM schema_migrations"
            ).fetchone()["v"]
            motion_files = motion_pending = 0
            if "is_motion" in {r[1] for r in conn.execute(
                    "PRAGMA table_info(files)")}:
                motion_files = conn.execute(
                    "SELECT COUNT(*) c FROM files WHERE "
                    "deleted_at IS NULL AND is_motion=1"
                ).fetchone()["c"]
                motion_pending = conn.execute(
                    "SELECT COUNT(DISTINCT sha256) c FROM files "
                    "WHERE is_motion IS NULL").fetchone()["c"]
        # Pipeline de subida (1.17.0): cola de derivados, hash
        # incremental, caché de cuota y keep-alive. Sin secretos,
        # IP, query ni ids: solo conteos y duraciones.
        pipeline = {
            "http_keep_alive": True,
            "derivatives": self.stats.storage.derivative_queue_stats(),
        }
        try:
            pipeline.update(self.uploads.pipeline_stats())
        except Exception:
            pass
        # Panel de salud (1.19.0, C1): espacio/cuota/BD/WAL, batería
        # si el sistema la expone (si no, null honesto), análisis y
        # presupuestos. Sin rutas físicas ni secretos.
        health = {}
        try:
            disk = self.stats.storage.disk_usage()
            db_path = self.config.db_path
            wal_path = Path(str(db_path) + "-wal")
            health = {
                "disk_total_bytes": disk.total,
                "disk_free_bytes": disk.free,
                "quota_bytes": self.config.quota_bytes,
                "backup_threshold_bytes":
                    self.config.backup_threshold_bytes,
                "db_bytes": (db_path.stat().st_size
                             if db_path.is_file() else 0),
                "wal_bytes": (wal_path.stat().st_size
                              if wal_path.is_file() else 0),
                "battery": _battery_status(),
                "pillow_available": self.stats.storage.pillow_available,
            }
        except Exception:
            health = {"battery": None}
        analysis_status = None
        if self.analysis is not None:
            try:
                analysis_status = self.analysis.status()
            except Exception:
                analysis_status = None
        return {
            "server_version": __version__,
            "schema_version": schema,
            "catalog": {
                "live_files": row["live_files"] or 0,
                "trashed_files": row["trashed_files"] or 0,
                "folders": folders,
                "albums": albums,
                "motion_files": motion_files,
                "motion_pending_objects": motion_pending,
            },
            "metrics": self.metrics.snapshot(),
            "pipeline": pipeline,
            "health": health,
            "analysis": analysis_status,
            "platform": {
                "profile": (self.platform_info["profile_obj"].name
                            if self.platform_info else None),
                "adapter": (self.platform_info["capabilities"].adapter
                            if self.platform_info else None),
                "api_version": "v1",
            },
            "reliability": self._reliability_summary(),
            "services": ([{"id": item["id"], "status": item["status"]}
                          for item in self.runtime.catalog()["services"]]
                         if self.runtime else []),
        }

    def _reliability_summary(self) -> dict:
        if self.reliability is None:
            return {"available": False}
        try:
            status = self.reliability.status(run_due_sample=False)
            return {
                "available": True,
                "first_copy_pending":
                    status["external_copy"]["first_copy_pending"],
                "last_confirmed_at":
                    status["external_copy"]["last_confirmed_at"],
                "integrity_due": status["integrity"]["due"],
                "integrity_last_status": (
                    status["integrity"]["last_run"]["status"]
                    if status["integrity"]["last_run"] else None),
                "alerts": [a["code"] for a in status["alerts"]],
            }
        except Exception:
            return {"available": True, "error": "summary_failed"}

    def dispatch(self, request: Request) -> Response:
        route, params = self.router.match(request.method, request.path)
        if route is not None and route.required_scope is None:
            request.params = {k: unquote(v) for k, v in params.items()}
            return route.handler(request)
        # Unknown routes also require auth first: only / and /health are
        # public, so an unauthenticated probe learns nothing (401, not
        # 404). Admin routes get the stricter rate-limit bucket.
        required = route.required_scope if route is not None else "drive"
        context = self.auth.authenticate(
            request.headers, ip=request.client_ip,
            admin=(required == "admin"),
        )
        request.auth = context
        if route is not None and not context.has(required):
            self.auth.record_scope_denial(context, ip=request.client_ip)
            raise ForbiddenError(
                "La credencial no tiene el alcance necesario",
                code="insufficient_scope", required_scope=required,
            )
        # Familia (1.31.0): principal y puerta central. Un miembro
        # no-admin no puede usar las rutas legacy de biblioteca
        # completa; un usuario deshabilitado pierde acceso ya.
        if self.family is not None:
            request.principal = self.family.resolve_principal(context)
            self.family.authorize_request(
                request.principal, request.method, request.path)
        # Auth + scope passed: clear the failure counters.
        self.auth.record_success(ip=request.client_ip,
                                 admin=(required == "admin"))
        if route is None:
            raise NotFoundError("Ruta no encontrada", code="not_found")
        request.params = {k: unquote(v) for k, v in params.items()}
        # Concurrencia adaptativa por perfil (1.18.0): cola acotada en
        # vez de hilos sin límite en un móvil antiguo. Público (/,
        # /health, /s/) no pasa por aquí y nunca se bloquea.
        if not self._request_semaphore.acquire(timeout=5):
            from ..errors import ServiceUnavailableError
            raise ServiceUnavailableError(
                "Servidor saturado; reintenta en unos segundos",
                code="server_busy")
        try:
            return route.handler(request)
        finally:
            self._request_semaphore.release()


def make_handler(app: DriveApplication):
    class Handler(BaseHTTPRequestHandler):
        # No version banner: /health already reports it to clients that
        # need it, and the Server header is free fingerprinting.
        server_version = "NestStore"
        sys_version = ""
        # HTTP/1.1 keep-alive (1.17.0): hash/init/PATCH/complete y
        # archivos consecutivos reutilizan conexión con el pool
        # OkHttp del cliente. Toda respuesta lleva Content-Length
        # salvo el ZIP en streaming, que cierra explícitamente.
        protocol_version = "HTTP/1.1"
        # Idle keep-alive acotado: un hilo por conexión no debe
        # quedarse colgado para siempre en el servidor.
        timeout = 120

        def log_message(self, fmt, *args):
            # Request lines can carry ?token=... from old clients; the
            # Authorization header is never logged by BaseHTTPRequestHandler
            # and redact_log strips anything credential-shaped regardless.
            try:
                message = fmt % args
            except Exception:
                message = str(fmt)
            print(f"{self.address_string()} - {redact_log(message)}", flush=True)

        def _read_body(self) -> bytes:
            # Upload chunks have their own limit; JSON bodies are far
            # smaller. The 4 MiB floor lets an oversize preview
            # derivative (limit 2 MiB) reach the service and fail
            # with its precise 413 instead of this generic one.
            limit = max(app.config.max_chunk_bytes, 4 * 1024 * 1024)
            # Invitado LAN (C2): subida simple acotada a 50 MiB.
            if getattr(self, "_request_path", "") == "/api/guest/upload":
                limit = 50 * 1024 * 1024
            # Familia (1.31.0): subida simple acotada a 200 MiB.
            if getattr(self, "_request_path", "") in (
                    "/api/family/upload", "/api/v1/family/upload"):
                limit = 200 * 1024 * 1024
            # Clúster (1.29.0): digest/entradas de catálogo entre
            # nodos; acotado a 64 MiB (catálogos domésticos).
            if getattr(self, "_request_path", "") in (
                    "/api/cluster/peer/sync", "/api/cluster/peer/push"):
                limit = 64 * 1024 * 1024
            transfer = (self.headers.get("Transfer-Encoding") or "")
            if "chunked" in transfer.lower():
                return self._read_chunked(limit)
            try:
                length = int(self.headers.get("Content-Length", "0") or 0)
            except ValueError:
                raise ValidationError("Content-Length no válido")
            if length < 0 or length > limit:
                # Cuerpo no consumido: la conexión no puede
                # reutilizarse sin desincronizar el siguiente request.
                self.close_connection = True
                raise PayloadTooLargeError("Cuerpo demasiado grande")
            return self.rfile.read(length) if length else b""

        def _read_chunked(self, limit: int) -> bytes:
            body = bytearray()
            while True:
                size_line = self.rfile.readline(8192).strip()
                try:
                    size = int(size_line.split(b";", 1)[0], 16)
                except ValueError:
                    self.close_connection = True
                    raise ValidationError("Chunked no válido")
                if size == 0:
                    # Trailers hasta línea vacía.
                    while True:
                        trailer = self.rfile.readline(8192)
                        if trailer in (b"\r\n", b"\n", b""):
                            break
                    return bytes(body)
                if len(body) + size > limit:
                    self.close_connection = True
                    raise PayloadTooLargeError("Cuerpo demasiado grande")
                chunk = self.rfile.read(size)
                if len(chunk) != size:
                    self.close_connection = True
                    raise ValidationError("Chunked truncado")
                body += chunk
                self.rfile.read(2)  # CRLF tras cada chunk

        def _read_cluster_object(self, path: str):
            # Verifica la firma HMAC (sobre el SHA del camino) ANTES
            # de aceptar bytes y guarda en streaming hasheando: un
            # objeto de GB no pasa por RAM en un móvil antiguo.
            import hashlib as _hashlib
            import uuid as _uuid
            sha = path.rsplit("/", 1)[-1]
            if len(sha) != 64 or any(
                    c not in "0123456789abcdef" for c in sha):
                raise ValidationError("SHA-256 no válido",
                                      code="invalid_sha256")
            if app.cluster is None:
                raise NotFoundError("Clúster no disponible",
                                    code="cluster_unavailable")
            peer_node_id = app.cluster.verify_peer(
                self.headers, "PUT", path, sha)
            try:
                length = int(self.headers.get("Content-Length", "0") or 0)
            except ValueError:
                raise ValidationError("Content-Length no válido")
            if length < 0 or length > app.config.quota_bytes:
                self.close_connection = True
                raise PayloadTooLargeError("Objeto demasiado grande")
            tmp_dir = app.config.uploads_dir
            tmp_dir.mkdir(parents=True, exist_ok=True)
            tmp = tmp_dir / f".cluster-{_uuid.uuid4().hex}.tmp"
            digest = _hashlib.sha256()
            remaining = length
            try:
                with tmp.open("wb") as handle:
                    while remaining > 0:
                        chunk = self.rfile.read(min(1024 * 1024, remaining))
                        if not chunk:
                            raise ValidationError("Objeto truncado")
                        digest.update(chunk)
                        handle.write(chunk)
                        remaining -= len(chunk)
                    handle.flush()
                    import os as _os
                    _os.fsync(handle.fileno())
            except Exception:
                tmp.unlink(missing_ok=True)
                self.close_connection = True
                raise
            return tmp, digest.hexdigest(), length, peer_node_id

        def _handle(self, method: str) -> None:
            parsed = urlparse(self.path)
            self._request_path = parsed.path
            self._head_only = method == "HEAD"
            self._headers_sent = False
            _started = _time.monotonic()
            _status = 500
            _sent = 0
            _received = 0
            try:
                stream_info = None
                if method == "PUT" and parsed.path.startswith(
                        "/api/cluster/peer/objects/"):
                    stream_info = self._read_cluster_object(parsed.path)
                    body = b""
                    _received = stream_info[2]
                else:
                    body = self._read_body() if method in {"POST", "PATCH", "PUT", "DELETE"} else b""
                    _received = len(body)
                if method in {"POST", "PATCH", "PUT"} and self.headers.get("Content-Type", "").startswith("application/json"):
                    json_limit = 64 * 1024 * 1024 if parsed.path in (
                        "/api/cluster/peer/sync",
                        "/api/cluster/peer/push") else 1024 * 1024
                    if len(body) > json_limit:
                        raise PayloadTooLargeError("JSON demasiado grande")
                # HEAD is dispatched as GET (auth included) with the body
                # suppressed at send time.
                request = Request(
                    "GET" if method == "HEAD" else method,
                    parsed.path, parse_qs(parsed.query), self.headers, {}, body,
                    client_ip=self.client_address[0] if self.client_address else "",
                    head_only=self._head_only,
                )
                if stream_info is not None:
                    (request.stream_path, request.stream_sha256,
                     request.stream_size,
                     request.peer_node_id) = stream_info
                response = app.dispatch(request)
                if app.cluster is not None and method == "POST" and \
                        parsed.path.endswith("/complete") and \
                        parsed.path.startswith("/api/uploads/"):
                    app.cluster.schedule_repair()
                _status = response.status
                _sent = self._send(response) or 0
            except DriveError as exc:
                _status = exc.status
                _locale = resolve_locale(
                    accept_language=self.headers.get(
                        "Accept-Language", ""))
                _sent = self._send_json(
                    {"error": exc.message, **exc.extra,
                     "error_localized": localized_error(
                         exc.status, exc.extra.get("code"), _locale),
                     "locale": _locale},
                    exc.status, headers=exc.headers) or 0
            except (BrokenPipeError, ConnectionResetError):
                pass
            except Exception as exc:
                # Details go to the (redacted) server log only; clients
                # get a generic 500 that cannot leak paths or secrets.
                self.log_message("error interno: %r", exc)
                if not self._headers_sent:
                    _sent = self._send_json(
                        {"error": "Error interno",
                         "code": "internal_error"},
                        HTTPStatus.INTERNAL_SERVER_ERROR) or 0
            finally:
                # Métricas locales: plantilla de ruta sin query ni
                # token (route_template), nunca IP ni credenciales.
                try:
                    app.metrics.record(
                        method, getattr(self, "_request_path", "/"),
                        int(_status),
                        (_time.monotonic() - _started) * 1000.0, _sent,
                        request_bytes=_received)
                except Exception:
                    pass

        def _send_security_headers(self, content_type: str = "",
                                   overrides=None) -> None:
            # Una cabecera explícita de la respuesta gana sobre la
            # de seguridad por defecto (p. ej. Cache-Control
            # private,no-cache del índice timeline 1.28.0 frente al
            # no-store general de /api/): sin duplicados en el wire.
            overridden = {name.lower() for name in (overrides or {})}
            for name, value in security_headers(
                    getattr(self, "_request_path", "/"), content_type).items():
                if name.lower() not in overridden:
                    self.send_header(name, value)

        def _send(self, response: Response) -> None:
            head_only = getattr(self, "_head_only", False)
            if response.file_path is not None:
                path = response.file_path
                if not path.exists() or not path.is_file():
                    raise NotFoundError("Archivo no encontrado")
                physical_size = path.stat().st_size
                # Slice (motion): el tamaño visible es el del MP4
                # embebido; un slice fuera del objeto es 404.
                slice_offset = max(0, int(response.file_offset or 0))
                if response.file_length is None:
                    size = physical_size - slice_offset
                else:
                    size = int(response.file_length)
                if slice_offset < 0 or size < 0 or \
                        slice_offset + size > physical_size:
                    raise NotFoundError("Archivo no encontrado")
                try:
                    byte_range = parse_range(
                        None if head_only else self.headers.get("Range"), size)
                except ValueError:
                    self.send_response(HTTPStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                    self._send_security_headers(response.content_type)
                    self.send_header("Content-Range", f"bytes */{size}")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    self._headers_sent = True
                    return 0
                start, end = byte_range if byte_range else (0, size - 1)
                length = max(0, end - start + 1) if size else 0
                self.send_response(
                    HTTPStatus.PARTIAL_CONTENT if byte_range else response.status
                )
                self._send_security_headers(response.content_type,
                                            response.headers)
                self.send_header("Content-Type", response.content_type)
                self.send_header("Content-Length", str(length))
                self.send_header("Accept-Ranges", "bytes")
                if byte_range:
                    self.send_header(
                        "Content-Range", f"bytes {start}-{end}/{size}"
                    )
                if response.download_name:
                    disposition = response.disposition \
                        if response.disposition in ("attachment",
                                                    "inline") \
                        else "attachment"
                    self.send_header(
                        "Content-Disposition",
                        f"{disposition}; filename*=UTF-8''{quote(response.download_name)}",
                    )
                for name, value in response.headers.items():
                    self.send_header(name, value)
                self.end_headers()
                self._headers_sent = True
                if head_only:
                    return 0
                sent = 0
                with path.open("rb") as handle:
                    handle.seek(slice_offset + start)
                    remaining = length
                    while remaining > 0:
                        # 256 KiB por conexión: streaming con memoria
                        # acotada aunque haya descargas en paralelo.
                        chunk = handle.read(min(256 * 1024, remaining))
                        if not chunk:
                            break
                        self.wfile.write(chunk)
                        sent += len(chunk)
                        remaining -= len(chunk)
                return sent
            if response.stream is not None:
                self.send_response(response.status)
                self._send_security_headers(response.content_type,
                                            response.headers)
                self.send_header("Content-Type", response.content_type)
                if response.download_name:
                    self.send_header(
                        "Content-Disposition",
                        f"attachment; filename*=UTF-8''{quote(response.download_name)}",
                    )
                for name, value in response.headers.items():
                    self.send_header(name, value)
                # Sin Content-Length (ZIP en streaming): cierre al final.
                self.send_header("Connection", "close")
                self.end_headers()
                self._headers_sent = True
                self.close_connection = True
                if head_only:
                    return 0
                sent = 0
                for chunk in response.stream:
                    if chunk:
                        self.wfile.write(chunk)
                        sent += len(chunk)
                return sent
            body = response.body
            if body is None:
                body = json.dumps(response.payload or {}, ensure_ascii=False).encode()
            self.send_response(response.status)
            self._send_security_headers(response.content_type,
                                        response.headers)
            self.send_header("Content-Type", response.content_type)
            self.send_header("Content-Length", str(len(body)))
            for name, value in response.headers.items():
                self.send_header(name, value)
            self.end_headers()
            self._headers_sent = True
            if not head_only:
                self.wfile.write(body)
                return len(body)
            return 0

        def _send_json(self, payload: dict, status: int, headers=None):
            if getattr(self, "_headers_sent", False):
                return 0
            try:
                return self._send(Response(status=status, payload=payload,
                                           headers=headers or {})) or 0
            except (BrokenPipeError, ConnectionResetError):
                return 0

        def do_GET(self): self._handle("GET")
        def do_POST(self): self._handle("POST")
        def do_PATCH(self): self._handle("PATCH")
        def do_DELETE(self): self._handle("DELETE")
        def do_PUT(self): self._handle("PUT")
        def do_HEAD(self): self._handle("HEAD")
        def do_OPTIONS(self): self._handle("OPTIONS")

    return Handler
