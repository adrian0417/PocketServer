"""Bloque C3 (1.21.0): backup cifrado/programado, restauración
guiada (dry-run), multi-dispositivo y personas desactivadas.

Decisiones seguras:
- La frase de backup se usa solo en la petición que cifra/verifica;
  no se almacena ni su hash, ni aparece en logs/auditoría. Sin frase
  no hay descifrado ni recuperación: se documenta, no se disimula.
- Programar crea el paquete .tar.gz en el servidor cuando toca (al
  consultar estado/copias, sin hilo permanente que despierte el
  móvil); eso NO es copia externa hasta descargarlo (cifrado o no)
  fuera y confirmar. El recordatorio lo dice así.
- Restauración guiada = dry-run sobre el paquete guardado en el
  servidor (verifica manifiesto y hashes, simula colisiones contra
  el catálogo actual, escribe solo en temporal y lo borra). Nunca
  toca datos reales; restaurar de verdad sigue siendo
  tools/restore_backup.py sobre un destino vacío.
- Multi-dispositivo: perfil por dispositivo (resumen de filtros +
  álbum/carpeta destino) que cada cliente sincroniza; el servidor
  no impone filtros, los expone para que cualquier cliente los
  respete y Adrian los vea. Origen en files.device_id.
- Personas/caras: arquitectura opt-in DESACTIVADA. No hay modelo de
  embeddings empaquetado ni plantillas biométricas: la calidad y el
  riesgo (terceros sin consentimiento, clustering erróneo) no
  alcanzan el listón. Activar devuelve 409 documentado; borrar
  datos de personas es idempotente y total.
"""
from __future__ import annotations

import hashlib
import json
import tarfile
import tempfile
import time
from pathlib import Path

from ..backup_crypto import (BackupCryptoError, decrypt_stream,
                             encrypt_stream, validate_passphrase)
from ..errors import (ConflictError, NotFoundError, UnprocessableError,
                      ValidationError)
from ..http.serializers import backup_to_dict, device_to_dict
from ..validation import now_ts, safe_folder_path

DAY = 86400


def validate_filter_summary(raw) -> dict:
    """Resumen de filtros acotado: solo claves conocidas y tipos
    simples; nunca rutas absolutas ni secretos."""
    if raw is None:
        return {}
    if not isinstance(raw, dict) or len(raw) > 12:
        raise ValidationError("Resumen de filtros no válido")
    allowed = {"mode", "folder_count", "excluded_count", "categories",
               "extensions_excluded", "include_old", "auto_upload"}
    out = {}
    for key, value in raw.items():
        if key not in allowed:
            raise ValidationError(f"Clave de filtro no permitida: {key}")
        if isinstance(value, bool) or isinstance(value, int):
            out[key] = value
        elif isinstance(value, str) and len(value) <= 40:
            out[key] = value
        elif isinstance(value, list) and len(value) <= 32 and all(
                isinstance(v, str) and len(v) <= 24 for v in value):
            out[key] = value
        else:
            raise ValidationError(f"Valor de filtro no válido: {key}")
    return out


