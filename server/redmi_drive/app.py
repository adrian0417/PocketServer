from __future__ import annotations

import os
import signal
import socket
import time
from http.server import ThreadingHTTPServer
from pathlib import Path

from .auth import Authenticator
from .config import Config
from .db import Database
from .discovery import DiscoveryService
from .http.handlers import DriveApplication, make_handler
from .repositories import (ActivityRepository, AlbumRepository,
                           AnnotationRepository, AuditRepository,
                           BackupRepository, DeviceRepository,
                           FileRepository, FolderRepository,
                           ShareRepository, UploadRepository,
                           VersionRepository)
from .services import (ActivityService, AlbumService, AnalysisService,
                       AnnotationService, AppUpdateService,
                       BackupService, C2Service, C3Service, CleanupService, DerivativeService,
                       DeviceService, FileService, FolderService,
                       HomeService, ReliabilityService, SearchService, ShareService,
                       ExperienceService, MotionService, StatsService, ClusterService,
                       ComputeService, FamilyService, BlockDService,
                       TakenAtService, UploadService, VersionService)
from .portable import (api_contracts, choose_profile,
                       compatibility_report, detect_capabilities,
                       recommended_quota)
from .runtime import ServiceRuntime
from .storage import Storage


def build_app(config: Config, clock=time.time) -> DriveApplication:
    """Compose the app. ``clock`` is injectable so auth rate limiting
    and device timestamps are testable without sleeping."""
    config.ensure_layout()
    db = Database(config)
    db.migrate()
    storage = Storage(config, db)
    audit_repo = AuditRepository(db)
    activity_repo = ActivityRepository(db)
    share_repo = ShareRepository(db)
    folders = FolderService(db, FolderRepository(db),
                            audit=audit_repo, shares=share_repo,
                            activity=activity_repo)
    album_repo = AlbumRepository(db)
    files = FileService(db, FileRepository(db), folders, storage,
                        audit=audit_repo, albums=album_repo,
                        shares=share_repo, activity=activity_repo)
    albums = AlbumService(db, album_repo, FileRepository(db),
                          audit=audit_repo, shares=share_repo,
                          activity=activity_repo)
    shares = ShareService(config, db, share_repo, audit=audit_repo,
                          clock=clock, activity=activity_repo)
    versions = VersionService(db, FileRepository(db),
                              VersionRepository(db), storage,
                              activity=activity_repo)
    annotations = AnnotationService(db, AnnotationRepository(db),
                                    FileRepository(db), album_repo,
                                    activity=activity_repo)
    cleanup = CleanupService(db, activity=activity_repo,
                             shares=share_repo)
    analysis = AnalysisService(db, activity=activity_repo,
                               shares=share_repo)
    uploads = UploadService(
        config, db, UploadRepository(db), FileRepository(db), files,
        folders, storage, activity=activity_repo, versions=versions
    )
    c2 = C2Service(db, uploads=uploads, audit=audit_repo,
                   activity=activity_repo, clock=clock)
    backups_svc = BackupService(config, db, BackupRepository(db), storage)
    c3 = C3Service(config, db, backups=backups_svc, audit=audit_repo,
                   clock=clock)
    search = SearchService(db)
    activity = ActivityService(db, activity_repo)
    home = HomeService(db, folders, album_repo)
    taken_at = TakenAtService(db, FileRepository(db), audit=audit_repo)
    backups = backups_svc
    derivatives = DerivativeService(db, FileRepository(db), storage)
    device_repo = DeviceRepository(db)
    devices = DeviceService(db, device_repo, audit_repo, clock=clock)
    auth = Authenticator(config, db, device_repo, audit_repo, clock=clock)
    stats = StatsService(config, db, storage)
    reliability = ReliabilityService(config, db, storage, stats=stats,
                                     audit=audit_repo, clock=clock)
    updates = AppUpdateService(config)
    discovery = DiscoveryService(config, stats)
    # Plataforma portable (1.18.0): capacidades -> perfil -> runtime.
    capabilities = detect_capabilities(config.data_dir)
    profile = choose_profile(capabilities, config.profile)
    config.effective_profile = profile.name
    platform_info = {
        "capabilities": capabilities,
        "profile_obj": profile,
        "profile_source": ("config" if config.profile in
                           ("low", "medium", "high") else "auto"),
        "recommended_quota_bytes": recommended_quota(profile, capabilities),
        "contracts": api_contracts(),
        "compatibility": compatibility_report(capabilities, profile),
    }
    experience = ExperienceService(search=search, home=home,
                                   data_dir=config.data_dir)
    # Fotos en movimiento (1.27.0): backfill de objetos legacy en
    # segundo plano, acotado e idempotente; no bloquea el arranque.
    motion = MotionService(db)
    motion.start_async()
    # Clúster doméstico (1.29.0): identidad de un nodo si no existe;
    # tras completar una subida se programa reparación acotada.
    cluster = ClusterService(config, db, storage, clock=clock)
    stats.cluster = cluster
    runtime = ServiceRuntime(
        root=config.root, data_dir=config.data_dir, profile=profile,
        drive_port=config.port, enabled=config.services_enabled,
        idle_stop_seconds=config.service_idle_stop_seconds,
        adapter=capabilities.adapter,
        index_provider=service_index_provider(db, stats))
    experience.runtime = runtime
    # Cómputo distribuido (1.30.0): cola del clúster + servicios en
    # cualquier nodo. Se inyecta en el clúster para gossip/sync.
    compute = ComputeService(config, db, storage, cluster,
                             analysis=analysis, runtime=runtime,
                             clock=clock)
    cluster.compute = compute
    family = FamilyService(config, db, uploads=uploads,
                           audit=audit_repo, clock=clock)
    # Experiencia bloque D (1.32.0): recuerdos/álbumes inteligentes,
    # personas opt-in locales, música, documentos y mapa de nodos.
    block_d = BlockDService(config, db, family=family,
                            storage=storage, versions=versions,
                            cluster=cluster, clock=clock)
    return DriveApplication(
        config=config, db=db, auth=auth, files=files, folders=folders,
        albums=albums, uploads=uploads, backups=backups,
        derivatives=derivatives, devices=devices, stats=stats,
        discovery=discovery, updates=updates, taken_at=taken_at,
        shares=shares, search=search, activity=activity, home=home,
        versions=versions, annotations=annotations, cleanup=cleanup,
        analysis=analysis, c2=c2, c3=c3,
        platform_info=platform_info, runtime=runtime,
        reliability=reliability, experience=experience,
        motion=motion, cluster=cluster, compute=compute, family=family,
        block_d=block_d,
    )


