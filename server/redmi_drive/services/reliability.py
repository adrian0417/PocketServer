"""Bloque 4 fase 3 (servidor 1.25.0): fiabilidad.

- Copia externa guiada sin forzar la primera: estado por pasos,
  recordatorio aplazable (snooze) y confirmación solo con evidencia
  (ver BackupService.confirm_backup: tipo + SHA-256 + tamaño de la
  copia externa + reconocimiento explícito).
- Integridad periódica ligera: programación persistida y ejecución
  oportunista acotada (muestra rotativa) o manual
  rápida/muestra/completa de objetos, BD y manifiestos de paquetes.
  Nunca borra ni repara nada: solo informa.
- Restauración ensayada: verifica en streaming cada objeto/derivado
  del paquete y extrae SOLO el catálogo a un temporal que se borra;
  simula el layout destino. No toca datos reales.
- Salud: batería/temperatura/RAM/carga/almacenamiento/cuota con
  ``null`` honesto si el sistema no lo expone, alertas y
  recomendaciones priorizadas.
- Migración entre servidores: manifiesto de exportación verificado
  sin secretos (digest de objetos + cadena de paquetes) y
  verificación de importación en seco contra el catálogo actual.
  La importación real sigue en tools/migrate_import.py /
  tools/restore_backup.py sobre destino vacío.
- Expansión SD/USB: detección de volúmenes, cuota recomendada y plan
  de migración segura. Nunca mueve datos: aplicar el plan es un paso
  manual guiado (copiar, verificar, cambiar DRIVE_DATA_DIR,
  re-emparejar), porque mover el almacén en caliente sin root y con
  la SD extraíble sería la forma más rápida de perderlo todo.
"""
from __future__ import annotations

import hashlib
import json
import os
import shutil
import sqlite3
import tarfile
import tempfile
import time
import uuid
from pathlib import Path

from .. import __version__
from ..errors import (ConflictError, NotFoundError, UnprocessableError,
                      ValidationError)
from ..http.serializers import backup_to_dict

DAY = 86400
_SHA_LEN = 64


def _is_sha(value) -> bool:
    return (isinstance(value, str) and len(value) == _SHA_LEN
            and all(c in "0123456789abcdef" for c in value.lower()))


def _sha256_stream(handle) -> tuple[str, int]:
    digest = hashlib.sha256()
    total = 0
    for chunk in iter(lambda: handle.read(1024 * 1024), b""):
        digest.update(chunk)
        total += len(chunk)
    return digest.hexdigest(), total


def _read_text(path: Path) -> str | None:
    try:
        return path.read_text(encoding="utf-8").strip()
    except OSError:
        return None