class C3Service:
    def __init__(self, config, db, *, backups=None, audit=None,
                 clock=time.time):
        self.config = config
        self.db = db
        self.backups = backups  # BackupService (crear paquete)
        self.audit = audit
        self.clock = clock

    def _now(self) -> int:
        return int(self.clock())

    def _audit(self, conn, event, *, device_id=None, ip=""):
        if self.audit is not None:
            self.audit.record(conn, event=event, device_id=device_id,
                              ip=ip or None, detail=None,
                              created_at=self._now())

    # -- backup cifrado --------------------------------------------------
    def _backup_row(self, backup_id: str):
        with self.db.connect() as conn:
            row = conn.execute("SELECT * FROM backups WHERE id=?",
                               (backup_id,)).fetchone()
        if row is None:
            raise NotFoundError("Backup no encontrado",
                                code="backup_not_found")
        return row

    def encrypt_backup(self, backup_id: str, payload: dict, *,
                       auth=None, ip: str = "") -> dict:
        """Cifra el paquete guardado con la frase de la petición y
        verifica descifrando en streaming (hash del plano == paquete).
        La frase no se guarda; el .tar.gz original se conserva."""
        try:
            passphrase = validate_passphrase(
                (payload or {}).get("passphrase"))
        except BackupCryptoError as exc:
            raise ValidationError(str(exc),
                                  code="weak_backup_passphrase") from None
        row = self._backup_row(backup_id)
        plain_path = Path(row["package_path"])
        if not plain_path.is_file():
            raise ConflictError("El paquete ya no está en el servidor",
                                code="backup_package_missing")
        enc_name = plain_path.name.removesuffix(".tar.gz") + ".rdbk"
        enc_path = self.config.backups_dir / enc_name
        tmp_path = self.config.backups_dir / (enc_name + ".tmp")
        try:
            with open(plain_path, "rb") as src, open(tmp_path, "wb") as dst:
                meta = encrypt_stream(src, dst, passphrase,
                                      original_name=plain_path.name)
            if meta["plain_sha256"] != row["package_sha256"]:
                raise UnprocessableError(
                    "El paquete cambió durante el cifrado; no se guarda",
                    code="backup_package_corrupt")
            # Verificación completa antes de publicar: descifrar sin
            # escribir y comparar el hash del texto plano.
            with open(tmp_path, "rb") as src:
                check = decrypt_stream(src, None, passphrase)
            if check["plain_sha256"] != row["package_sha256"]:
                raise UnprocessableError(
                    "La verificación del cifrado falló; no se guarda",
                    code="backup_encrypt_verify_failed")
            tmp_path.replace(enc_path)
        finally:
            tmp_path.unlink(missing_ok=True)
        enc_sha = hashlib.sha256(enc_path.read_bytes()).hexdigest() \
            if enc_path.stat().st_size < 64 * 1024 * 1024 else \
            self._sha256_file(enc_path)
        ts = self._now()
        with self.db.connect() as conn:
            conn.execute(
                """UPDATE backups SET encrypted_filename=?,
                   encrypted_sha256=?, encrypted_size=?, encrypted_at=?
                   WHERE id=?""",
                (enc_name, enc_sha, enc_path.stat().st_size, ts,
                 backup_id))
            self._audit(conn, "backup_encrypted",
                        device_id=getattr(auth, "device_id", None), ip=ip)
            row = conn.execute("SELECT * FROM backups WHERE id=?",
                               (backup_id,)).fetchone()
        return {"backup": backup_to_dict(row), "verified": True,
                "format": "RDBK1",
                "note": "La frase no se ha almacenado. Sin ella el "
                        "paquete .rdbk es irrecuperable. Descárgalo "
                        "fuera del servidor y confirma la copia."}

    @staticmethod
    def _sha256_file(path: Path) -> str:
        digest = hashlib.sha256()
        with open(path, "rb") as fh:
            for chunk in iter(lambda: fh.read(1024 * 1024), b""):
                digest.update(chunk)
        return digest.hexdigest()

    def download_encrypted(self, backup_id: str) -> tuple[Path, dict]:
        row = self._backup_row(backup_id)
        name = row["encrypted_filename"] \
            if "encrypted_filename" in row.keys() else None
        if not name:
            raise ConflictError("Este paquete no tiene versión cifrada",
                                code="backup_not_encrypted")
        path = self.config.backups_dir / name
        if not path.is_file():
            raise ConflictError(
                "El paquete cifrado ya no está en el servidor",
                code="backup_package_missing")
        return path, backup_to_dict(row)

    def verify_encrypted(self, backup_id: str, payload: dict) -> dict:
        """Verifica la frase contra el .rdbk sin escribir nada."""
        try:
            passphrase = validate_passphrase(
                (payload or {}).get("passphrase"))
        except BackupCryptoError as exc:
            raise ValidationError(str(exc),
                                  code="weak_backup_passphrase") from None
        path, backup = self.download_encrypted(backup_id)
        try:
            with open(path, "rb") as src:
                check = decrypt_stream(src, None, passphrase)
        except BackupCryptoError as exc:
            raise UnprocessableError(str(exc),
                                     code="backup_decrypt_failed") from None
        return {"verified": check["plain_sha256"] == backup["sha256"],
                "plain_sha256": check["plain_sha256"],
                "plain_bytes": check["plain_bytes"]}

    # -- programación + recordatorios ------------------------------------
    def _schedule_row(self, conn):
        row = conn.execute(
            "SELECT * FROM backup_schedule WHERE id=1").fetchone()
        if row is None:
            conn.execute(
                "INSERT INTO backup_schedule(id, updated_at) VALUES(1,?)",
                (self._now(),))
            row = conn.execute(
                "SELECT * FROM backup_schedule WHERE id=1").fetchone()
        return row

    def schedule_status(self, *, run_due: bool = True) -> dict:
        """Estado + ejecución oportunista si venció (sin hilo nuevo:
        se evalúa al consultar copias/estado desde la app o web)."""
        created = None
        with self.db.connect() as conn:
            row = self._schedule_row(conn)
            due = bool(row["enabled"] and row["next_due_at"]
                       and row["next_due_at"] <= self._now())
            ready = conn.execute(
                """SELECT * FROM backups WHERE confirmed_at IS NULL
                   ORDER BY created_at DESC LIMIT 1""").fetchone()
            unbacked = conn.execute(
                """SELECT COUNT(*) c, COALESCE(SUM(size),0) b FROM files
                   WHERE deleted_at IS NULL AND backed_up_at IS NULL"""
            ).fetchone()
            last_confirmed = conn.execute(
                "SELECT MAX(confirmed_at) m FROM backups").fetchone()["m"]
        if due and run_due and self.backups is not None \
                and ready is None and unbacked["c"]:
            try:
                created = self.backups.create_backup()
            except ConflictError:
                created = None  # ya había paquete listo / sin pendientes
            ts = self._now()
            with self.db.connect() as conn:
                row = self._schedule_row(conn)
                conn.execute(
                    """UPDATE backup_schedule SET last_created_at=?,
                       next_due_at=?, updated_at=? WHERE id=1""",
                    (ts, ts + int(row["interval_days"]) * DAY, ts))
                row = self._schedule_row(conn)
                ready = conn.execute(
                    """SELECT * FROM backups WHERE confirmed_at IS NULL
                       ORDER BY created_at DESC LIMIT 1""").fetchone()
        now = self._now()
        ready_age_days = ((now - ready["created_at"]) // DAY
                          if ready else None)
        reminder = bool(
            (ready is not None
             and ready_age_days >= int(row["reminder_after_days"]))
            or (row["enabled"] and row["next_due_at"]
                and row["next_due_at"] <= now and unbacked["c"]))
        return {
            "enabled": bool(row["enabled"]),
            "interval_days": int(row["interval_days"]),
            "reminder_after_days": int(row["reminder_after_days"]),
            "next_due_at": row["next_due_at"],
            "last_created_at": row["last_created_at"],
            "last_confirmed_at": last_confirmed,
            "unbacked_files": int(unbacked["c"]),
            "unbacked_bytes": int(unbacked["b"]),
            "ready_backup": backup_to_dict(ready) if ready else None,
            "ready_age_days": ready_age_days,
            "reminder": reminder,
            "created_now": created,
            "note": "Programar crea el paquete en el servidor; no es "
                    "copia externa hasta descargarlo fuera y "
                    "confirmarlo. El cifrado pide la frase en el "
                    "momento: nunca se almacena.",
        }

    def set_schedule(self, payload: dict, *, ip: str = "") -> dict:
        payload = payload or {}
        enabled = bool(payload.get("enabled"))
        interval = payload.get("interval_days", 7)
        reminder = payload.get("reminder_after_days", 3)
        for name, value, lo, hi in (("interval_days", interval, 1, 90),
                                    ("reminder_after_days", reminder,
                                     0, 30)):
            if isinstance(value, bool) or not isinstance(value, int) \
                    or not lo <= value <= hi:
                raise ValidationError(f"{name} fuera de rango ({lo}-{hi})")
        ts = self._now()
        with self.db.connect() as conn:
            conn.execute(
                """INSERT INTO backup_schedule(id,enabled,interval_days,
                   reminder_after_days,next_due_at,updated_at)
                   VALUES(1,?,?,?,?,?)
                   ON CONFLICT(id) DO UPDATE SET enabled=excluded.enabled,
                   interval_days=excluded.interval_days,
                   reminder_after_days=excluded.reminder_after_days,
                   next_due_at=excluded.next_due_at,
                   updated_at=excluded.updated_at""",
                (1 if enabled else 0, interval, reminder,
                 ts + interval * DAY if enabled else None, ts))
            self._audit(conn, "backup_schedule_updated", ip=ip)
        return self.schedule_status(run_due=False)

    # -- restauración guiada (dry-run) -----------------------------------
    def restore_dry_run(self, backup_id: str) -> dict:
        """Verifica el paquete y simula restaurar en temporal vacío:
        hashes del manifiesto, bytes, colisiones por SHA-256 contra
        el catálogo actual. No escribe en datos reales."""
        row = self._backup_row(backup_id)
        path = Path(row["package_path"])
        if not path.is_file():
            raise ConflictError("El paquete ya no está en el servidor",
                                code="backup_package_missing")
        if self._sha256_file(path) != row["package_sha256"]:
            raise UnprocessableError("SHA-256 del paquete no coincide",
                                     code="backup_package_corrupt")
        with tempfile.TemporaryDirectory(
                prefix="redmi-restore-dryrun-") as tmp:
            manifest = None
            objects = {}
            with tarfile.open(path, "r:gz") as tar:
                for member in tar.getmembers():
                    name = member.name
                    if name.startswith("/") or ".." in Path(name).parts \
                            or member.issym() or member.islnk():
                        raise UnprocessableError(
                            f"Entrada insegura en el paquete: {name}",
                            code="backup_unsafe_entry")
                    if name == "manifest.json":
                        manifest = json.loads(
                            tar.extractfile(member).read())
                    elif name.startswith("objects/") and member.isfile():
                        objects[Path(name).name] = member.size
            if not manifest or manifest.get("format") != \
                    "redmi-drive-backup-v1":
                raise UnprocessableError("Manifiesto no válido",
                                         code="backup_manifest_invalid")
            files = manifest.get("files") or []
            missing = [f["name"] for f in files
                       if f["sha256"] not in objects]
            with self.db.connect() as conn:
                live_shas = {r[0] for r in conn.execute(
                    "SELECT DISTINCT sha256 FROM files "
                    "WHERE deleted_at IS NULL")}
            collisions = [f["name"] for f in files
                          if f["sha256"] in live_shas]
            return {
                "backup_id": backup_id, "dry_run": True,
                "verified": not missing,
                "files": len(files),
                "bytes": sum(int(f["size"]) for f in files),
                "objects_in_package": len(objects),
                "missing_objects": missing[:20],
                "already_present": len(collisions),
                "would_create": len(files) - len(collisions),
                "albums": len(manifest.get("albums") or []),
                "destination": "temporal vacío (simulación); los "
                               "datos reales no se han tocado",
                "next_step": "Restaurar de verdad: "
                             "tools/restore_backup.py <paquetes...> "
                             "--dest <directorio vacío> "
                             "(acepta .rdbk con frase).",
            }

    # -- multi-dispositivo -------------------------------------------------
    def _profile_dict(self, row) -> dict:
        if row is None:
            return {"filter_summary": {}, "target_album_id": None,
                    "target_folder": "", "updated_at": None}
        try:
            summary = json.loads(row["filter_summary_json"] or "{}")
        except ValueError:
            summary = {}
        return {"filter_summary": summary,
                "target_album_id": row["target_album_id"],
                "target_folder": row["target_folder"],
                "updated_at": row["updated_at"]}

    def get_my_profile(self, auth) -> dict:
        device_id = getattr(auth, "device_id", None)
        if not device_id:
            return {"device_id": None, "profile": self._profile_dict(None),
                    "note": "La frase maestra no tiene perfil de "
                            "dispositivo; empareja el cliente."}
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM device_profiles WHERE device_id=?",
                (device_id,)).fetchone()
        return {"device_id": device_id, "profile": self._profile_dict(row)}

    def set_my_profile(self, payload: dict, *, auth) -> dict:
        device_id = getattr(auth, "device_id", None)
        if not device_id:
            raise ConflictError(
                "Solo un dispositivo emparejado tiene perfil",
                code="device_profile_requires_device")
        payload = payload or {}
        summary = validate_filter_summary(payload.get("filter_summary"))
        album_id = payload.get("target_album_id")
        folder = safe_folder_path(str(payload.get("target_folder") or ""))
        ts = self._now()
        with self.db.connect() as conn:
            if album_id is not None:
                exists = conn.execute(
                    "SELECT 1 FROM albums WHERE id=?",
                    (album_id,)).fetchone()
                if not exists:
                    raise NotFoundError("Álbum destino no encontrado",
                                        code="album_not_found")
            conn.execute(
                """INSERT INTO device_profiles(device_id,
                   filter_summary_json,target_album_id,target_folder,
                   updated_at) VALUES(?,?,?,?,?)
                   ON CONFLICT(device_id) DO UPDATE SET
                   filter_summary_json=excluded.filter_summary_json,
                   target_album_id=excluded.target_album_id,
                   target_folder=excluded.target_folder,
                   updated_at=excluded.updated_at""",
                (device_id, json.dumps(summary), album_id, folder, ts))
            row = conn.execute(
                "SELECT * FROM device_profiles WHERE device_id=?",
                (device_id,)).fetchone()
        return {"device_id": device_id, "profile": self._profile_dict(row)}

    def devices_overview(self) -> dict:
        """Admin: estado/filtros/destino/actividad por dispositivo.
        La revocación sigue en DeviceService (inmediata)."""
        with self.db.connect() as conn:
            devices = conn.execute(
                "SELECT * FROM devices ORDER BY created_at, id").fetchall()
            profiles = {r["device_id"]: r for r in conn.execute(
                "SELECT * FROM device_profiles")}
            uploads = {r["device_id"]: r for r in conn.execute(
                """SELECT device_id, COUNT(*) c,
                   COALESCE(SUM(size),0) b, MAX(created_at) last_at
                   FROM files WHERE device_id IS NOT NULL
                   AND deleted_at IS NULL GROUP BY device_id""")}
            activity = {r["device_id"]: r for r in conn.execute(
                """SELECT device_id, COUNT(*) c, MAX(created_at) last_at
                   FROM activity_log WHERE device_id IS NOT NULL
                   GROUP BY device_id""")} \
                if conn.execute("SELECT 1 FROM sqlite_master WHERE "
                                "type='table' AND name='activity_log'"
                                ).fetchone() else {}
            album_names = {r["id"]: r["name"] for r in conn.execute(
                "SELECT id,name FROM albums")}
        out = []
        for device in devices:
            item = device_to_dict(device)
            profile = self._profile_dict(profiles.get(device["id"]))
            if profile["target_album_id"]:
                profile["target_album_name"] = album_names.get(
                    profile["target_album_id"])
            up = uploads.get(device["id"])
            act = activity.get(device["id"])
            item.update({
                "profile": profile,
                "uploaded_files": int(up["c"]) if up else 0,
                "uploaded_bytes": int(up["b"]) if up else 0,
                "last_upload_at": up["last_at"] if up else None,
                "activity_events": int(act["c"]) if act else 0,
                "last_activity_at": act["last_at"] if act else None,
                "state": "revoked" if device["revoked_at"] else "active",
            })
            out.append(item)
        return {"devices": out}

    # -- personas: opt-in solo local (1.32.0, bloque D) -------------
    # La implementación vive en BlockDService; aquí queda el
    # contrato legacy mínimo para clientes/web antiguos.
    def people_status(self) -> dict:
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM people_settings WHERE id=1").fetchone()
            enabled = bool(row and row["enabled"])
            people = conn.execute(
                "SELECT COUNT(*) c FROM people").fetchone()["c"] \
                if conn.execute(
                    "SELECT 1 FROM sqlite_master WHERE type='table' "
                    "AND name='people'").fetchone() else 0
        return {
            "enabled": enabled, "available": True, "opt_in": True,
            "local_only": True, "biometric_upload": False,
            "templates_stored": 0, "recognition": False,
            "people_count": people,
            "reason": "Personas manuales opt-in, desactivado por "
                      "defecto y solo en este nodo: sin "
                      "reconocimiento ni plantillas biométricas. "
                      "Actívalo con consentimiento explícito en "
                      "la app (Experiencia → Personas).",
            "settings_row": bool(row),
        }

    def people_enable(self, payload: dict) -> dict:
        raise ConflictError(
            "Personas exige consentimiento explícito solo-local "
            "desde la app actualizada (consent + local_only); "
            "no se ha activado nada.",
            code="people_consent_required")

    def people_erase(self, *, ip: str = "") -> dict:
        """Borrado fácil y total (idempotente), también legacy."""
        with self.db.connect() as conn:
            for table in ("person_files", "people"):
                try:
                    conn.execute(f"DELETE FROM {table}")
                except Exception:
                    pass
            conn.execute(
                """INSERT INTO people_settings(id,enabled,updated_at)
                   VALUES(1,0,?) ON CONFLICT(id) DO UPDATE SET
                   enabled=0, updated_at=excluded.updated_at""",
                (self._now(),))
            self._audit(conn, "people_data_erased", ip=ip)
        return {"erased": True, "enabled": False,
                "templates_stored": 0}