def service_index_provider(db, stats):
    """Snapshot acotado y de solo lectura para el catálogo de
    servicios (musica/documentos/copias). El supervisor lo escribe en
    el directorio del servicio solo si el permiso está concedido; el
    proceso del servicio nunca abre la BD del Drive."""
    doc_mimes = ("application/pdf", "text/plain", "text/markdown",
                 "application/msword",
                 "application/vnd.openxmlformats-officedocument."
                 "wordprocessingml.document",
                 "application/vnd.ms-excel",
                 "application/vnd.openxmlformats-officedocument."
                 "spreadsheetml.sheet",
                 "application/vnd.ms-powerpoint",
                 "application/vnd.openxmlformats-officedocument."
                 "presentationml.presentation")

    def items(where, params):
        with db.connect() as conn:
            rows = conn.execute(
                "SELECT id, name, mime, size, created_at FROM files "
                f"WHERE deleted_at IS NULL AND ({where}) "
                "ORDER BY name COLLATE NOCASE LIMIT 2000",
                params).fetchall()
        return {"items": [dict(row) for row in rows]}

    def provider(sid):
        if sid == "musica":
            return items("mime LIKE 'audio/%'", ())
        if sid == "documentos":
            marks = ",".join("?" * len(doc_mimes))
            return items(f"mime IN ({marks}) OR mime LIKE 'text/%'",
                         doc_mimes)
        if sid == "copias":
            current = stats.stats()
            keys = ("files", "physical_bytes", "unbacked_bytes",
                    "backup_threshold_bytes", "backup_recommended",
                    "last_confirmed_backup_at", "disk_free_bytes")
            return {"backup": {k: current.get(k) for k in keys}}
        return {}

    return provider


class DriveHTTPServer(ThreadingHTTPServer):
    # Hilos daemon: un keep-alive ocioso no bloquea el apagado.
    daemon_threads = True
    # Ráfagas de 2 subidas + galería sin rechazar conexiones.
    request_queue_size = 64
    allow_reuse_address = True

    def get_request(self):
        request, address = super().get_request()
        # TCP_NODELAY: respuestas cortas de offset/complete sin
        # esperar al temporizador de Nagle en LAN.
        try:
            request.setsockopt(
                socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass
        return request, address


def create_server(config: Config, clock=time.time) -> ThreadingHTTPServer:
    app = build_app(config, clock=clock)
    server = DriveHTTPServer((config.host, config.port), make_handler(app))
    # Puerto real (tests con 0, descubrimiento y URL de nodo).
    config.port = server.server_address[1]
    server.drive_app = app  # type: ignore[attr-defined]
    return server


def main() -> None:
    root = Path(__file__).resolve().parent.parent
    config = Config.from_env(root)
    server = create_server(config)
    app = server.drive_app  # type: ignore[attr-defined]
    app.discovery.start()
    if app.cluster is not None:
        app.cluster.start_background()
    if getattr(app, "compute", None) is not None:
        app.compute.start_background()
    if app.runtime is not None:
        app.runtime.start_monitor()
    print(f"NestStore Drive escuchando en http://{config.host}:{config.port}", flush=True)
    print(f"Datos: {config.data_dir}", flush=True)
    print(f"Frase maestra: {config.token_path if not os.environ.get('DRIVE_TOKEN') else 'desde DRIVE_TOKEN'}", flush=True)
    def _stop(signum, frame):
        # Parar también los servicios hijos: sin esto, matar el Drive
        # dejaba el ejemplo huérfano ocupando su puerto loopback.
        if app.runtime is not None:
            app.runtime.shutdown()
        raise KeyboardInterrupt
    signal.signal(signal.SIGTERM, _stop)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        if app.runtime is not None:
            app.runtime.shutdown()


if __name__ == "__main__":
    main()