class ReliabilityService:
    def __init__(self, config, db, storage, *, stats=None, audit=None,
                 clock=time.time, sys_root: Path | None = None,
                 proc_root: Path | None = None,
                 expansion_candidates: list[Path] | None = None):
        self.config = config
        self.db = db
        self.storage = storage
        self.stats = stats
        self.audit = audit
        self.clock = clock
        # Raíces inyectables para tests (batería/térmica sin hardware).
        self.sys_root = sys_root or Path("/sys")
        self.proc_root = proc_root or Path("/proc")
        self._expansion_candidates = expansion_candidates

    def _now(self) -> int:
        return int(self.clock())

    def _audit(self, conn, event, *, device_id=None, ip=""):
        if self.audit is not None:
            self.audit.record(conn, event=event, device_id=device_id,
                              ip=ip or None, detail=None,
                              created_at=self._now())

    # -- ajustes ---------------------------------------------------------
    def _settings_row(self, conn):
        row = conn.execute(
            "SELECT * FROM reliability_settings WHERE id=1").fetchone()
        if row is None:
            conn.execute(
                "INSERT INTO reliability_settings(id, updated_at) "
                "VALUES(1,?)", (self._now(),))
            row = conn.execute(
                "SELECT * FROM reliability_settings WHERE id=1").fetchone()
        return row

    @staticmethod
    def _settings_dict(row) -> dict:
        return {
            "integrity_interval_days": int(row["integrity_interval_days"]),
            "integrity_sample_objects": int(row["integrity_sample_objects"]),
            "external_reminder_days": int(row["external_reminder_days"]),
            "external_snooze_until": row["external_snooze_until"],
            "health_alerts_enabled": bool(row["health_alerts_enabled"]),
            "expansion_planned_quota_bytes":
                row["expansion_planned_quota_bytes"],
            "next_integrity_due_at": row["next_integrity_due_at"],
            "integrity_cursor": row["integrity_cursor"] or "",
        }

    def set_settings(self, payload: dict, *, ip: str = "") -> dict:
        payload = payload or {}
        allowed = {"integrity_interval_days": (1, 90),
                   "integrity_sample_objects": (8, 1024),
                   "external_reminder_days": (0, 90)}
        updates = {}
        for key, (lo, hi) in allowed.items():
            if key in payload:
                value = payload[key]
                if isinstance(value, bool) or not isinstance(value, int) \
                        or not lo <= value <= hi:
                    raise ValidationError(f"{key} fuera de rango ({lo}-{hi})")
                updates[key] = value
        if "health_alerts_enabled" in payload:
            updates["health_alerts_enabled"] = \
                1 if payload["health_alerts_enabled"] else 0
        if "expansion_planned_quota_bytes" in payload:
            value = payload["expansion_planned_quota_bytes"]
            if value is not None and (isinstance(value, bool)
                                      or not isinstance(value, int)
                                      or not 0 < value <= 16 * 1024**4):
                raise ValidationError(
                    "expansion_planned_quota_bytes no válido")
            updates["expansion_planned_quota_bytes"] = value
        unknown = set(payload) - set(allowed) - {
            "health_alerts_enabled", "expansion_planned_quota_bytes"}
        if unknown:
            raise ValidationError(
                f"Ajustes no permitidos: {sorted(unknown)}")
        with self.db.connect() as conn:
            self._settings_row(conn)
            if updates:
                assignments = ", ".join(f"{k}=?" for k in updates)
                conn.execute(
                    f"UPDATE reliability_settings SET {assignments}, "
                    "updated_at=? WHERE id=1",
                    (*updates.values(), self._now()))
            self._audit(conn, "reliability_settings_updated", ip=ip)
            row = self._settings_row(conn)
        return {"settings": self._settings_dict(row),
                "note": "La cuota de expansión es solo un plan: no "
                        "cambia la cuota en caliente ni mueve datos."}

    def snooze_external(self, payload: dict, *, ip: str = "") -> dict:
        days = (payload or {}).get("days", 7)
        if isinstance(days, bool) or not isinstance(days, int) \
                or not 1 <= days <= 90:
            raise ValidationError("days fuera de rango (1-90)")
        until = self._now() + days * DAY
        with self.db.connect() as conn:
            self._settings_row(conn)
            conn.execute(
                "UPDATE reliability_settings SET "
                "external_snooze_until=?, updated_at=? WHERE id=1",
                (until, self._now()))
            self._audit(conn, "external_copy_snoozed", ip=ip)
        return {"snoozed_until": until, "days": days,
                "note": "Recordatorio aplazado. La guía sigue en "
                        "Copias cuando quieras; nada se ha creado ni "
                        "confirmado."}

    # -- salud -----------------------------------------------------------
    def _battery(self) -> dict:
        base = self.sys_root / "class" / "power_supply"
        try:
            entries = sorted(base.iterdir()) if base.is_dir() else []
        except OSError:
            entries = []
        for entry in entries:
            kind = (_read_text(entry / "type") or "").lower()
            capacity = _read_text(entry / "capacity")
            if capacity is None or (kind and kind != "battery"):
                continue
            try:
                percent = max(0, min(100, int(capacity)))
            except ValueError:
                continue
            status = _read_text(entry / "status") or ""
            temp_raw = _read_text(entry / "temp")
            temp_c = None
            if temp_raw and temp_raw.lstrip("-").isdigit():
                temp_c = int(temp_raw) / 10.0
            return {"percent": percent,
                    "charging": status in ("Charging", "Full"),
                    "status": status or None,
                    "temperature_c": temp_c, "source": "sysfs"}
        # Termux:API si está instalado (caché en handlers para el
        # panel; aquí una lectura por consulta de fiabilidad basta).
        exe = shutil.which("termux-battery-status")
        if exe:
            try:
                import subprocess
                out = subprocess.run([exe], capture_output=True,
                                     text=True, timeout=3)
                data = json.loads(out.stdout or "{}")
                if isinstance(data.get("percentage"), (int, float)):
                    temp = data.get("temperature")
                    return {
                        "percent": int(data["percentage"]),
                        "charging": str(data.get("status", "")).upper()
                        in ("CHARGING", "FULL"),
                        "status": data.get("status"),
                        "temperature_c": (float(temp)
                                          if isinstance(temp, (int, float))
                                          else None),
                        "source": "termux-api"}
            except Exception:
                pass
        return {"percent": None, "charging": None, "status": None,
                "temperature_c": None, "source": None}

    def _thermal(self) -> dict:
        zones = []
        base = self.sys_root / "class" / "thermal"
        try:
            entries = sorted(base.glob("thermal_zone*")) \
                if base.is_dir() else []
        except OSError:
            entries = []
        for zone in entries[:16]:
            raw = _read_text(zone / "temp")
            if raw and raw.lstrip("-").isdigit():
                value = int(raw)
                zones.append({
                    "zone": zone.name,
                    "type": _read_text(zone / "type"),
                    "temperature_c": round(
                        value / 1000.0 if abs(value) > 200
                        else float(value), 1)})
        hottest = max((z["temperature_c"] for z in zones), default=None)
        return {"zones": zones, "hottest_c": hottest}

    def _memory(self) -> dict:
        info = {}
        for line in (_read_text(self.proc_root / "meminfo") or "").splitlines():
            key, _, rest = line.partition(":")
            if key in ("MemTotal", "MemAvailable") and rest.split():
                try:
                    info[key] = int(rest.split()[0]) * 1024
                except ValueError:
                    pass
        return {"total_bytes": info.get("MemTotal"),
                "available_bytes": info.get("MemAvailable")}

    def health(self) -> dict:
        disk = self.storage.disk_usage()
        stats = self.stats.stats() if self.stats is not None else {}
        db_path = self.config.db_path
        wal_path = Path(str(db_path) + "-wal")
        uptime_raw = _read_text(self.proc_root / "uptime")
        uptime = None
        if uptime_raw:
            try:
                uptime = float(uptime_raw.split()[0])
            except (ValueError, IndexError):
                pass
        load = None
        try:
            load = [round(v, 2) for v in os.getloadavg()]
        except (OSError, AttributeError):
            pass
        return {
            "battery": self._battery(),
            "thermal": self._thermal(),
            "memory": self._memory(),
            "load_average": load,
            "cpu_count": os.cpu_count(),
            "uptime_seconds": uptime,
            "storage": {
                "disk_total_bytes": disk.total,
                "disk_free_bytes": disk.free,
                "disk_free_ratio": round(disk.free / disk.total, 4)
                if disk.total else None,
                "quota_bytes": self.config.quota_bytes,
                "physical_bytes": stats.get("physical_bytes"),
                "quota_used_ratio": stats.get("quota_used_ratio"),
                "unbacked_bytes": stats.get("unbacked_bytes"),
                "backup_threshold_bytes":
                    self.config.backup_threshold_bytes,
                "db_bytes": db_path.stat().st_size
                if db_path.is_file() else 0,
                "wal_bytes": wal_path.stat().st_size
                if wal_path.is_file() else 0,
            },
            "note": "null = el sistema no lo expone a Termux/sin "
                    "root; nunca se inventa un valor.",
        }

    # -- integridad ------------------------------------------------------
    def _referenced_objects(self, conn) -> list[dict]:
        rows = conn.execute(
            """SELECT sha256, MAX(size) AS size,
                      MIN(object_path) AS object_path,
                      COUNT(*) AS refs FROM (
                 SELECT sha256, size, object_path FROM files
                 UNION ALL
                 SELECT sha256, size, object_path FROM file_versions
               ) GROUP BY sha256 ORDER BY sha256""").fetchall()
        return [dict(r) for r in rows]

    def _check_manifests(self, conn, *, full: bool) -> dict:
        rows = conn.execute(
            "SELECT * FROM backups ORDER BY created_at DESC, id DESC"
        ).fetchall()
        checked = ok = 0
        problems = []
        # Ligero: solo los paquetes recientes presentes; completo:
        # todos los presentes con hash del paquete entero.
        limit = None if full else 5
        for row in rows:
            path = Path(row["package_path"])
            if not path.is_file():
                if row["confirmed_at"] is None:
                    problems.append({"backup_id": row["id"],
                                     "problem": "package_missing"})
                continue
            if limit is not None and checked >= limit:
                break
            checked += 1
            problem = None
            if path.stat().st_size != row["size"]:
                problem = "size_mismatch"
            elif full and self.storage.sha256_file(path) \
                    != row["package_sha256"]:
                problem = "package_sha256_mismatch"
            else:
                try:
                    manifest = self._read_manifest(path)
                    if manifest.get("backup_id") != row["id"]:
                        problem = "manifest_backup_id_mismatch"
                except Exception:
                    problem = "manifest_unreadable"
            if problem:
                problems.append({"backup_id": row["id"],
                                 "problem": problem})
            else:
                ok += 1
        return {"checked": checked, "ok": ok,
                "problems": problems[:20],
                "total_packages": len(rows)}

    @staticmethod
    def _read_manifest(package_path: Path) -> dict:
        with tarfile.open(package_path, "r:gz") as tar:
            for member in tar:
                if member.name == "manifest.json" and member.isfile():
                    payload = tar.extractfile(member).read()
                    manifest = json.loads(payload.decode("utf-8"))
                    if not isinstance(manifest, dict) or \
                            manifest.get("format") != \
                            "redmi-drive-backup-v1":
                        raise ValueError("formato no válido")
                    return manifest
        raise ValueError("sin manifest.json")

    def run_integrity(self, payload: dict | None = None, *,
                      ip: str = "", auth=None) -> dict:
        payload = payload or {}
        mode = payload.get("mode", "sample")
        if mode not in ("quick", "sample", "full"):
            raise ValidationError("mode debe ser quick|sample|full")
        started = self._now()
        with self.db.connect() as conn:
            settings = self._settings_dict(self._settings_row(conn))
            objects = self._referenced_objects(conn)
            # BD: quick_check en ligero, integrity_check en completo.
            pragma = "integrity_check" if mode == "full" \
                else "quick_check"
            db_rows = [r[0] for r in conn.execute(f"PRAGMA {pragma}")]
            db_ok = db_rows == ["ok"]
            fk_rows = conn.execute("PRAGMA foreign_key_check").fetchall()
            manifests = self._check_manifests(conn, full=mode == "full")
        # Selección: quick = existencia/tamaño de todos; sample =
        # hash de una ventana rotativa (cursor = último sha revisado,
        # así cada pasada avanza y en N pasadas se cubre todo);
        # full = hash de todos.
        cursor = settings["integrity_cursor"]
        if mode == "sample" and objects:
            after = [o for o in objects if o["sha256"] > cursor]
            before = [o for o in objects if o["sha256"] <= cursor]
            window = (after + before)[:settings["integrity_sample_objects"]]
        else:
            window = objects
        missing, corrupt, size_mismatch = [], [], []
        checked_bytes = 0
        checked = []
        for obj in window:
            # Muestra acotada también por bytes: 64 fotos grandes
            # no deben convertir la consulta de estado en minutos
            # de hash en un móvil antiguo. El cursor solo avanza
            # por lo realmente comprobado.
            if mode == "sample" and len(checked) >= 8 \
                    and checked_bytes >= 256 * 1024**2:
                break
            checked.append(obj)
            path = Path(obj["object_path"])
            if not path.is_file():
                # Ruta canónica por sha como respaldo (migraciones).
                canonical = self.storage.object_path_for(obj["sha256"])
                path = canonical if canonical.is_file() else path
            if not path.is_file():
                missing.append(obj["sha256"])
                continue
            if path.stat().st_size != obj["size"]:
                size_mismatch.append(obj["sha256"])
                continue
            if mode in ("sample", "full"):
                if self.storage.sha256_file(path) != obj["sha256"]:
                    corrupt.append(obj["sha256"])
                    continue
            checked_bytes += obj["size"]
        # Huérfanos físicos (solo conteo acotado, nunca se borran).
        referenced = {o["sha256"] for o in objects}
        orphans = 0
        try:
            for entry in self.config.objects_dir.rglob("*"):
                if entry.is_file() and _is_sha(entry.name) \
                        and entry.name not in referenced:
                    orphans += 1
                    if orphans >= 10000:
                        break
        except OSError:
            pass
        problems = (len(missing) + len(corrupt) + len(size_mismatch)
                    + len(manifests["problems"])
                    + (0 if db_ok else 1) + len(fk_rows))
        status = "ok" if problems == 0 else "problems"
        finished = self._now()
        next_due = finished + settings["integrity_interval_days"] * DAY
        new_cursor = checked[-1]["sha256"] if mode == "sample" and checked \
            else cursor
        detail = {
            "db_check": pragma, "db_ok": db_ok,
            "db_messages": db_rows[:5] if not db_ok else [],
            "foreign_key_violations": len(fk_rows),
            "missing": missing[:20], "corrupt": corrupt[:20],
            "size_mismatch": size_mismatch[:20],
            "orphan_objects_capped": orphans,
            "manifests": manifests,
            "referenced_objects": len(objects),
            "cursor_after": new_cursor,
        }
        run_id = str(uuid.uuid4())
        with self.db.connect() as conn:
            self._settings_row(conn)
            conn.execute(
                """INSERT INTO integrity_runs(
                     id, mode, status, started_at, finished_at,
                     checked_objects, checked_bytes, missing_count,
                     corrupt_count, detail_json)
                   VALUES(?,?,?,?,?,?,?,?,?,?)""",
                (run_id, mode, status, started, finished, len(checked),
                 checked_bytes, len(missing),
                 len(corrupt) + len(size_mismatch),
                 json.dumps(detail)))
            conn.execute(
                "UPDATE reliability_settings SET "
                "next_integrity_due_at=?, integrity_cursor=?, "
                "updated_at=? WHERE id=1",
                (next_due, new_cursor, finished))
            self._audit(conn, "integrity_run",
                        device_id=getattr(auth, "device_id", None), ip=ip)
        return {
            "run_id": run_id, "mode": mode, "status": status,
            "started_at": started, "finished_at": finished,
            "checked_objects": len(checked),
            "checked_bytes": checked_bytes,
            "referenced_objects": len(objects),
            "missing_count": len(missing),
            "corrupt_count": len(corrupt) + len(size_mismatch),
            "next_due_at": next_due, **detail,
            "note": "Solo diagnóstico: no se ha borrado ni reparado "
                    "nada. Un objeto corrupto/ausente se recupera "
                    "desde la copia externa, no se inventa.",
        }

    def _last_integrity(self, conn) -> dict | None:
        row = conn.execute(
            "SELECT * FROM integrity_runs ORDER BY finished_at DESC, "
            "rowid DESC LIMIT 1").fetchone()
        if row is None:
            return None
        try:
            detail = json.loads(row["detail_json"] or "{}")
        except ValueError:
            detail = {}
        return {"run_id": row["id"], "mode": row["mode"],
                "status": row["status"],
                "finished_at": row["finished_at"],
                "checked_objects": row["checked_objects"],
                "checked_bytes": row["checked_bytes"],
                "missing_count": row["missing_count"],
                "corrupt_count": row["corrupt_count"],
                "detail": detail}

    # -- restauración ensayada -------------------------------------------
    def restore_rehearsal(self, backup_id: str, *, ip: str = "",
                          auth=None) -> dict:
        with self.db.connect() as conn:
            row = conn.execute("SELECT * FROM backups WHERE id=?",
                               (backup_id,)).fetchone()
            live_shas = {r[0] for r in conn.execute(
                "SELECT DISTINCT sha256 FROM files "
                "WHERE deleted_at IS NULL")}
        if row is None:
            raise NotFoundError("Backup no encontrado",
                                code="backup_not_found")
        path = Path(row["package_path"])
        if not path.is_file():
            raise ConflictError(
                "El paquete ya no está en el servidor; no se puede "
                "ensayar", code="backup_package_missing",
                backup=backup_to_dict(row))
        if path.stat().st_size != row["size"] or \
                self.storage.sha256_file(path) != row["package_sha256"]:
            raise UnprocessableError(
                "SHA-256/tamaño del paquete no coincide; ensayo "
                "detenido", code="backup_package_corrupt",
                backup=backup_to_dict(row))
        manifest = None
        object_hashes: dict[str, tuple[str, int]] = {}
        derivative_hashes: dict[str, tuple[str, int]] = {}
        catalog_info = None
        # Temporal real pero mínimo: solo el catálogo se extrae (los
        # objetos se verifican en streaming sin duplicar gigabytes
        # en el móvil servidor). Se borra al salir, pase lo que pase.
        with tempfile.TemporaryDirectory(
                prefix="neststore-rehearsal-") as tmp:
            tmp_dir = Path(tmp)
            with tarfile.open(path, "r:gz") as tar:
                for member in tar:
                    name = member.name
                    if name.startswith("/") or ".." in Path(name).parts \
                            or member.issym() or member.islnk() \
                            or member.isdev():
                        raise UnprocessableError(
                            f"Entrada insegura en el paquete: {name}",
                            code="backup_unsafe_entry")
                    if not member.isfile():
                        continue
                    handle = tar.extractfile(member)
                    if name == "manifest.json":
                        manifest = json.loads(handle.read().decode())
                    elif name == "catalog.sqlite3":
                        target = tmp_dir / "catalog.sqlite3"
                        with open(target, "wb") as out:
                            shutil.copyfileobj(handle, out,
                                               length=1024 * 1024)
                        catalog_info = self._inspect_catalog(target)
                    elif name.startswith("objects/"):
                        object_hashes[Path(name).name] = \
                            _sha256_stream(handle)
                    elif name.startswith("derivatives/"):
                        derivative_hashes[name] = _sha256_stream(handle)
                    else:
                        # README y futuros metadatos: se drenan sin
                        # guardar; entradas desconocidas no se
                        # extraen jamás.
                        _sha256_stream(handle)
            if not manifest or manifest.get("format") != \
                    "redmi-drive-backup-v1":
                raise UnprocessableError("Manifiesto no válido",
                                         code="backup_manifest_invalid")
            files = manifest.get("files") or []
            versions = manifest.get("versions") or []
            expected = {}
            for item in files + versions:
                expected[item["sha256"]] = int(item["size"])
            missing, corrupt = [], []
            for sha, size in expected.items():
                got = object_hashes.get(sha)
                if got is None:
                    missing.append(sha)
                elif got != (sha, size):
                    corrupt.append(sha)
            deriv_expected = {d["path"]: (d["sha256"], int(d["size"]))
                              for d in manifest.get("derivatives") or []}
            deriv_bad = [p for p, want in deriv_expected.items()
                         if derivative_hashes.get(p) != want]
            collisions = [f["name"] for f in files
                          if f["sha256"] in live_shas]
            verified = (not missing and not corrupt and not deriv_bad
                        and catalog_info is not None
                        and catalog_info["integrity_ok"]
                        and not catalog_info["secret_tables"])
            with self.db.connect() as conn:
                self._audit(conn, "restore_rehearsal",
                            device_id=getattr(auth, "device_id", None),
                            ip=ip)
            return {
                "backup_id": backup_id, "rehearsal": True,
                "dry_run": True, "verified": verified,
                "files": len(files), "versions": len(versions),
                "bytes": sum(int(f["size"]) for f in files),
                "objects_in_package": len(object_hashes),
                "objects_verified": len(expected) - len(missing)
                - len(corrupt),
                "missing_objects": missing[:20],
                "corrupt_objects": corrupt[:20],
                "derivatives_verified": len(deriv_expected)
                - len(deriv_bad),
                "derivatives_bad": deriv_bad[:20],
                "catalog": catalog_info,
                "already_present": len(collisions),
                "would_create": len(files) - len(collisions),
                "albums": len(manifest.get("albums") or []),
                "destination": "temporal vacío (solo catálogo "
                               "extraído y borrado; objetos "
                               "verificados en streaming). Los datos "
                               "reales no se han tocado.",
                "next_step": "Restaurar de verdad en un servidor "
                             "nuevo: tools/restore_backup.py "
                             "<paquetes en orden> --dest <directorio "
                             "vacío>; después re-emparejar.",
            }

    @staticmethod
    def _inspect_catalog(path: Path) -> dict:
        conn = sqlite3.connect(f"file:{path}?mode=ro", uri=True)
        try:
            integrity = [r[0] for r in conn.execute(
                "PRAGMA integrity_check")]
            tables = {r[0] for r in conn.execute(
                "SELECT name FROM sqlite_master WHERE type='table'")}
            secret_tables = sorted(tables & {
                "devices", "audit_log", "shares", "guests",
                "device_profiles", "backup_schedule"})
            counts = {}
            for table in ("files", "folders", "albums", "backups"):
                if table in tables:
                    counts[table] = conn.execute(
                        f"SELECT COUNT(*) FROM {table}").fetchone()[0]
            return {"integrity_ok": integrity == ["ok"],
                    "counts": counts,
                    "secret_tables": secret_tables}
        finally:
            conn.close()

    # -- migración entre servidores ---------------------------------------
    def migration_export(self) -> dict:
        with self.db.connect() as conn:
            objects = self._referenced_objects(conn)
            counts = {
                "live_files": conn.execute(
                    "SELECT COUNT(*) FROM files WHERE deleted_at "
                    "IS NULL").fetchone()[0],
                "trashed_files": conn.execute(
                    "SELECT COUNT(*) FROM files WHERE deleted_at "
                    "IS NOT NULL").fetchone()[0],
                "folders": conn.execute(
                    "SELECT COUNT(*) FROM folders WHERE deleted_at "
                    "IS NULL").fetchone()[0],
                "albums": conn.execute(
                    "SELECT COUNT(*) FROM albums").fetchone()[0],
            }
            schema = conn.execute(
                "SELECT MAX(version) FROM schema_migrations"
            ).fetchone()[0]
            packages = [backup_to_dict(r) for r in conn.execute(
                "SELECT * FROM backups ORDER BY created_at, id")]
        digest = hashlib.sha256()
        for obj in objects:
            digest.update(f"{obj['sha256']}:{obj['size']}\n".encode())
        return {
            "format": "neststore-migration-v1",
            "exported_at": self._now(),
            "server_version": __version__,
            "schema_version": schema,
            "counts": counts,
            "objects": len(objects),
            "objects_bytes": sum(o["size"] for o in objects),
            "objects_digest": digest.hexdigest(),
            # Lista de hashes (no son secretos: son el contenido
            # direccionado) para verificar una importación sin
            # confiar en conteos.
            "object_hashes": [o["sha256"] for o in objects],
            "backup_chain": [{
                "id": p["id"], "filename": p["filename"],
                "sha256": p["sha256"], "size": p["size"],
                "file_count": p["file_count"],
                "confirmed": p["confirmed"],
                "encrypted_sha256": p["encrypted_sha256"],
            } for p in packages],
            "contains_secret": False,
            "steps": [
                "1. En el servidor nuevo instala NestStore y deja un "
                "directorio de datos vacío.",
                "2. Copia TODOS los paquetes confirmados en orden y "
                "restaura con tools/restore_backup.py --dest <vacío> "
                "(o tools/migrate_import.py para un directorio de "
                "datos, sin archivos de identidad ni frase).",
                "3. Arranca el destino: identidad y frase nuevas; "
                "re-empareja cada dispositivo.",
                "4. Verifica con POST "
                "/api/reliability/migration/import/verify pegando "
                "este manifiesto: digest y hashes deben coincidir.",
                "5. Solo tras verificar, retira el origen. El origen "
                "no se borra en ningún paso automático.",
            ],
        }

    def migration_import_verify(self, payload: dict) -> dict:
        manifest = (payload or {}).get("manifest") or payload or {}
        if not isinstance(manifest, dict) or manifest.get("format") \
                != "neststore-migration-v1":
            raise ValidationError(
                "Manifiesto de migración no válido "
                "(format=neststore-migration-v1)")
        hashes = manifest.get("object_hashes") or []
        if not isinstance(hashes, list) or len(hashes) > 200000 \
                or not all(_is_sha(h) for h in hashes):
            raise ValidationError("object_hashes no válido")
        current = self.migration_export()
        expected = set(hashes)
        present = set(current["object_hashes"])
        missing = sorted(expected - present)
        extra = sorted(present - expected)
        digest_match = manifest.get("objects_digest") == \
            current["objects_digest"]
        return {
            "dry_run": True, "verified": not missing and digest_match,
            "digest_match": digest_match,
            "expected_objects": len(expected),
            "present_objects": len(present & expected),
            "missing_objects": missing[:50],
            "missing_count": len(missing),
            "extra_objects_count": len(extra),
            "counts_expected": manifest.get("counts"),
            "counts_current": current["counts"],
            "note": "Verificación en seco: no se ha importado, "
                    "borrado ni sobrescrito nada.",
        }

    # -- expansión SD/USB --------------------------------------------------
    def _expansion_candidates_list(self) -> list[Path]:
        if self._expansion_candidates is not None:
            return list(self._expansion_candidates)
        candidates: list[Path] = []
        for raw in os.environ.get("DRIVE_EXPANSION_DIRS", "").split(":"):
            if raw.strip():
                candidates.append(Path(raw.strip()).expanduser())
        home = Path.home()
        candidates += [
            home / "storage" / "external-1",
            home / "storage" / "shared",
            Path("/storage/emulated/0"),
        ]
        for base in (Path("/storage"), Path("/mnt/media_rw")):
            try:
                if base.is_dir():
                    candidates += sorted(
                        p for p in base.iterdir()
                        if p.name not in ("emulated", "self"))
            except OSError:
                pass
        seen, out = set(), []
        for path in candidates:
            key = str(path)
            if key not in seen:
                seen.add(key)
                out.append(path)
        return out

    def expansion_status(self) -> dict:
        volumes = []
        data_real = self.config.data_dir.resolve()
        for path in self._expansion_candidates_list():
            if not path.is_dir():
                continue
            try:
                usage = shutil.disk_usage(path)
            except OSError:
                continue
            # Reserva prudente: 2 GiB o el 10% (lo mayor) fuera de
            # la cuota recomendada; la SD se puede retirar/llenar.
            reserve = max(2 * 1024**3, usage.total // 10)
            recommended = max(0, usage.free - reserve)
            try:
                is_current = data_real == path.resolve() or \
                    path.resolve() in data_real.parents
            except OSError:
                is_current = False
            volumes.append({
                "label": path.name or str(path),
                # Ruta solo como etiqueta local para el dueño
                # autenticado; no contiene secretos.
                "path": str(path),
                "total_bytes": usage.total,
                "free_bytes": usage.free,
                "writable": os.access(path, os.W_OK),
                "recommended_quota_bytes": recommended,
                "contains_current_data": is_current,
            })
        with self.db.connect() as conn:
            settings = self._settings_dict(self._settings_row(conn))
        return {
            "volumes": volumes,
            "planned_quota_bytes":
                settings["expansion_planned_quota_bytes"],
            "current_quota_bytes": self.config.quota_bytes,
            "note": "Detección y plan: no se mueve ningún dato ni se "
                    "cambia la cuota en caliente. En Android sin "
                    "root, Termux solo ve la SD si se le concede "
                    "acceso (termux-setup-storage / SAF); una SD "
                    "extraíble no es copia externa.",
        }

    def expansion_plan(self, payload: dict | None = None) -> dict:
        payload = payload or {}
        status = self.expansion_status()
        label = payload.get("label")
        volume = None
        for candidate in status["volumes"]:
            if label is None or candidate["label"] == label \
                    or candidate["path"] == label:
                volume = candidate
                break
        if volume is None:
            raise NotFoundError(
                "Volumen de expansión no detectado",
                code="expansion_volume_not_found",
                volumes=[v["label"] for v in status["volumes"]])
        quota = payload.get("quota_bytes",
                            volume["recommended_quota_bytes"])
        if isinstance(quota, bool) or not isinstance(quota, int) \
                or quota < 0:
            raise ValidationError("quota_bytes no válido")
        if quota == 0:
            raise UnprocessableError(
                "El volumen no tiene espacio libre suficiente tras "
                "la reserva prudente; no es viable para expansión",
                code="expansion_insufficient_free",
                free_bytes=volume["free_bytes"])
        if quota > volume["free_bytes"]:
            raise UnprocessableError(
                "La cuota pedida supera el espacio libre del volumen",
                code="expansion_quota_exceeds_free",
                free_bytes=volume["free_bytes"])
        return {
            "dry_run": True, "volume": volume, "quota_bytes": quota,
            "steps": [
                "1. Haz primero una copia externa confirmada (guía "
                "de Copias): la expansión no sustituye al backup.",
                "2. Para el servidor y copia el directorio de datos "
                "COMPLETO al volumen (sin token.txt/server-id.txt "
                "si cambias también de móvil; con ellos si es el "
                "mismo servidor y quieres conservar identidad).",
                "3. Verifica la copia: manifiesto de migración "
                "(digest de objetos) y una integridad completa.",
                "4. Arranca con DRIVE_DATA_DIR=<volumen>/neststore-"
                "data y DRIVE_QUOTA_BYTES=" + str(quota) + ".",
                "5. Comprueba /health, conteo de catálogo y una "
                "descarga; solo entonces retira la copia antigua.",
                "6. No retires la SD/USB con el servidor en marcha: "
                "sin root no hay expulsión segura desde Termux.",
            ],
            "note": "Plan en seco: no se ha copiado, movido ni "
                    "borrado nada, y la cuota actual no ha cambiado.",
        }

    # -- estado completo ---------------------------------------------------
    def status(self, *, run_due_sample: bool = True) -> dict:
        now = self._now()
        with self.db.connect() as conn:
            settings = self._settings_dict(self._settings_row(conn))
            last = self._last_integrity(conn)
            ready = conn.execute(
                "SELECT * FROM backups WHERE confirmed_at IS NULL "
                "ORDER BY created_at DESC, id DESC LIMIT 1").fetchone()
            last_confirmed = conn.execute(
                "SELECT MAX(confirmed_at) m FROM backups").fetchone()["m"]
            confirmed_count = conn.execute(
                "SELECT COUNT(*) c FROM backups WHERE confirmed_at "
                "IS NOT NULL").fetchone()["c"]
        stats = self.stats.stats() if self.stats is not None else {}
        health = self.health()
        due_at = settings["next_integrity_due_at"]
        integrity_due = due_at is None or due_at <= now
        ran_now = None
        # Programación ligera oportunista: si venció y la batería/
        # temperatura no desaconsejan, una muestra acotada al
        # consultar estado (sin hilo que despierte el móvil). Si
        # no es buen momento, queda vencida y se avisa.
        battery = health["battery"]
        hottest = health["thermal"]["hottest_c"]
        bad_moment = (
            (battery["percent"] is not None
             and battery["percent"] < 25
             and battery["charging"] is False)
            or (hottest is not None and hottest >= 45))
        if run_due_sample and integrity_due and not bad_moment:
            try:
                ran_now = self.run_integrity({"mode": "sample"})
                last = {"run_id": ran_now["run_id"],
                        "mode": ran_now["mode"],
                        "status": ran_now["status"],
                        "finished_at": ran_now["finished_at"],
                        "checked_objects": ran_now["checked_objects"],
                        "checked_bytes": ran_now["checked_bytes"],
                        "missing_count": ran_now["missing_count"],
                        "corrupt_count": ran_now["corrupt_count"],
                        "detail": {}}
                due_at = ran_now["next_due_at"]
                integrity_due = False
            except Exception:
                ran_now = None  # el estado nunca debe caerse por esto
        snoozed = bool(settings["external_snooze_until"]
                       and settings["external_snooze_until"] > now)
        ready_age_days = ((now - ready["created_at"]) // DAY
                          if ready else None)
        external = {
            "first_copy_pending": confirmed_count == 0,
            "confirmed_packages": confirmed_count,
            "last_confirmed_at": last_confirmed,
            "unbacked_bytes": stats.get("unbacked_bytes"),
            "backup_threshold_bytes":
                self.config.backup_threshold_bytes,
            "backup_recommended": stats.get("backup_recommended"),
            "ready_backup": backup_to_dict(ready) if ready else None,
            "ready_age_days": ready_age_days,
            "snoozed_until": settings["external_snooze_until"]
            if snoozed else None,
            "reminder": bool(
                not snoozed and (
                    stats.get("backup_recommended")
                    or (ready is not None and ready_age_days is not None
                        and ready_age_days
                        >= settings["external_reminder_days"]))),
            "steps": [
                "1. Crear el paquete (en el servidor aún no es "
                "copia externa)",
                "2. Descargarlo verificando tamaño y SHA-256",
                "3. Copiarlo fuera de NestStore (disco/PC/nube) y "
                "comprobar que se lee allí",
                "4. Confirmar con la evidencia (tipo + SHA-256 + "
                "tamaño): sin evidencia el servidor no confirma",
                "5. (Opcional, recomendado) Ensayar la restauración "
                "en temporal y guardar también el SHA-256 del "
                "paquete fuera de NestStore",
            ],
            "note": "La primera copia no se fuerza: puedes aplazar "
                    "el recordatorio; hasta confirmarla hay una sola "
                    "copia real de lo no respaldado.",
        }
        alerts, recommendations = self._alerts(
            health=health, stats=stats, external=external,
            last=last, integrity_due=integrity_due,
            settings=settings)
        return {
            "server_version": __version__,
            "settings": settings,
            "external_copy": external,
            "integrity": {
                "last_run": last,
                "next_due_at": due_at,
                "due": integrity_due,
                "ran_now": bool(ran_now),
                "interval_days": settings["integrity_interval_days"],
                "sample_objects": settings["integrity_sample_objects"],
            },
            "health": health,
            "alerts": alerts if settings["health_alerts_enabled"]
            else [],
            "recommendations": recommendations,
            "expansion": self.expansion_status(),
            "migration": {
                "export_path": "/api/reliability/migration/export",
                "verify_path":
                    "/api/reliability/migration/import/verify",
                "contains_secret": False,
                "single_node_verified": True,
                "note": "Un nodo basta: migrar = manifiesto sin "
                        "secretos + paquetes verificados + "
                        "re-emparejar; el origen no se borra solo.",
            },
            # Bloque E fase 4 (1.33.0): publicación local guiada.
            # Nada de esto crea cuentas ni sube a un remoto. Licencia
            # Apache-2.0 elegida por el autor; firma/remoto pendientes.
            "publication": {
                "local_only": True,
                "remote": None,
                "remote_note": "Sin remoto Git: no se ha subido "
                               "nada; crear el remoto es decisión "
                               "manual posterior.",
                "license": {
                    "status": "chosen",
                    "spdx": "Apache-2.0",
                    "recommended": "Apache-2.0",
                    "imposed": True,
                    "note": "Licencia Apache-2.0 elegida por el "
                            "autor; texto oficial en LICENSE y "
                            "titular en NOTICE.",
                },
                "release_signing": {
                    "prepared": True,
                    "keystore_in_repo": False,
                    "secret_in_repo": False,
                    "note": "Firma release preparada vía keystore "
                            "externo (variables NESTSTORE_*); sin "
                            "keystore no hay APK/AAB publicable y "
                            "cambiar de firma rompe la actualización "
                            "de instalaciones previas.",
                },
                "beta": {
                    "guide": "docs/beta.md",
                    "note": "Beta con hardware variado y guía para "
                            "no técnicos antes de publicación abierta.",
                },
                "checksums": "SHA256SUMS junto a cada release local; "
                             "verifica el SHA-256 antes de instalar.",
            },
            "restore": {
                "rehearsal_path":
                    "/api/backups/{id}/restore-rehearsal",
                "temporal_only": True,
                "single_node_steps": [
                    "Ensaya en temporal (no toca datos reales)",
                    "Restaura todos los paquetes confirmados en "
                    "orden con tools/restore_backup.py --verify-only",
                    "Arranca un servidor temporal sobre el destino "
                    "y comprueba health/catálogo antes de usarlo",
                ],
                "cluster_steps": [
                    "Con réplicas, apaga un nodo temporal y lee la "
                    "biblioteca desde el otro",
                    "Repara/rebalancea y verifica réplicas "
                    "deseadas/presentes en el mapa de nodos",
                    "El clúster no sustituye la copia externa",
                ],
            },
        }

    def _alerts(self, *, health, stats, external, last,
                integrity_due, settings):
        alerts, recommendations = [], []

        def alert(level, code, message, action):
            alerts.append({"level": level, "code": code,
                           "message": message, "action": action})
            recommendations.append({"priority": level, "code": code,
                                    "text": action})

        battery = health["battery"]
        if battery["percent"] is not None and battery["percent"] < 25 \
                and battery["charging"] is False:
            alert("warning", "battery_low",
                  f"Batería al {battery['percent']}% sin cargar",
                  "Enchufa el móvil servidor; las comprobaciones "
                  "pesadas se aplazan solas.")
        hottest = health["thermal"]["hottest_c"]
        if hottest is not None and hottest >= 55:
            alert("critical", "temperature_high",
                  f"Temperatura {hottest} °C",
                  "Ventila/aleja el móvil de fuentes de calor y "
                  "revisa que no esté cargando bajo carga.")
        elif hottest is not None and hottest >= 45:
            alert("warning", "temperature_warm",
                  f"Temperatura {hottest} °C",
                  "Vigila la ventilación del móvil servidor.")
        storage = health["storage"]
        free_ratio = storage["disk_free_ratio"]
        if storage["disk_free_bytes"] < 2 * 1024**3 or \
                (free_ratio is not None and free_ratio < 0.10):
            alert("warning", "disk_low",
                  "Poco espacio libre en el móvil servidor",
                  "Haz copia externa y libera espacio con la "
                  "herramienta segura (nada se borra solo).")
        quota_ratio = storage["quota_used_ratio"] or 0
        if quota_ratio >= 0.95:
            alert("critical", "quota_full",
                  "Cuota casi llena",
                  "Copia externa confirmada y después libera "
                  "espacio o amplía con SD/USB (plan en Fiabilidad).")
        elif quota_ratio >= 0.80:
            alert("warning", "quota_high",
                  "Cuota por encima del 80%",
                  "Prepara copia externa; valora expansión SD/USB.")
        if external["reminder"]:
            alert("warning", "external_copy_pending",
                  "Copia externa pendiente",
                  "Sigue la guía de Copias (crear → descargar "
                  "verificado → fuera → confirmar con evidencia) o "
                  "aplaza el recordatorio.")
        elif external["first_copy_pending"] and \
                (external["unbacked_bytes"] or 0) > 0:
            recommendations.append({
                "priority": "info", "code": "first_external_copy",
                "text": "Aún no hay copia externa confirmada. Sin "
                        "prisa ni obligación: cuando quieras, la "
                        "guía de Copias lo hace en 4 pasos."})
        if last is not None and last["status"] != "ok":
            alert("critical", "integrity_problems",
                  "La última integridad encontró problemas",
                  "Revisa el detalle (ausentes/corruptos) y "
                  "recupera desde la copia externa; no borres nada "
                  "a ciegas.")
        elif integrity_due:
            alert("info", "integrity_due",
                  "Comprobación de integridad vencida",
                  "Se ejecutará una muestra acotada al consultar "
                  "Fiabilidad con batería/temperatura adecuadas, "
                  "o lánzala manualmente.")
        if not recommendations:
            recommendations.append({
                "priority": "info", "code": "all_good",
                "text": "Sin acciones pendientes de fiabilidad."})
        order = {"critical": 0, "warning": 1, "info": 2}
        alerts.sort(key=lambda a: order.get(a["level"], 3))
        recommendations.sort(key=lambda r: order.get(r["priority"], 3))
        return alerts, recommendations
