from __future__ import annotations

import sqlite3
import uuid
from contextlib import contextmanager
from pathlib import Path

from .config import Config
from .validation import now_ts, safe_folder_path

SCHEMA_VERSION = 19

BASE_SCHEMA = """
CREATE TABLE IF NOT EXISTS files (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    folder TEXT NOT NULL DEFAULT '',
    mime TEXT NOT NULL,
    size INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    object_path TEXT NOT NULL,
    thumb_path TEXT,
    preview_path TEXT,
    status TEXT NOT NULL DEFAULT 'stored',
    derivative_error TEXT,
    created_at INTEGER NOT NULL,
    backup_ready_at INTEGER,
    backed_up_at INTEGER,
    deleted_at INTEGER
);
CREATE TABLE IF NOT EXISTS uploads (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    folder TEXT NOT NULL DEFAULT '',
    mime TEXT NOT NULL,
    expected_size INTEGER NOT NULL,
    expected_sha256 TEXT,
    offset INTEGER NOT NULL DEFAULT 0,
    temp_path TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'uploading',
    file_id TEXT,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS backups (
    id TEXT PRIMARY KEY,
    filename TEXT NOT NULL UNIQUE,
    package_path TEXT NOT NULL,
    package_sha256 TEXT NOT NULL,
    size INTEGER NOT NULL,
    file_count INTEGER NOT NULL,
    created_at INTEGER NOT NULL,
    confirmed_at INTEGER
);
CREATE TABLE IF NOT EXISTS backup_items (
    backup_id TEXT NOT NULL,
    file_id TEXT NOT NULL,
    PRIMARY KEY (backup_id, file_id),
    FOREIGN KEY (backup_id) REFERENCES backups(id),
    FOREIGN KEY (file_id) REFERENCES files(id)
);
CREATE TABLE IF NOT EXISTS schema_migrations (
    version INTEGER PRIMARY KEY,
    applied_at INTEGER NOT NULL
);
"""

FOLDERS_SCHEMA = """
CREATE TABLE IF NOT EXISTS folders (
    id TEXT PRIMARY KEY,
    parent_id TEXT REFERENCES folders(id),
    name TEXT NOT NULL,
    path TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    deleted_at INTEGER
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_folders_parent_name_live
    ON folders(COALESCE(parent_id,''), lower(name)) WHERE deleted_at IS NULL;
CREATE UNIQUE INDEX IF NOT EXISTS idx_folders_path_live
    ON folders(lower(path)) WHERE deleted_at IS NULL;
CREATE INDEX IF NOT EXISTS idx_folders_parent ON folders(parent_id, deleted_at);
"""

# Schema v3: per-device tokens + minimal audit trail.
# devices.token_hash is the SHA-256 hex of the FULL device token
# (rd1.<device_id>.<secret>); the clear token is shown once at pairing
# and never stored. Neither table is exported in backup packages and
# restore drops them if an old/foreign package carries them, so a
# revoked device can never be resurrected by a restore.
DEVICES_SCHEMA = """
CREATE TABLE IF NOT EXISTS devices (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    token_hash TEXT NOT NULL UNIQUE,
    scopes TEXT NOT NULL DEFAULT 'drive',
    created_at INTEGER NOT NULL,
    last_used_at INTEGER,
    revoked_at INTEGER
);
CREATE INDEX IF NOT EXISTS idx_devices_created ON devices(created_at, id);
CREATE TABLE IF NOT EXISTS audit_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    event TEXT NOT NULL,
    device_id TEXT,
    ip TEXT,
    detail TEXT,
    created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_audit_created ON audit_log(created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_audit_device ON audit_log(device_id, created_at DESC);
"""

# Schema v4: álbumes (colecciones lógicas, nunca mueven ni borran
# archivos) + taken_at en files/uploads para la timeline por fecha de
# captura. Las FK llevan ON DELETE CASCADE, pero la purga borra las
# relaciones explícitamente: un snapshot restaurado puede no traer FKs.
ALBUMS_SCHEMA = """
CREATE TABLE IF NOT EXISTS albums (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    template TEXT NOT NULL DEFAULT 'minimal',
    description TEXT NOT NULL DEFAULT '',
    accent TEXT NOT NULL DEFAULT 'default',
    cover_mode TEXT NOT NULL DEFAULT 'auto',
    chosen_cover_file_id TEXT,
    sort_order TEXT NOT NULL DEFAULT 'reverse_chronological'
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_albums_name_ci ON albums(lower(name));
CREATE TABLE IF NOT EXISTS album_files (
    album_id TEXT NOT NULL REFERENCES albums(id) ON DELETE CASCADE,
    file_id TEXT NOT NULL REFERENCES files(id) ON DELETE CASCADE,
    added_at INTEGER NOT NULL,
    position INTEGER,
    PRIMARY KEY (album_id, file_id)
);
CREATE INDEX IF NOT EXISTS idx_album_files_file ON album_files(file_id, album_id);
"""


# Schema v6: enlaces temporales LAN (1.12.0). Solo el SHA-256 del
# token; objetivo polimórfico sin FK (la invalidación al borrar es
# explícita y la resolución exige objetivo vivo). La tabla nunca viaja
# en backups: ningún enlace activo resucita al restaurar.
SHARES_SCHEMA = """
CREATE TABLE IF NOT EXISTS shares (
    id TEXT PRIMARY KEY,
    token_hash TEXT NOT NULL UNIQUE,
    target_type TEXT NOT NULL,
    target_id TEXT NOT NULL,
    target_name TEXT NOT NULL,
    created_by_device_id TEXT,
    created_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,
    max_downloads INTEGER,
    download_count INTEGER NOT NULL DEFAULT 0,
    revoked_at INTEGER,
    last_download_at INTEGER
);
CREATE INDEX IF NOT EXISTS idx_shares_created ON shares(created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_shares_target ON shares(target_type, target_id, revoked_at);
"""


# Schema v8 (1.14.0): actividad de usuario estructurada (separada de
# la auditoría de seguridad; sin secretos/tokens, no viaja en backups)
# + metadatos de detalle en files (dimensiones/duración/códec, nulos
# si se desconocen; la ubicación EXIF nunca se almacena).
ACTIVITY_SCHEMA = """
CREATE TABLE IF NOT EXISTS activity_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    event TEXT NOT NULL,
    target_type TEXT,
    target_id TEXT,
    target_name TEXT,
    item_count INTEGER,
    device_id TEXT,
    created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_activity_created
    ON activity_log(created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_activity_event
    ON activity_log(event, created_at DESC, id DESC);
"""

