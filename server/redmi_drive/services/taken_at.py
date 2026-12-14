"""Reconcile del cliente y backfill local de ``taken_at`` (1.10.1).

Dos vías, misma regla de prioridad (``redmi_drive.taken_at``): una
fuente solo sustituye a otra de prioridad estrictamente menor.

- ``reconcile``: el cliente declara por SHA-256 la fecha que conoce
  (``mediastore`` o ``date_modified``); se aplica a todas las filas de
  ese contenido (vivas y papelera: al restaurar conserva su fecha).
- ``backfill``: escaneo local de los originales ya almacenados
  (EXIF/contenedor/PDF/nombre), agrupado por SHA-256 para parsear cada
  objeto una vez por pasada, por lotes con cursor reanudable e
  idempotente. Nunca modifica los originales.
"""
from __future__ import annotations

from pathlib import Path

from ..db import Database
from ..errors import ValidationError
from ..repositories import FileRepository
from ..taken_at import (RECONCILE_TAKEN_SOURCES, candidate_priority,
                        effective_taken_source, extract_filename_taken_at,
                        extract_taken_at, should_replace,
                        taken_source_priority)
from ..validation import is_valid_taken_at, now_ts, validate_sha256

MAX_RECONCILE_ITEMS = 500


def _row_value(row, key):
    try:
        return row[key]
    except (KeyError, IndexError):
        return None


