from __future__ import annotations

import os
import secrets
import uuid
from dataclasses import dataclass, field


def _labels_command_from_env() -> list:
    import json as _json
    raw = os.environ.get("DRIVE_LABELS_CMD", "").strip()
    if not raw:
        return []
    try:
        parsed = _json.loads(raw)
    except Exception:
        return []
    if isinstance(parsed, list) and parsed and all(
            isinstance(part, str) and part for part in parsed):
        return parsed
    return []
from pathlib import Path


@dataclass
class Config:
    root: Path
    data_dir: Path
    host: str = "127.0.0.1"
    port: int = 8080
    quota_bytes: int = 40 * 1024**3
    backup_threshold_bytes: int = 20 * 1024**3
    max_chunk_bytes: int = 8 * 1024**2
    discovery_udp_port: int = 45847
    # Auth rate limiting (in-memory, per source IP). Generous for normal
    # drive use; admin/pair routes get the stricter bucket. A successful
    # authentication clears the counters. Blocks escalate by doubling,
    # capped at auth_block_max_seconds.
    auth_max_failures: int = 20
    admin_max_failures: int = 10
    auth_window_seconds: int = 300
    auth_block_base_seconds: int = 60
    auth_block_max_seconds: int = 3600
    # devices.last_used_at is written at most this often per device.
    device_last_used_throttle_seconds: int = 60
    # Compartir temporal LAN (1.12.0): rate limit de tokens inválidos
    # y límites del ZIP en streaming (sin ZIP64: total <= 2 GiB).
    share_max_failures: int = 30
    share_window_seconds: int = 300
    share_block_base_seconds: int = 60
    share_block_max_seconds: int = 3600
    share_max_zip_files: int = 1000
    share_max_zip_bytes: int = 2 * 1024**3
    share_max_downloads: int = 100
    token: str = field(default="", repr=False)
    server_id: str = ""
    # Plataforma portable (1.18.0): perfil auto|low|medium|high y
    # runtime de servicios. La config declarativa (platform.json en
    # data_dir, sin secretos) da los valores; el entorno manda encima.
    profile: str = "auto"
    services_enabled: bool = True
    service_idle_stop_seconds: int | None = None
    discovery_mdns: bool = True
    discovery_udp: bool = True
    effective_profile: str = ""  # resuelto al componer la app
    # Clúster doméstico (1.29.0): sincronización/reparación en
    # segundo plano acotada; 0 = solo manual (tests). Nombre de
    # nodo visible opcional; por defecto se deriva del server_id.
    cluster_sync_seconds: int = 60
    cluster_node_name: str = ""
    cluster_repair_max_objects: int = 32
    cluster_repair_max_bytes: int = 512 * 1024**2
    # Cómputo distribuido (1.30.0): worker de la cola del clúster.
    # 0 = solo manual (tests). Red declarada para la política
    # wifi_only: wifi|ethernet|metered|unknown (LAN doméstica =
    # unknown se trata como no medida, nunca se finge Wi-Fi).
    compute_poll_seconds: int = 5
    compute_lease_seconds: int = 180
    compute_network_type: str = "unknown"
    # Comando externo opcional de etiquetado (objetos): argv JSON
    # en DRIVE_LABELS_CMD; recibe la ruta de la imagen y emite JSON
    # [{"label": "...", "confidence": 0.9}]. Sin comando no hay
    # capacidad labels en el servidor (la APK sigue con ML Kit).
    labels_command: list = field(default_factory=list)

    @property
    def objects_dir(self) -> Path: return self.data_dir / "objects"
    @property
    def derivatives_dir(self) -> Path: return self.data_dir / "derivatives"
    @property
    def client_derivatives_dir(self) -> Path: return self.derivatives_dir / "client"
    @property
    def uploads_dir(self) -> Path: return self.data_dir / "uploads"
    @property
    def backups_dir(self) -> Path: return self.data_dir / "backups"
    @property
    def updates_dir(self) -> Path:
        configured = os.environ.get("DRIVE_UPDATES_DIR")
        return Path(configured).expanduser().resolve() if configured else self.data_dir / "updates"
    @property
    def db_path(self) -> Path: return self.data_dir / "catalog.sqlite3"
    @property
    def token_path(self) -> Path: return self.data_dir / "token.txt"
    @property
    def server_id_path(self) -> Path: return self.data_dir / "server-id.txt"
    @property
    def cluster_key_path(self) -> Path: return self.data_dir / "cluster-key.txt"
    @property
    def platform_config_path(self) -> Path: return self.data_dir / "platform.json"
    @property
    def services_dir(self) -> Path: return self.data_dir / "services"

    @classmethod
    def from_env(cls, root: Path | None = None) -> "Config":
        root = (root or Path(__file__).resolve().parent.parent).resolve()
        data_dir = Path(os.environ.get("DRIVE_DATA_DIR", root / "data")).expanduser().resolve()
        # Declarativa primero (si existe y es válida); entorno encima.
        declarative = {}
        try:
            from .portable import load_declarative
            declarative = load_declarative(data_dir / "platform.json")
        except Exception:
            declarative = {}
        svc = declarative.get("services") or {}
        disc = declarative.get("discovery") or {}
        return cls(
            root=root,
            data_dir=data_dir,
            host=os.environ.get("DRIVE_HOST", "127.0.0.1"),
            port=int(os.environ.get("DRIVE_PORT", "8080")),
            quota_bytes=int(os.environ.get("DRIVE_QUOTA_BYTES", str(40 * 1024**3))),
            backup_threshold_bytes=int(os.environ.get("DRIVE_BACKUP_THRESHOLD_BYTES", str(20 * 1024**3))),
            max_chunk_bytes=int(os.environ.get("DRIVE_MAX_CHUNK_BYTES", str(8 * 1024**2))),
            discovery_udp_port=int(os.environ.get("DRIVE_DISCOVERY_UDP_PORT", "45847")),
            auth_max_failures=int(os.environ.get("DRIVE_AUTH_MAX_FAILURES", "20")),
            admin_max_failures=int(os.environ.get("DRIVE_ADMIN_MAX_FAILURES", "10")),
            auth_window_seconds=int(os.environ.get("DRIVE_AUTH_WINDOW_SECONDS", "300")),
            auth_block_base_seconds=int(os.environ.get("DRIVE_AUTH_BLOCK_BASE_SECONDS", "60")),
            auth_block_max_seconds=int(os.environ.get("DRIVE_AUTH_BLOCK_MAX_SECONDS", "3600")),
            share_max_failures=int(os.environ.get("DRIVE_SHARE_MAX_FAILURES", "30")),
            share_max_zip_files=int(os.environ.get("DRIVE_SHARE_MAX_ZIP_FILES", "1000")),
            share_max_zip_bytes=int(os.environ.get("DRIVE_SHARE_MAX_ZIP_BYTES", str(2 * 1024**3))),
            token=os.environ.get("DRIVE_TOKEN", ""),
            profile=os.environ.get(
                "DRIVE_PROFILE", declarative.get("profile", "auto")),
            services_enabled=os.environ.get(
                "DRIVE_SERVICES_ENABLED",
                "1" if svc.get("enabled", True) else "0") not in ("0", "false", "no"),
            service_idle_stop_seconds=(
                int(os.environ["DRIVE_SERVICE_IDLE_SECONDS"])
                if os.environ.get("DRIVE_SERVICE_IDLE_SECONDS")
                else svc.get("idle_stop_seconds")),
            discovery_mdns=bool(disc.get("mdns", True)),
            discovery_udp=bool(disc.get("udp_broadcast", True)),
            cluster_sync_seconds=int(os.environ.get(
                "DRIVE_CLUSTER_SYNC_SECONDS", "60")),
            cluster_node_name=os.environ.get("DRIVE_NODE_NAME", ""),
            compute_poll_seconds=int(os.environ.get(
                "DRIVE_COMPUTE_POLL_SECONDS", "5")),
            compute_lease_seconds=int(os.environ.get(
                "DRIVE_COMPUTE_LEASE_SECONDS", "180")),
            compute_network_type=os.environ.get(
                "DRIVE_NETWORK_TYPE", "unknown"),
            labels_command=_labels_command_from_env(),
        )

    def ensure_layout(self) -> None:
        for directory in (self.data_dir, self.objects_dir, self.derivatives_dir,
                          self.client_derivatives_dir, self.uploads_dir, self.backups_dir,
                          self.updates_dir, self.services_dir):
            directory.mkdir(parents=True, exist_ok=True)
        if not self.server_id:
            if self.server_id_path.exists():
                self.server_id = self.server_id_path.read_text(encoding="utf-8").strip()
            if not self.server_id:
                self.server_id = str(uuid.uuid4())
                self.server_id_path.write_text(self.server_id + "\n", encoding="utf-8")
        if not self.token:
            if self.token_path.exists():
                self.token = self.token_path.read_text(encoding="utf-8").strip()
            if not self.token:
                self.token = secrets.token_urlsafe(32)
                self.token_path.write_text(self.token + "\n", encoding="utf-8")
                try:
                    self.token_path.chmod(0o600)
                except OSError:
                    pass