# Schema v9 (1.15.0, Más Drive 3B): versiones append-only (la fila
# files sigue siendo el contenido actual para clientes viejos),
# etiquetas/comentarios polimórficos archivo/álbum. Todo viaja en el
# snapshot de backup; actividad/dispositivos/enlaces siguen fuera.
MORE_B_SCHEMA = """
CREATE TABLE IF NOT EXISTS file_versions (
    id TEXT PRIMARY KEY,
    file_id TEXT NOT NULL REFERENCES files(id) ON DELETE CASCADE,
    version_no INTEGER NOT NULL,
    name TEXT NOT NULL,
    mime TEXT NOT NULL,
    size INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    object_path TEXT NOT NULL,
    thumb_path TEXT,
    preview_path TEXT,
    device_id TEXT,
    source TEXT NOT NULL DEFAULT 'upload',
    created_at INTEGER NOT NULL,
    UNIQUE(file_id, version_no)
);
CREATE INDEX IF NOT EXISTS idx_versions_file
    ON file_versions(file_id, version_no DESC);
CREATE INDEX IF NOT EXISTS idx_versions_sha ON file_versions(sha256);
CREATE TABLE IF NOT EXISTS tags (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    created_at INTEGER NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_tags_name_ci ON tags(lower(name));
CREATE TABLE IF NOT EXISTS taggings (
    tag_id TEXT NOT NULL REFERENCES tags(id) ON DELETE CASCADE,
    target_type TEXT NOT NULL,
    target_id TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    PRIMARY KEY (tag_id, target_type, target_id)
);
CREATE INDEX IF NOT EXISTS idx_taggings_target
    ON taggings(target_type, target_id, tag_id);
CREATE TABLE IF NOT EXISTS comments (
    id TEXT PRIMARY KEY,
    target_type TEXT NOT NULL,
    target_id TEXT NOT NULL,
    body TEXT NOT NULL,
    device_id TEXT,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_comments_target
    ON comments(target_type, target_id, created_at DESC, id DESC);
"""

# Schema v11 (1.19.0, bloque C1): análisis derivado local.
# Resultados claveados por (sha256, kind, algo_version): reejecutar
# no duplica y subir versión de algoritmo invalida solo ese derivado.
# phash guarda el dHash64 con signo (SQLite INTEGER); body guarda el
# texto OCR normalizado (kind=ocr). auto_labels son SUGERENCIAS
# editables (suggested/accepted/rejected), separadas de las etiquetas
# manuales (tags/taggings) y nunca mezcladas. Todo viaja en el
# snapshot de backup (son derivados del contenido, sin secretos);
# la tabla FTS5 es un índice reconstruible desde analysis_results.
ANALYSIS_SCHEMA = """
CREATE TABLE IF NOT EXISTS analysis_results (
    sha256 TEXT NOT NULL,
    kind TEXT NOT NULL,
    algo_version TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'done',
    phash INTEGER,
    body TEXT,
    error TEXT,
    attempts INTEGER NOT NULL DEFAULT 0,
    device_id TEXT,
    updated_at INTEGER NOT NULL,
    PRIMARY KEY (sha256, kind, algo_version)
);
CREATE INDEX IF NOT EXISTS idx_analysis_kind_status
    ON analysis_results(kind, algo_version, status, sha256);
CREATE TABLE IF NOT EXISTS auto_labels (
    sha256 TEXT NOT NULL,
    label TEXT NOT NULL,
    confidence REAL NOT NULL DEFAULT 0,
    source TEXT NOT NULL DEFAULT 'mlkit-label-v1',
    status TEXT NOT NULL DEFAULT 'suggested',
    updated_at INTEGER NOT NULL,
    PRIMARY KEY (sha256, label, source)
);
CREATE INDEX IF NOT EXISTS idx_auto_labels_label
    ON auto_labels(label, status, sha256);
CREATE INDEX IF NOT EXISTS idx_auto_labels_sha
    ON auto_labels(sha256, status, confidence DESC);
"""


# Schema v12 (1.20.0, bloque C2): lugares opt-in (precisión reducida,
# NUNCA en backups/compartidos), recetas de edición no destructiva,
# pins de sync selectiva por dispositivo e invitados LAN hasheados
# (tampoco en backups: un invitado revocado no resucita al restaurar).
C2_SCHEMA = """
CREATE TABLE IF NOT EXISTS location_settings (
    id INTEGER PRIMARY KEY CHECK(id=1),
    enabled INTEGER NOT NULL DEFAULT 0,
    updated_at INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS file_locations (
    file_id TEXT PRIMARY KEY REFERENCES files(id) ON DELETE CASCADE,
    lat REAL NOT NULL,
    lon REAL NOT NULL,
    source TEXT NOT NULL DEFAULT 'exif_opt_in',
    updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_locations_lat_lon
    ON file_locations(lat, lon);
CREATE TABLE IF NOT EXISTS edit_recipes (
    id TEXT PRIMARY KEY,
    file_id TEXT NOT NULL REFERENCES files(id) ON DELETE CASCADE,
    recipe_json TEXT NOT NULL,
    mode TEXT NOT NULL DEFAULT 'version',
    device_id TEXT,
    created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_recipes_file
    ON edit_recipes(file_id, created_at DESC);
CREATE TABLE IF NOT EXISTS sync_pins (
    device_key TEXT NOT NULL,
    target_type TEXT NOT NULL,
    target_id TEXT NOT NULL,
    quota_bytes INTEGER NOT NULL,
    wifi_only INTEGER NOT NULL DEFAULT 1,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    PRIMARY KEY(device_key, target_type, target_id)
);
CREATE TABLE IF NOT EXISTS guests (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    token_hash TEXT NOT NULL UNIQUE,
    target_type TEXT NOT NULL,
    target_id TEXT NOT NULL,
    permission TEXT NOT NULL DEFAULT 'view',
    created_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,
    revoked_at INTEGER,
    last_used_at INTEGER
);
CREATE INDEX IF NOT EXISTS idx_guests_created
    ON guests(created_at DESC, id DESC);
"""

# Schema v13 (1.21.0, bloque C3): backup cifrado/programado,
# perfiles multi-dispositivo y personas (solo ajustes, desactivado).
# - backups.encrypted_*: paquete .rdbk junto al .tar.gz; la frase de
#   backup NUNCA se guarda (ni hash: no hay verificador que atacar
#   offline más allá del propio paquete).
# - backup_schedule: programación opcional; crear el paquete en el
#   Redmi NO es copia externa hasta descargarlo y confirmar.
# - device_profiles: filtros/álbum destino por dispositivo (JSON
#   acotado validado en servicio); files.device_id = origen.
# - people_settings: personas/caras SOLO arquitectura opt-in
#   desactivada; no hay tablas de plantillas biométricas.
# Nada de esto viaja en backups (scrub en BackupService).
C3_SCHEMA = """
CREATE TABLE IF NOT EXISTS backup_schedule (
    id INTEGER PRIMARY KEY CHECK(id=1),
    enabled INTEGER NOT NULL DEFAULT 0,
    interval_days INTEGER NOT NULL DEFAULT 7,
    reminder_after_days INTEGER NOT NULL DEFAULT 3,
    next_due_at INTEGER,
    last_created_at INTEGER,
    updated_at INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS device_profiles (
    device_id TEXT PRIMARY KEY,
    filter_summary_json TEXT NOT NULL DEFAULT '{}',
    target_album_id TEXT,
    target_folder TEXT NOT NULL DEFAULT '',
    updated_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS people_settings (
    id INTEGER PRIMARY KEY CHECK(id=1),
    enabled INTEGER NOT NULL DEFAULT 0,
    updated_at INTEGER NOT NULL DEFAULT 0
);
"""