class TakenAtService:
    def __init__(self, db: Database, files: FileRepository, audit=None):
        self.db = db
        self.files = files
        self.audit = audit

    # -- Reconcile del cliente -----------------------------------------
    def reconcile(self, payload: dict, *, auth=None, ip: str = "") -> dict:
        """``POST /api/files/taken-at/reconcile`` (scope drive).

        Cuerpo ``{"items":[{"sha256","taken_at","source"}]}`` con
        ``source`` en ``mediastore|date_modified``, máximo 500 items.
        Respuesta por item enviado: ``matched`` (el SHA existe en el
        catálogo) + ``unknown`` = items; ``updated`` (alguna fila
        mejoró) + ``skipped`` (fuente actual >=, misma fecha o fecha
        fuera de rango 1990..ahora+48h) = ``matched``. Errores
        estructurales (items no lista, >500, SHA mal formado,
        taken_at no entero, source no admitida) -> 400 sin efecto.
        Transaccional e idempotente; auditoría con conteos.
        """
        items = self._validate_items(payload)
        matched = updated = skipped = unknown = 0
        ts = now_ts()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            for sha256, taken_at, source in items:
                rows = self.files.list_by_sha(conn, sha256)
                if not rows:
                    unknown += 1
                    continue
                matched += 1
                if not is_valid_taken_at(taken_at, now=ts):
                    skipped += 1
                    continue
                changed = 0
                for row in rows:
                    if should_replace(_row_value(row, "taken_at"),
                                      _row_value(row, "taken_source"),
                                      taken_at, source):
                        changed += self.files.update_taken_at(
                            conn, row["id"], taken_at, source, ts)
                if changed:
                    updated += 1
                else:
                    skipped += 1
            if self.audit is not None and updated:
                self.audit.record(
                    conn, event="taken_at_reconcile",
                    device_id=getattr(auth, "device_id", None),
                    ip=ip or None,
                    detail=(f"items={len(items)} matched={matched} "
                            f"updated={updated} skipped={skipped} "
                            f"unknown={unknown}"),
                    created_at=ts)
        return {"matched": matched, "updated": updated,
                "skipped": skipped, "unknown": unknown}

    @staticmethod
    def _validate_items(payload) -> list[tuple[str, int, str]]:
        if not isinstance(payload, dict) or not isinstance(
                payload.get("items"), list):
            raise ValidationError(
                'Cuerpo esperado: {"items":[{"sha256","taken_at","source"}]}',
                code="invalid_items")
        raw_items = payload["items"]
        if len(raw_items) > MAX_RECONCILE_ITEMS:
            raise ValidationError(
                f"items admite como máximo {MAX_RECONCILE_ITEMS} entradas",
                code="too_many_items")
        items = []
        for raw in raw_items:
            if not isinstance(raw, dict):
                raise ValidationError("Cada item debe ser un objeto",
                                      code="invalid_items")
            sha256 = validate_sha256(raw.get("sha256", ""))
            if len(sha256) != 64:
                raise ValidationError("sha256 debe ser 64 caracteres hex",
                                      code="invalid_sha256")
            taken_at = raw.get("taken_at")
            if isinstance(taken_at, bool) or not isinstance(taken_at, int):
                raise ValidationError(
                    "taken_at debe ser segundos epoch (entero)",
                    code="invalid_taken_at")
            source = raw.get("source")
            if source not in RECONCILE_TAKEN_SOURCES:
                raise ValidationError(
                    "source debe ser mediastore o date_modified",
                    code="invalid_source")
            items.append((sha256, taken_at, source))
        return items

    # -- Backfill local --------------------------------------------------
    def backfill(self, *, limit: int | None = None,
                 after_id: str | None = None, dry_run: bool = False,
                 batch_size: int = 200, examples_limit: int = 10,
                 now: int | None = None) -> dict:
        """Escanea filas ``id > after_id`` en orden de id (cursor
        reanudable: ``next_after_id`` del informe) hasta ``limit``
        filas o el final, en lotes transaccionales de ``batch_size``.

        Agrupa por SHA-256 dentro de cada lote: cada objeto se parsea
        una vez por lote y el candidato (la mejor fecha ya conocida de
        una copia del mismo contenido, o la extraída del original:
        EXIF/contenedor/PDF/nombre) se aplica a las filas escaneadas
        cuya fuente sea de menor prioridad. Idempotente: repetir la
        pasada no cambia nada (todo ``skipped``). Con ``dry_run`` no
        escribe; ``updated``/``would_update`` cuentan lo que cambiaría
        y ``by_source``/``range`` reflejan el estado resultante.

        Informe: total escaneado, con/sin fecha, conteo por fuente
        efectiva, rango de fechas, actualizados/omitidos, objetos
        ausentes, ejemplos de cambios y cursor siguiente.
        """
        if limit is not None and limit <= 0:
            raise ValidationError("limit debe ser positivo")
        if batch_size <= 0:
            raise ValidationError("batch_size debe ser positivo")
        examples_limit = max(0, min(int(examples_limit), 50))
        ts = now_ts() if now is None else now
        report = {
            "dry_run": bool(dry_run),
            "total": 0,
            "with_date": 0,
            "without_date": 0,
            "by_source": {},
            "range": {"min_taken_at": None, "max_taken_at": None},
            "updated": 0,
            "would_update": 0,
            "skipped": 0,
            "no_candidate": 0,
            "missing_objects": 0,
            "examples": [],
            "next_after_id": after_id,
            "has_more": False,
        }
        cursor = after_id or ""
        remaining = limit
        while remaining is None or remaining > 0:
            take = batch_size if remaining is None \
                else min(batch_size, remaining)
            # +1 para saber si queda más sin otra consulta de conteo.
            with self.db.connect() as conn:
                rows = conn.execute(
                    """SELECT * FROM files WHERE id>?
                       ORDER BY id ASC LIMIT ?""",
                    (cursor, take + 1),
                ).fetchall()
            has_more = len(rows) > take
            rows = rows[:take]
            if not rows:
                report["has_more"] = False
                break
            self._backfill_batch(rows, report, dry_run=dry_run, ts=ts,
                                 examples_limit=examples_limit)
            cursor = rows[-1]["id"]
            report["next_after_id"] = cursor
            report["has_more"] = has_more
            if remaining is not None:
                remaining -= len(rows)
            if not has_more:
                break
        report["would_update"] = report["updated"]
        report["by_source"] = dict(sorted(report["by_source"].items()))
        return report

    def _backfill_batch(self, rows, report, *, dry_run, ts,
                        examples_limit) -> None:
        groups: dict[str, list] = {}
        for row in rows:
            groups.setdefault(row["sha256"], []).append(row)
        updates = []  # (file_id, taken_at, source)
        for sha256, group in groups.items():
            candidate = self._group_candidate(group, report, now=ts)
            for row in group:
                current_at = _row_value(row, "taken_at")
                current_source = _row_value(row, "taken_source")
                final_at, final_source = current_at, \
                    effective_taken_source(current_at, current_source)
                report["total"] += 1
                if candidate is not None and should_replace(
                        current_at, current_source, candidate[0],
                        candidate[1]):
                    updates.append((row["id"], candidate[0], candidate[1]))
                    final_at, final_source = candidate
                    report["updated"] += 1
                    if len(report["examples"]) < examples_limit:
                        report["examples"].append({
                            "id": row["id"],
                            "name": row["name"],
                            "sha256": sha256,
                            "taken_at": candidate[0],
                            "taken_source": candidate[1],
                            "previous_taken_at": current_at,
                            "previous_taken_source": effective_taken_source(
                                current_at, current_source),
                        })
                else:
                    report["skipped"] += 1
                    if candidate is None and current_at is None:
                        report["no_candidate"] += 1
                if final_at is None:
                    report["without_date"] += 1
                else:
                    report["with_date"] += 1
                    report["by_source"][final_source] = \
                        report["by_source"].get(final_source, 0) + 1
                    bounds = report["range"]
                    if bounds["min_taken_at"] is None or \
                            final_at < bounds["min_taken_at"]:
                        bounds["min_taken_at"] = final_at
                    if bounds["max_taken_at"] is None or \
                            final_at > bounds["max_taken_at"]:
                        bounds["max_taken_at"] = final_at
        if updates and not dry_run:
            with self.db.connect() as conn:
                conn.execute("BEGIN IMMEDIATE")
                for file_id, taken_at, source in updates:
                    # Revalidar contra el estado actual dentro de la
                    # transacción: un reconcile concurrente con mejor
                    # fuente entre el escaneo y la escritura manda.
                    current = conn.execute(
                        "SELECT taken_at, taken_source FROM files WHERE id=?",
                        (file_id,)).fetchone()
                    if current is not None and should_replace(
                            current["taken_at"], current["taken_source"],
                            taken_at, source):
                        self.files.update_taken_at(
                            conn, file_id, taken_at, source, ts)

    def _group_candidate(self, group, report, *, now):
        """Mejor candidato para un SHA: la mejor fecha ya conocida de
        una copia (propaga mediastore/exif a copias filename/sin fecha
        sin reparsear) o la extraída del original. En empate de
        prioridad manda la ya conocida, para que las copias del mismo
        contenido no diverjan. Si todas las copias ya tienen prioridad
        100 no se parsea el objeto."""
        best_known = None
        for row in group:
            taken_at = _row_value(row, "taken_at")
            source = _row_value(row, "taken_source")
            priority = taken_source_priority(taken_at, source)
            if taken_at is not None and priority > 0 and (
                    best_known is None
                    or priority > candidate_priority(best_known[1])):
                # capture legacy no es almacenable: propagar su fecha
                # como mediastore sería inventar procedencia; solo se
                # propaga una fuente real almacenada.
                if source in ("exif", "mediastore", "container", "pdf",
                              "date_modified", "filename"):
                    best_known = (taken_at, source)
        if all(taken_source_priority(_row_value(r, "taken_at"),
                                     _row_value(r, "taken_source")) >= 100
               for r in group):
            return best_known
        if best_known is not None and candidate_priority(best_known[1]) >= 100:
            # Nada extraíble supera prioridad 100 y en empate manda la
            # fecha ya conocida: no hace falta parsear el objeto.
            return best_known
        representative = group[0]
        object_path = representative["object_path"]
        if not object_path or not Path(object_path).is_file():
            report["missing_objects"] += 1
        # Objeto parseado una sola vez por grupo; el nombre puede
        # diferir entre copias, así que la fecha de nombre se prueba
        # con cada nombre distinto sin reparsear el original.
        extracted = extract_taken_at(
            object_path, name=representative["name"],
            mime=representative["mime"], now=now, include_filename=False)
        if extracted is None:
            for name in dict.fromkeys(r["name"] for r in group):
                epoch = extract_filename_taken_at(name, now=now)
                if epoch is not None:
                    extracted = (epoch, "filename")
                    break
        if extracted is None:
            return best_known
        if best_known is not None and candidate_priority(best_known[1]) >= \
                candidate_priority(extracted[1]):
            return best_known
        return extracted