# Schema v14 (1.25.0, bloque 4 fase 3): fiabilidad.
# - reliability_settings: programación ligera de integridad,
#   recordatorio de copia externa aplazable y cuota de expansión
#   SOLO planificada (no se aplica en caliente ni mueve datos).
# - integrity_runs: historial de comprobaciones (diagnóstico, nunca
#   borra/repara).
# - backups.confirm_evidence_*: evidencia de la copia externa
#   (tipo/SHA-256/tamaño/etiqueta de destino sin rutas ni secretos).
# Nada de esto viaja en backups (scrub en BackupService).
RELIABILITY_SCHEMA = """
CREATE TABLE IF NOT EXISTS reliability_settings (
    id INTEGER PRIMARY KEY CHECK(id=1),
    integrity_interval_days INTEGER NOT NULL DEFAULT 7,
    integrity_sample_objects INTEGER NOT NULL DEFAULT 64,
    external_reminder_days INTEGER NOT NULL DEFAULT 3,
    external_snooze_until INTEGER,
    health_alerts_enabled INTEGER NOT NULL DEFAULT 1,
    expansion_planned_quota_bytes INTEGER,
    next_integrity_due_at INTEGER,
    integrity_cursor TEXT NOT NULL DEFAULT '',
    updated_at INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS integrity_runs (
    id TEXT PRIMARY KEY,
    mode TEXT NOT NULL,
    status TEXT NOT NULL,
    started_at INTEGER NOT NULL,
    finished_at INTEGER NOT NULL,
    checked_objects INTEGER NOT NULL DEFAULT 0,
    checked_bytes INTEGER NOT NULL DEFAULT 0,
    missing_count INTEGER NOT NULL DEFAULT 0,
    corrupt_count INTEGER NOT NULL DEFAULT 0,
    detail_json TEXT NOT NULL DEFAULT '{}'
);
CREATE INDEX IF NOT EXISTS idx_integrity_runs_finished
    ON integrity_runs(finished_at DESC);
"""

# Schema v16 (1.29.0, fase 4 bloque A): clúster doméstico.
# - cluster_state: identidad de clúster/nodo local, factor de
#   réplica 1/2/3. La clave del clúster NO va en la BD: vive en
#   data_dir/cluster-key.txt (0600, como token.txt) y nunca viaja
#   en backups ni en respuestas API (solo nodo->nodo al unirse).
# - cluster_nodes: pares conocidos con salud/capacidad/batería/
#   temperatura declaradas en cada sincronización; removed_at =
#   evacuado y retirado (sus bytes no se borran desde aquí).
# - cluster_catalog: CRDT ligero de metadatos (vector por entidad);
#   el payload materializa en files/folders/albums/devices.
# - cluster_conflicts: versiones concurrentes visibles/resolubles.
# - cluster_replicas: inventario conocido de objetos por nodo.
# - cluster_join_codes: código QR de un solo uso, solo su SHA-256.
# Nada de esto viaja en backups (scrub en BackupService): restaurar
# un nodo no resucita pares ni claves de otro clúster.
CLUSTER_SCHEMA = """
CREATE TABLE IF NOT EXISTS cluster_state (
    id INTEGER PRIMARY KEY CHECK(id=1),
    cluster_id TEXT NOT NULL,
    cluster_name TEXT NOT NULL DEFAULT 'Casa',
    node_id TEXT NOT NULL,
    node_name TEXT NOT NULL DEFAULT '',
    role TEXT NOT NULL DEFAULT 'founder',
    replica_factor INTEGER NOT NULL DEFAULT 1,
    joined_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS cluster_nodes (
    node_id TEXT PRIMARY KEY,
    name TEXT NOT NULL DEFAULT '',
    base_url TEXT NOT NULL DEFAULT '',
    role TEXT NOT NULL DEFAULT 'member',
    version TEXT NOT NULL DEFAULT '',
    profile TEXT NOT NULL DEFAULT '',
    free_bytes INTEGER,
    total_bytes INTEGER,
    quota_bytes INTEGER,
    objects_bytes INTEGER,
    files_count INTEGER,
    battery_percent INTEGER,
    battery_charging INTEGER,
    temperature_c REAL,
    load_score REAL,
    reliability REAL NOT NULL DEFAULT 1.0,
    sync_ok INTEGER NOT NULL DEFAULT 0,
    sync_fail INTEGER NOT NULL DEFAULT 0,
    last_seen_at INTEGER,
    last_latency_ms INTEGER,
    evacuating INTEGER NOT NULL DEFAULT 0,
    removed_at INTEGER,
    joined_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS cluster_catalog (
    entity_type TEXT NOT NULL,
    entity_id TEXT NOT NULL,
    payload_json TEXT NOT NULL,
    payload_hash TEXT NOT NULL,
    vector_json TEXT NOT NULL,
    origin_node TEXT NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0,
    updated_at INTEGER NOT NULL,
    PRIMARY KEY(entity_type, entity_id)
);
CREATE INDEX IF NOT EXISTS idx_cluster_catalog_updated
    ON cluster_catalog(updated_at DESC);
CREATE TABLE IF NOT EXISTS cluster_conflicts (
    entity_type TEXT NOT NULL,
    entity_id TEXT NOT NULL,
    local_payload_json TEXT NOT NULL,
    local_vector_json TEXT NOT NULL,
    remote_payload_json TEXT NOT NULL,
    remote_vector_json TEXT NOT NULL,
    remote_node TEXT NOT NULL,
    detected_at INTEGER NOT NULL,
    resolved_at INTEGER,
    PRIMARY KEY(entity_type, entity_id)
);
CREATE TABLE IF NOT EXISTS cluster_replicas (
    sha256 TEXT NOT NULL,
    node_id TEXT NOT NULL,
    size INTEGER NOT NULL,
    status TEXT NOT NULL DEFAULT 'present',
    verified_at INTEGER NOT NULL,
    PRIMARY KEY(sha256, node_id)
);
CREATE INDEX IF NOT EXISTS idx_cluster_replicas_node
    ON cluster_replicas(node_id, status);
CREATE TABLE IF NOT EXISTS cluster_join_codes (
    code_hash TEXT PRIMARY KEY,
    created_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,
    used_at INTEGER
);
"""


# Schema v17 (1.30.0, fase 4 bloque B): cómputo distribuido.
# - cluster_jobs: cola replicada por anti-entropía (digest/versión
#   por trabajo). dedupe_key único = idempotencia de encolado;
#   lease_token es fencing: un commit con token viejo se rechaza.
#   result_json guarda solo resúmenes (sin texto OCR completo).
# - cluster_compute_settings: política del planificador (batería,
#   temperatura, Wi-Fi, horario, paralelismo), replicada LWW.
# - cluster_service_placements: dónde debe correr cada servicio
#   bajo demanda y qué nodo guarda la copia standby de sus datos.
# - cluster_artifacts: derivados pesados (transcodificado 720p)
#   por nodo; regenerables, no cuentan como réplica del original.
# Nada viaja en backups (scrub en BackupService).
COMPUTE_SCHEMA = """
CREATE TABLE IF NOT EXISTS cluster_jobs (
    id TEXT PRIMARY KEY,
    dedupe_key TEXT NOT NULL UNIQUE,
    kind TEXT NOT NULL,
    sha256 TEXT,
    file_id TEXT,
    params_json TEXT NOT NULL DEFAULT '{}',
    priority INTEGER NOT NULL DEFAULT 0,
    status TEXT NOT NULL DEFAULT 'queued',
    attempts INTEGER NOT NULL DEFAULT 0,
    max_attempts INTEGER NOT NULL DEFAULT 5,
    available_at INTEGER NOT NULL DEFAULT 0,
    lease_owner TEXT,
    lease_token INTEGER NOT NULL DEFAULT 0,
    lease_expires_at INTEGER,
    heartbeat_at INTEGER,
    affinity_node_id TEXT,
    created_by TEXT,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    finished_at INTEGER,
    result_json TEXT,
    error TEXT,
    origin_node TEXT NOT NULL DEFAULT '',
    version INTEGER NOT NULL DEFAULT 1
);
CREATE INDEX IF NOT EXISTS idx_cluster_jobs_queue
    ON cluster_jobs(status, available_at, priority DESC, created_at);
CREATE INDEX IF NOT EXISTS idx_cluster_jobs_kind_status
    ON cluster_jobs(kind, status);
CREATE TABLE IF NOT EXISTS cluster_compute_settings (
    id INTEGER PRIMARY KEY CHECK(id=1),
    enabled INTEGER NOT NULL DEFAULT 1,
    auto_enqueue INTEGER NOT NULL DEFAULT 1,
    max_parallel INTEGER NOT NULL DEFAULT 0,
    min_battery_percent INTEGER NOT NULL DEFAULT 20,
    heavy_min_battery_percent INTEGER NOT NULL DEFAULT 30,
    require_charging INTEGER NOT NULL DEFAULT 0,
    heavy_requires_charging INTEGER NOT NULL DEFAULT 0,
    max_temperature_c REAL NOT NULL DEFAULT 48,
    wifi_only INTEGER NOT NULL DEFAULT 0,
    schedule_start_hour INTEGER NOT NULL DEFAULT 0,
    schedule_end_hour INTEGER NOT NULL DEFAULT 24,
    updated_at INTEGER NOT NULL DEFAULT 0,
    origin_node TEXT NOT NULL DEFAULT ''
);
CREATE TABLE IF NOT EXISTS cluster_service_placements (
    service_id TEXT PRIMARY KEY,
    desired_node_id TEXT,
    actual_node_id TEXT,
    standby_node_id TEXT,
    status TEXT NOT NULL DEFAULT 'unplaced',
    data_version TEXT,
    data_bytes INTEGER NOT NULL DEFAULT 0,
    updated_at INTEGER NOT NULL DEFAULT 0,
    origin_node TEXT NOT NULL DEFAULT '',
    last_error TEXT
);
CREATE TABLE IF NOT EXISTS cluster_artifacts (
    sha256 TEXT NOT NULL,
    kind TEXT NOT NULL,
    node_id TEXT NOT NULL,
    size INTEGER NOT NULL,
    artifact_sha256 TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    PRIMARY KEY(sha256, kind, node_id)
);
"""


# Schema v18 (1.31.0, fase 4 bloque C): familia y permisos.
# - users/spaces/space_members/permissions: identidad y ACL sin
#   secretos; viajan en backup (propiedad) y se replican en clúster.
# - invitations: solo SHA-256 del código de un solo uso; NO viaja en
#   backups ni se replica (aceptar en el nodo que la emitió).
# - remote_access_settings: modo/etiqueta de acceso fuera de casa;
#   sin claves ni secretos; NO viaja en backups.
# Adrian (user-adrian, admin) y su espacio personal se siembran de
# forma idempotente y todo lo legacy queda asignado a él.
FAMILY_SCHEMA = """
CREATE TABLE IF NOT EXISTS users (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    role TEXT NOT NULL DEFAULT 'member',
    quota_bytes INTEGER,
    disabled_at INTEGER,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS spaces (
    id TEXT PRIMARY KEY,
    kind TEXT NOT NULL DEFAULT 'family',
    owner_user_id TEXT,
    name TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS space_members (
    space_id TEXT NOT NULL,
    user_id TEXT NOT NULL,
    permission TEXT NOT NULL DEFAULT 'view',
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    PRIMARY KEY(space_id, user_id)
);
CREATE TABLE IF NOT EXISTS permissions (
    user_id TEXT NOT NULL,
    target_type TEXT NOT NULL,
    target_id TEXT NOT NULL,
    permission TEXT NOT NULL DEFAULT 'view',
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    PRIMARY KEY(user_id, target_type, target_id)
);
CREATE INDEX IF NOT EXISTS idx_permissions_target
    ON permissions(target_type, target_id, user_id);
CREATE TABLE IF NOT EXISTS invitations (
    id TEXT PRIMARY KEY,
    code_hash TEXT NOT NULL UNIQUE,
    user_id TEXT NOT NULL,
    created_by_user_id TEXT,
    expires_at INTEGER NOT NULL,
    used_at INTEGER,
    used_device_id TEXT,
    revoked_at INTEGER,
    created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_invitations_user
    ON invitations(user_id, created_at DESC);
CREATE TABLE IF NOT EXISTS remote_access_settings (
    id INTEGER PRIMARY KEY CHECK(id=1),
    mode TEXT NOT NULL DEFAULT 'off',
    endpoint_label TEXT NOT NULL DEFAULT '',
    updated_at INTEGER NOT NULL DEFAULT 0
);
"""

# Schema v19 (1.32.0, fase 4 bloque D): experiencia.
# - smart_albums/overrides: álbumes inteligentes editables (regla
#   validada + inclusiones/exclusiones manuales); viajan en backup y
#   se replican en clúster como el resto de metadatos.
# - memory_preferences: recuerdos generados ocultos/fijados por
#   usuario (editable sin crear álbum).
# - people/person_files: personas MANUALES opt-in solo locales.
#   Sin plantillas ni embeddings: no hay columna biométrica, no se
#   replican en clúster y no viajan en backups (scrub). box_json es
#   solo el rectángulo normalizado que marcó el cliente local.
# - music_playlists/items: listas editables (backup+clúster);
#   music_plays/music_queue_state: historial y cola por
#   usuario/dispositivo, locales (no viajan).
# - media_metadata: tags de audio derivados por SHA-256
#   (regenerables; no viajan ni se replican).
# - document_bookmarks: marcadores/notas por usuario, locales.
EXPERIENCE_D_SCHEMA = """
CREATE TABLE IF NOT EXISTS smart_albums (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    rule_json TEXT NOT NULL DEFAULT '{}',
    owner_user_id TEXT NOT NULL DEFAULT 'user-adrian',
    space_id TEXT NOT NULL DEFAULT 'space-personal-adrian',
    enabled INTEGER NOT NULL DEFAULT 1,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_smart_albums_owner
    ON smart_albums(owner_user_id, space_id, enabled);
CREATE TABLE IF NOT EXISTS smart_album_overrides (
    smart_album_id TEXT NOT NULL,
    file_id TEXT NOT NULL,
    action TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    PRIMARY KEY(smart_album_id, file_id)
);
CREATE TABLE IF NOT EXISTS memory_preferences (
    user_id TEXT NOT NULL,
    memory_key TEXT NOT NULL,
    state TEXT NOT NULL,
    updated_at INTEGER NOT NULL,
    PRIMARY KEY(user_id, memory_key)
);
CREATE TABLE IF NOT EXISTS people (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    owner_user_id TEXT NOT NULL DEFAULT 'user-adrian',
    space_id TEXT NOT NULL DEFAULT 'space-personal-adrian',
    cover_file_id TEXT,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_people_owner
    ON people(owner_user_id, space_id);
CREATE TABLE IF NOT EXISTS person_files (
    person_id TEXT NOT NULL,
    file_id TEXT NOT NULL,
    source TEXT NOT NULL DEFAULT 'manual',
    box_json TEXT,
    created_at INTEGER NOT NULL,
    PRIMARY KEY(person_id, file_id)
);
CREATE INDEX IF NOT EXISTS idx_person_files_file
    ON person_files(file_id, person_id);
CREATE TABLE IF NOT EXISTS music_playlists (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    owner_user_id TEXT NOT NULL DEFAULT 'user-adrian',
    space_id TEXT NOT NULL DEFAULT 'space-personal-adrian',
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS music_playlist_items (
    playlist_id TEXT NOT NULL,
    file_id TEXT NOT NULL,
    position INTEGER NOT NULL DEFAULT 0,
    added_at INTEGER NOT NULL,
    PRIMARY KEY(playlist_id, file_id)
);
CREATE INDEX IF NOT EXISTS idx_playlist_items_order
    ON music_playlist_items(playlist_id, position, added_at);
CREATE TABLE IF NOT EXISTS music_plays (
    user_id TEXT NOT NULL,
    file_id TEXT NOT NULL,
    play_count INTEGER NOT NULL DEFAULT 0,
    last_played_at INTEGER,
    last_position_ms INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY(user_id, file_id)
);
CREATE TABLE IF NOT EXISTS music_queue_state (
    user_id TEXT NOT NULL,
    device_id TEXT NOT NULL DEFAULT '',
    queue_json TEXT NOT NULL DEFAULT '[]',
    current_index INTEGER NOT NULL DEFAULT 0,
    position_ms INTEGER NOT NULL DEFAULT 0,
    shuffle INTEGER NOT NULL DEFAULT 0,
    repeat_mode TEXT NOT NULL DEFAULT 'off',
    updated_at INTEGER NOT NULL,
    PRIMARY KEY(user_id, device_id)
);
CREATE TABLE IF NOT EXISTS media_metadata (
    sha256 TEXT PRIMARY KEY,
    title TEXT NOT NULL DEFAULT '',
    artist TEXT NOT NULL DEFAULT '',
    album TEXT NOT NULL DEFAULT '',
    album_artist TEXT NOT NULL DEFAULT '',
    track_no INTEGER,
    disc_no INTEGER,
    year INTEGER,
    genre TEXT NOT NULL DEFAULT '',
    duration_ms INTEGER,
    has_cover INTEGER NOT NULL DEFAULT 0,
    cover_mime TEXT,
    source TEXT NOT NULL DEFAULT '',
    updated_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS document_bookmarks (
    user_id TEXT NOT NULL,
    file_id TEXT NOT NULL,
    page INTEGER NOT NULL DEFAULT 0,
    note TEXT NOT NULL DEFAULT '',
    updated_at INTEGER NOT NULL,
    PRIMARY KEY(user_id, file_id, page)
);
"""


class Database:
    def __init__(self, config: Config):
        self.config = config
        self._fts_available: bool | None = None

    @staticmethod
    def _ensure_fts(conn) -> bool:
        """Crea el índice FTS5 de texto OCR si el SQLite lo soporta.

        unicode61 con remove_diacritics: buscar «factura» encuentra
        «factura» y «FÁCTURA». sha256/kind UNINDEXED (solo body se
        indexa). Si ya existe (snapshot restaurado) no se toca.
        """
        try:
            conn.execute(
                """CREATE VIRTUAL TABLE IF NOT EXISTS analysis_fts
                   USING fts5(sha256 UNINDEXED, kind UNINDEXED, body,
                              tokenize='unicode61 remove_diacritics 2')""")
            return True
        except Exception:
            return False

    def fts_available(self, conn=None) -> bool:
        if self._fts_available is None:
            if conn is not None:
                self._fts_available = self._check_fts(conn)
            else:
                with self.connect() as own:
                    self._fts_available = self._check_fts(own)
        return self._fts_available

    @staticmethod
    def _check_fts(conn) -> bool:
        try:
            row = conn.execute(
                "SELECT 1 FROM sqlite_master WHERE type='table' "
                "AND name='analysis_fts'").fetchone()
            return row is not None
        except Exception:
            return False

    @contextmanager
    def connect(self):
        conn = sqlite3.connect(self.config.db_path, timeout=30)
        conn.row_factory = sqlite3.Row
        # WAL es persistente en el archivo (se fija en migrate); por
        # conexión solo pragmas baratos. cache 4 MiB y temp en RAM
        # acotan memoria en el servidor sin cargar archivos enteros.
        conn.execute("PRAGMA foreign_keys=ON")
        conn.execute("PRAGMA synchronous=NORMAL")
        conn.execute("PRAGMA cache_size=-4000")
        conn.execute("PRAGMA temp_store=MEMORY")
        try:
            yield conn
            conn.commit()
        except Exception:
            conn.rollback()
            raise
        finally:
            conn.close()

    def raw_connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(self.config.db_path, timeout=30)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA foreign_keys=ON")
        return conn

    @staticmethod
    def _columns(conn, table: str) -> set[str]:
        return {row[1] for row in conn.execute(f"PRAGMA table_info({table})")}

    @staticmethod
    def _add_column(conn, table: str, column: str, definition: str) -> None:
        if column not in Database._columns(conn, table):
            conn.execute(f"ALTER TABLE {table} ADD COLUMN {column} {definition}")

    def migrate(self) -> None:
        self.config.ensure_layout()
        with self.connect() as conn:
            conn.execute("PRAGMA journal_mode=WAL")
            conn.executescript(BASE_SCHEMA)
            conn.executescript(FOLDERS_SCHEMA)
            conn.executescript(DEVICES_SCHEMA)
            self._add_column(conn, "files", "folder_id", "TEXT REFERENCES folders(id)")
            self._add_column(conn, "files", "favorite", "INTEGER NOT NULL DEFAULT 0")
            self._add_column(conn, "files", "updated_at", "INTEGER")
            self._add_column(conn, "uploads", "folder_id", "TEXT REFERENCES folders(id)")
            # v4: fecha de captura (epoch s, NULL = desconocida; la
            # timeline usa COALESCE(taken_at, created_at)). Sin escaneo
            # masivo al migrar: el backfill EXIF es oportunista al
            # procesar derivados.
            self._add_column(conn, "files", "taken_at", "INTEGER")
            self._add_column(conn, "uploads", "taken_at", "INTEGER")
            # v5 (1.10.1): fuente de taken_at (exif/mediastore/
            # container/pdf/date_modified/filename; NULL = legacy sin
            # fuente -> la API serializa "capture" si hay taken_at y
            # "upload" si no). Sin backfill al migrar: lo hace
            # tools/backfill_taken_at.py o el reconcile del cliente,
            # por prioridad de fuente (redmi_drive.taken_at).
            self._add_column(conn, "files", "taken_source", "TEXT")
            self._add_column(conn, "uploads", "taken_source", "TEXT")
            conn.executescript(ALBUMS_SCHEMA)
            # v7 (1.13.0): álbumes tematizados. Columnas idempotentes
            # con defectos legacy (minimal/default/auto/fecha desc =
            # comportamiento anterior) y posición manual en la
            # relación. El acento es una paleta Aurora validada, no
            # un color libre; valores ajenos se sanean a defectos.
            self._add_column(conn, "albums", "template",
                             "TEXT NOT NULL DEFAULT 'minimal'")
            self._add_column(conn, "albums", "description",
                             "TEXT NOT NULL DEFAULT ''")
            self._add_column(conn, "albums", "accent",
                             "TEXT NOT NULL DEFAULT 'default'")
            self._add_column(conn, "albums", "cover_mode",
                             "TEXT NOT NULL DEFAULT 'auto'")
            self._add_column(conn, "albums", "chosen_cover_file_id",
                             "TEXT")
            self._add_column(
                conn, "albums", "sort_order",
                "TEXT NOT NULL DEFAULT 'reverse_chronological'")
            self._add_column(conn, "album_files", "position", "INTEGER")
            self._sanitize_album_themes(conn)
            self._backfill_album_positions(conn)
            conn.executescript(SHARES_SCHEMA)
            # v8 (1.14.0): actividad + metadatos de detalle e índices
            # de búsqueda/ordenación. Todo idempotente; sin escaneo de
            # objetos al migrar (los metadatos se extraen al pedir el
            # detalle o al procesar derivados).
            conn.executescript(ACTIVITY_SCHEMA)
            self._add_column(conn, "files", "width", "INTEGER")
            self._add_column(conn, "files", "height", "INTEGER")
            self._add_column(conn, "files", "duration_ms", "INTEGER")
            self._add_column(conn, "files", "codec", "TEXT")
            # v9: versiones/etiquetas/comentarios + intención de subida.
            conn.executescript(MORE_B_SCHEMA)
            self._add_column(conn, "files", "version_no",
                             "INTEGER NOT NULL DEFAULT 1")
            self._add_column(conn, "uploads", "version_of_file_id", "TEXT")
            self._add_column(conn, "uploads", "upload_source",
                             "TEXT NOT NULL DEFAULT 'legacy'")
            self._add_column(conn, "uploads", "created_by_device_id", "TEXT")
            self._add_column(conn, "backups", "metadata_fingerprint", "TEXT")
            self._backfill_file_versions(conn)
            conn.execute("UPDATE files SET updated_at=created_at WHERE updated_at IS NULL")
            conn.execute("UPDATE files SET favorite=0 WHERE favorite IS NULL")
            self._backfill_folder_ids(conn, "files")
            self._backfill_folder_ids(conn, "uploads")
            conn.executescript("""
                CREATE INDEX IF NOT EXISTS idx_files_sha256 ON files(sha256);
                CREATE INDEX IF NOT EXISTS idx_files_created ON files(created_at DESC, id DESC);
                CREATE INDEX IF NOT EXISTS idx_files_folder ON files(folder_id, deleted_at);
                CREATE INDEX IF NOT EXISTS idx_files_favorite ON files(favorite, deleted_at);
                CREATE INDEX IF NOT EXISTS idx_files_deleted ON files(deleted_at, created_at DESC);
                CREATE INDEX IF NOT EXISTS idx_uploads_status_updated ON uploads(status, updated_at);
                CREATE INDEX IF NOT EXISTS idx_backups_created ON backups(created_at DESC);
                CREATE INDEX IF NOT EXISTS idx_backup_items_file ON backup_items(file_id, backup_id);
            """)
            # 1.11.0 live-hashes: escaneo parcial de hashes vivos en
            # orden sha256 para el cursor (sin cambio de schema v5;
            # índice idempotente como el resto de esta migración).
            conn.execute(
                """CREATE INDEX IF NOT EXISTS idx_files_live_sha256
                   ON files(sha256) WHERE deleted_at IS NULL"""
            )
            # Índice de timeline sobre la expresión COALESCE: SQLite lo
            # soporta desde 3.9; si una build antigua lo rechazara, se
            # cae a índices por columna (la consulta sigue siendo
            # correcta, solo menos indexada).
            try:
                conn.execute(
                    """CREATE INDEX IF NOT EXISTS idx_files_timeline
                       ON files(COALESCE(taken_at, created_at) DESC, id DESC)
                       WHERE deleted_at IS NULL"""
                )
            except Exception:
                conn.execute(
                    "CREATE INDEX IF NOT EXISTS idx_files_taken "
                    "ON files(taken_at DESC, created_at DESC, id DESC)"
                )
            # Record every schema level this migration establishes so a
            # fresh database and an upgraded one report the same history.
            conn.executescript("""
                CREATE INDEX IF NOT EXISTS idx_files_name_lower
                    ON files(lower(name), id) WHERE deleted_at IS NULL;
                CREATE INDEX IF NOT EXISTS idx_files_size
                    ON files(size, id) WHERE deleted_at IS NULL;
                CREATE INDEX IF NOT EXISTS idx_files_mime_created
                    ON files(mime, created_at DESC, id DESC)
                    WHERE deleted_at IS NULL;
                CREATE INDEX IF NOT EXISTS idx_files_fav_created
                    ON files(favorite, created_at DESC, id DESC)
                    WHERE deleted_at IS NULL;
                CREATE INDEX IF NOT EXISTS idx_files_folder_created
                    ON files(folder_id, created_at DESC, id DESC)
                    WHERE deleted_at IS NULL;
                CREATE INDEX IF NOT EXISTS idx_files_updated
                    ON files(updated_at DESC, id DESC)
                    WHERE deleted_at IS NULL;
                CREATE INDEX IF NOT EXISTS idx_album_files_album
                    ON album_files(album_id, file_id);
            """)
            # v10 (1.16.0, refactor guiado por métricas): índices
            # covering para los agregados que el baseline sintético
            # (5.000 archivos) mostró más caros: stats/cleanup/home
            # agrupaban por sha256 escaneando la tabla. Idempotentes,
            # sin tocar datos; el coste es disco de índice.
            conn.executescript("""
                CREATE INDEX IF NOT EXISTS idx_files_live_sha_cover
                    ON files(sha256, size, favorite, created_at,
                             backed_up_at)
                    WHERE deleted_at IS NULL;
                CREATE INDEX IF NOT EXISTS idx_files_trash_cover
                    ON files(deleted_at, size, sha256)
                    WHERE deleted_at IS NOT NULL;
                CREATE INDEX IF NOT EXISTS idx_files_counts_cover
                    ON files(deleted_at, favorite, created_at);
                CREATE INDEX IF NOT EXISTS idx_versions_sha_cover
                    ON file_versions(sha256, size, file_id);
            """)
            # v11 (1.19.0, C1): análisis derivado + FTS5 + índices de
            # escala. FTS5 puede no existir en algún SQLite de Termux:
            # se intenta crear y, si falla, la búsqueda cae a LIKE
            # sobre analysis_results.body (correcta, más lenta) y el
            # diagnóstico lo declara. Idempotente en ambos casos.
            conn.executescript(ANALYSIS_SCHEMA)
            conn.executescript(C2_SCHEMA)  # v12 C2, idempotente
            conn.executescript(C3_SCHEMA)  # v13 C3, idempotente
            conn.executescript(RELIABILITY_SCHEMA)  # v14 fiabilidad
            conn.executescript(CLUSTER_SCHEMA)  # v16 clúster, idempotente
            conn.executescript(COMPUTE_SCHEMA)  # v17 cómputo, idempotente
            conn.executescript(FAMILY_SCHEMA)  # v18 familia, idempotente
            conn.executescript(EXPERIENCE_D_SCHEMA)  # v19 bloque D
            # Personas opt-in: consentimiento explícito y solo local.
            self._add_column(conn, "people_settings", "local_only",
                             "INTEGER NOT NULL DEFAULT 1")
            self._add_column(conn, "people_settings", "consent_at",
                             "INTEGER")
            # Propiedad: defaults legacy = Adrian/admin y su espacio
            # personal, para que inserts viejos sigan siendo suyos.
            for _table in ("files", "folders", "albums", "uploads"):
                self._add_column(conn, _table, "owner_user_id",
                                 "TEXT DEFAULT 'user-adrian'")
                self._add_column(conn, _table, "space_id",
                                 "TEXT DEFAULT 'space-personal-adrian'")
            self._add_column(conn, "devices", "user_id",
                             "TEXT DEFAULT 'user-adrian'")
            self._add_column(conn, "audit_log", "user_id", "TEXT")
            self._seed_family(conn)
            self._add_column(conn, "cluster_nodes", "compute_json", "TEXT")
            for _col, _def in (
                    ("confirm_evidence_type", "TEXT"),
                    ("confirm_evidence_sha256", "TEXT"),
                    ("confirm_evidence_size", "INTEGER"),
                    ("confirm_destination_label", "TEXT"),
                    ("confirmed_by_device_id", "TEXT")):
                self._add_column(conn, "backups", _col, _def)
            self._add_column(conn, "backups", "encrypted_filename", "TEXT")
            self._add_column(conn, "backups", "encrypted_sha256", "TEXT")
            self._add_column(conn, "backups", "encrypted_size", "INTEGER")
            self._add_column(conn, "backups", "encrypted_at", "INTEGER")
            self._add_column(conn, "files", "device_id", "TEXT")
            # v15 (1.27.0): fotos en movimiento. is_motion NULL =
            # aún sin revisar (backfill al arrancar, en segundo
            # plano y por SHA-256); 0 = revisado sin motion;
            # 1 = MP4 embebido en [motion_offset, +motion_length).
            # El original nunca se toca ni se extrae el vídeo.
            self._add_column(conn, "files", "is_motion", "INTEGER")
            self._add_column(conn, "files", "motion_offset", "INTEGER")
            self._add_column(conn, "files", "motion_length", "INTEGER")
            self._add_column(conn, "files", "motion_duration_ms",
                             "INTEGER")
            conn.execute(
                "CREATE INDEX IF NOT EXISTS idx_files_motion "
                "ON files(created_at DESC, id DESC) "
                "WHERE deleted_at IS NULL AND is_motion=1")
            conn.execute(
                "CREATE INDEX IF NOT EXISTS idx_files_motion_pending "
                "ON files(sha256) WHERE is_motion IS NULL")
            conn.execute(
                "CREATE INDEX IF NOT EXISTS idx_files_device "
                "ON files(device_id, created_at DESC) "
                "WHERE device_id IS NOT NULL")
            self._ensure_fts(conn)
            conn.executescript("""
                CREATE INDEX IF NOT EXISTS idx_files_live_image
                    ON files(sha256, id)
                    WHERE deleted_at IS NULL AND mime LIKE 'image/%';
                CREATE INDEX IF NOT EXISTS idx_files_live_name_cover
                    ON files(lower(name), id, folder_id, size)
                    WHERE deleted_at IS NULL;
            """)
            try:
                conn.execute(
                    """CREATE INDEX IF NOT EXISTS
                           idx_files_live_timeline_cover
                       ON files(COALESCE(taken_at, created_at) DESC,
                                id DESC, sha256, size, favorite)
                       WHERE deleted_at IS NULL""")
            except Exception:
                pass  # idx_files_timeline ya cubre el orden
            for version in (2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, SCHEMA_VERSION):
                conn.execute(
                    "INSERT OR IGNORE INTO schema_migrations(version, applied_at) VALUES(?,?)",
                    (version, now_ts()),
                )



    @staticmethod
    def _seed_family(conn) -> None:
        """Siembra idempotente Adrian/admin + espacios (v18).

        INSERT OR IGNORE: nunca pisa nombre/cuota/deshabilitado que
        el admin haya cambiado. El backfill solo rellena NULL/vacío:
        la propiedad ya asignada a otro usuario no se toca.
        """
        ts = now_ts()
        conn.execute(
            """INSERT OR IGNORE INTO users
               (id,name,role,quota_bytes,disabled_at,created_at,updated_at)
               VALUES('user-adrian','Adrian','admin',NULL,NULL,?,?)""",
            (ts, ts))
        conn.execute(
            """INSERT OR IGNORE INTO spaces
               (id,kind,owner_user_id,name,created_at,updated_at)
               VALUES('space-personal-adrian','personal','user-adrian',
                      'Personal de Adrian',?,?)""", (ts, ts))
        conn.execute(
            """INSERT OR IGNORE INTO spaces
               (id,kind,owner_user_id,name,created_at,updated_at)
               VALUES('space-family','family','user-adrian',
                      'Familia',?,?)""", (ts, ts))
        for space_id in ("space-personal-adrian", "space-family"):
            conn.execute(
                """INSERT OR IGNORE INTO space_members
                   (space_id,user_id,permission,created_at,updated_at)
                   VALUES(?,'user-adrian','admin',?,?)""",
                (space_id, ts, ts))
        conn.execute(
            """INSERT OR IGNORE INTO remote_access_settings
               (id,mode,endpoint_label,updated_at) VALUES(1,'off','',?)""",
            (ts,))
        for table in ("files", "folders", "albums", "uploads"):
            conn.execute(
                f"UPDATE {table} SET owner_user_id='user-adrian' "
                "WHERE owner_user_id IS NULL OR owner_user_id=''")
            conn.execute(
                f"UPDATE {table} SET space_id='space-personal-adrian' "
                "WHERE space_id IS NULL OR space_id=''")
        conn.execute(
            "UPDATE devices SET user_id='user-adrian' "
            "WHERE user_id IS NULL OR user_id=''")
        conn.execute(
            "CREATE INDEX IF NOT EXISTS idx_files_owner "
            "ON files(owner_user_id, deleted_at)")
        conn.execute(
            "CREATE INDEX IF NOT EXISTS idx_files_space "
            "ON files(space_id, deleted_at)")
        conn.execute(
            "CREATE INDEX IF NOT EXISTS idx_devices_user "
            "ON devices(user_id, revoked_at)")

    @staticmethod
    def _backfill_file_versions(conn) -> None:
        """Versión 1 para archivos previos (idempotente, sin escanear
        objetos: copia metadatos de la fila actual). Los ya versionados
        no se tocan; version_no de files se alinea con el máximo."""
        conn.execute(
            """INSERT OR IGNORE INTO file_versions(
                   id,file_id,version_no,name,mime,size,sha256,object_path,
                   thumb_path,preview_path,device_id,source,created_at)
               SELECT 'initial-' || id, id, 1, name, mime, size,
                      sha256, object_path, thumb_path, preview_path,
                      NULL, 'initial', created_at
                 FROM files f
                WHERE NOT EXISTS (SELECT 1 FROM file_versions v
                                   WHERE v.file_id=f.id)""")
        conn.execute(
            """UPDATE files SET version_no=COALESCE(
                   (SELECT MAX(version_no) FROM file_versions
                     WHERE file_id=files.id), 1)
                WHERE version_no IS NULL OR version_no < 1
                   OR version_no <> COALESCE(
                   (SELECT MAX(version_no) FROM file_versions
                     WHERE file_id=files.id), 1)""")

    @staticmethod
    def _sanitize_album_themes(conn) -> None:
        """Defectos seguros para temas legacy/ajenos (idempotente).

        Solo toca valores fuera de los enums validados o nulos; un
        tema válido no se reescribe. La portada elegida que ya no es
        miembro vivo NO se borra aquí: la API cae a la automática y
        si el archivo vuelve, la elección se recupera."""
        conn.execute(
            """UPDATE albums SET template='minimal'
               WHERE template IS NULL OR template NOT IN
                 ('viaje','familia','trabajo','minimal')""")
        conn.execute(
            "UPDATE albums SET description='' WHERE description IS NULL")
        conn.execute(
            "UPDATE albums SET description=substr(description,1,500) "
            "WHERE length(description)>500")
        conn.execute(
            """UPDATE albums SET accent='default'
               WHERE accent IS NULL OR accent NOT IN
                 ('default','oceano','bosque','atardecer')""")
        conn.execute(
            """UPDATE albums SET cover_mode='auto'
               WHERE cover_mode IS NULL OR cover_mode NOT IN
                 ('auto','chosen')
                  OR (cover_mode='chosen' AND
                      (chosen_cover_file_id IS NULL OR
                       chosen_cover_file_id=''))""")
        conn.execute(
            """UPDATE albums SET sort_order='reverse_chronological'
               WHERE sort_order IS NULL OR sort_order NOT IN
                 ('chronological','reverse_chronological','name',
                  'manual')""")

    @staticmethod
    def _backfill_album_positions(conn) -> None:
        """Posición manual para relaciones sin ella (idempotente).

        Las nuevas van tras la máxima existente de su álbum, en
        orden de incorporación; las ya posicionadas no se mueven.
        Sin escaneo si no hay nulos (caso normal tras migrar)."""
        rows = conn.execute(
            """SELECT af.album_id, af.file_id,
                      (SELECT COALESCE(MAX(af2.position), -1)
                         FROM album_files af2
                        WHERE af2.album_id = af.album_id) AS base
                 FROM album_files af
                WHERE af.position IS NULL
                ORDER BY af.album_id, af.added_at, af.file_id"""
        ).fetchall()
        next_position: dict[str, int] = {}
        for row in rows:
            album_id = row["album_id"]
            if album_id not in next_position:
                next_position[album_id] = int(row["base"]) + 1
            conn.execute(
                """UPDATE album_files SET position=?
                   WHERE album_id=? AND file_id=?""",
                (next_position[album_id], album_id, row["file_id"]),
            )
            next_position[album_id] += 1

    def _backfill_folder_ids(self, conn, table: str) -> None:
        rows = conn.execute(
            f"SELECT id, folder FROM {table} WHERE folder_id IS NULL AND folder<>''"
        ).fetchall()
        for row in rows:
            folder_id = self.ensure_folder_path(conn, row["folder"])
            if folder_id:
                conn.execute(f"UPDATE {table} SET folder_id=? WHERE id=?", (folder_id, row["id"]))

    @staticmethod
    def ensure_folder_path(conn, path: str) -> str | None:
        """Get/create a folder tree. Shared by migration and repositories."""
        clean = safe_folder_path(path)
        if not clean:
            return None
        parent_id = None
        current = ""
        ts = now_ts()
        for part in clean.split("/"):
            current = f"{current}/{part}" if current else part
            row = conn.execute(
                """SELECT id FROM folders
                   WHERE COALESCE(parent_id,'')=COALESCE(?,'')
                     AND lower(name)=lower(?) AND deleted_at IS NULL""",
                (parent_id, part),
            ).fetchone()
            if row:
                parent_id = row["id"]
                conn.execute(
                    "UPDATE folders SET path=? WHERE id=? AND path<>?",
                    (current, parent_id, current),
                )
            else:
                folder_id = str(uuid.uuid4())
                conn.execute(
                    """INSERT INTO folders(id,parent_id,name,path,created_at,updated_at)
                       VALUES(?,?,?,?,?,?)""",
                    (folder_id, parent_id, part, current, ts, ts),
                )
                parent_id = folder_id
        return parent_id

