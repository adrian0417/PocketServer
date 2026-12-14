from __future__ import annotations

from pathlib import Path

from ..analysis import (ALGO_VERSIONS, DEFAULT_THRESHOLD, KINDS,
                        MAX_LABELS_PER_FILE, MIN_LABEL_CONFIDENCE,
                        MAX_THRESHOLD, dhash64, group_similar, hamming,
                        normalize_label, normalize_text, parse_phash,
                        phash_hex, to_signed64)
from ..db import Database
from ..errors import NotFoundError, ValidationError
from ..http.serializers import file_to_dict
from ..repositories import ActivityRepository, ShareRepository
from ..validation import now_ts, parse_int, validate_sha256

"""Análisis derivado (1.19.0, bloque C1).

Contrato con la APK (opt-in, Wi-Fi/cargando en el cliente):
- GET  /api/analysis/status            progreso por tipo
- GET  /api/analysis/pending?kind=&limit=&cursor=   trabajo (jobs)
- POST /api/analysis/results           lote idempotente de resultados
- GET  /api/cleanup/similar            grupos similares (no exactos)
- GET  /api/files/{id}/analysis        OCR + etiquetas de un archivo
- POST /api/files/{id}/auto-labels     aceptar/rechazar sugerida
- POST /api/analysis/phash/backfill    dHash desde miniaturas (Redmi)

Privacidad: nada sale de la LAN; el texto OCR y las etiquetas solo
viajan del realme a este servidor y se guardan junto al catálogo.
Ningún endpoint borra: similares propone y la papelera lógica exige
confirmación (cleanup trash_similar conservando uno del grupo).
"""

MAX_BATCH = 100
MAX_OCR_BYTES = 64 * 1024


def _first(query, key):
    values = query.get(key)
    return values[0] if values else None


class AnalysisService:
    def __init__(self, db: Database, activity=None, shares=None):
        self.db = db
        self.activity = activity or ActivityRepository(db)
        self.shares = shares or ShareRepository(db)
        # Caché de grupos similares (una entrada): agrupar 50k pHash
        # cuesta segundos en Python; la huella (conteos + max
        # updated_at) invalida en cuanto cambia catálogo o análisis.
        self._similar_cache: dict = {}

    # -- estado / progreso -------------------------------------------
    def status(self) -> dict:
        with self.db.connect() as conn:
            fts = self.db.fts_available(conn)
            total_images = conn.execute(
                """SELECT COUNT(DISTINCT sha256) c FROM files
                    WHERE deleted_at IS NULL AND mime LIKE 'image/%'"""
            ).fetchone()["c"]
            kinds = {}
            for kind in KINDS:
                row = conn.execute(
                    """SELECT
                         SUM(CASE WHEN status='done' THEN 1 ELSE 0 END)
                           AS done,
                         SUM(CASE WHEN status='error' THEN 1 ELSE 0 END)
                           AS errors
                       FROM analysis_results
                      WHERE kind=? AND algo_version=?""",
                    (kind, ALGO_VERSIONS[kind])).fetchone()
                done = row["done"] or 0
                kinds[kind] = {
                    "algo_version": ALGO_VERSIONS[kind],
                    "done": done,
                    "errors": row["errors"] or 0,
                    "pending": max(0, total_images - done),
                    "total_images": total_images,
                }
            labels = conn.execute(
                """SELECT status, COUNT(*) c FROM auto_labels
                    GROUP BY status""").fetchall()
            similar_ready = kinds["phash"]["done"]
        return {
            "fts5": fts,
            "kinds": kinds,
            "auto_labels": {r["status"]: r["c"] for r in labels},
            "similar": {
                "threshold": DEFAULT_THRESHOLD,
                "max_threshold": MAX_THRESHOLD,
                "hashed_images": similar_ready,
            },
            "privacy": "Análisis local opt-in: OCR/etiquetas se "
                       "calculan en el teléfono y solo se guardan "
                       "en este servidor LAN.",
        }

    # -- jobs: trabajo pendiente para el teléfono ---------------------
    def pending(self, query: dict) -> dict:
        kind = (_first(query, "kind") or "").strip().lower()
        if kind not in KINDS:
            raise ValidationError(
                "kind no válido (phash|ocr|labels)", code="invalid_kind")
        limit = parse_int(_first(query, "limit"), 25, minimum=1,
                          maximum=100, field="limit")
        cursor = (_first(query, "cursor") or "").strip()
        # Dos pasos (bench 50k: el representante correlacionado por
        # fila costaba 47 s): primero los sha256 pendientes en orden
        # keyset con el índice parcial de imágenes vivas, después el
        # representante solo de esa página (<=101 sha).
        with self.db.connect() as conn:
            sha_rows = conn.execute(
                """SELECT DISTINCT f.sha256 FROM files f
                    WHERE f.deleted_at IS NULL
                      AND f.mime LIKE 'image/%'
                      AND f.sha256 > ?
                      AND NOT EXISTS (
                          SELECT 1 FROM analysis_results a
                           WHERE a.sha256=f.sha256 AND a.kind=?
                             AND a.algo_version=?
                             AND (a.status='done'
                                  OR (a.status='error'
                                      AND a.attempts>=3)))
                    ORDER BY f.sha256 ASC LIMIT ?""",
                (cursor, kind, ALGO_VERSIONS[kind],
                 limit + 1)).fetchall()
            shas = [r["sha256"] for r in sha_rows]
            page_shas = shas[:limit]
            representatives = {}
            if page_shas:
                placeholders = ",".join("?" for _ in page_shas)
                for row in conn.execute(
                        f"""SELECT * FROM files
                             WHERE deleted_at IS NULL
                               AND sha256 IN ({placeholders})
                             ORDER BY favorite DESC, created_at ASC,
                                      id ASC""", page_shas):
                    representatives.setdefault(row["sha256"], row)
        page = [representatives[sha] for sha in page_shas
                if sha in representatives]
        return {
            "kind": kind,
            "algo_version": ALGO_VERSIONS[kind],
            "files": [file_to_dict(r) for r in page],
            "next_cursor": (page_shas[-1]
                            if len(shas) > limit and page_shas else None),
        }

    # -- resultados (idempotente por sha+kind+versión) ----------------
    def submit_results(self, payload: dict, *, auth=None) -> dict:
        items = payload.get("results")
        if not isinstance(items, list) or not items:
            raise ValidationError("results debe ser una lista no vacía",
                                  code="invalid_results")
        if len(items) > MAX_BATCH:
            raise ValidationError(
                f"Lote demasiado grande (máx {MAX_BATCH})",
                code="batch_too_large")
        ts = now_ts()
        device_id = getattr(auth, "device_id", None)
        accepted = rejected = 0
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            fts = self.db.fts_available(conn)
            for item in items:
                if not isinstance(item, dict):
                    rejected += 1
                    continue
                try:
                    self._submit_one(conn, item, ts, device_id, fts)
                    accepted += 1
                except (ValidationError, ValueError, TypeError):
                    rejected += 1
        return {"accepted": accepted, "rejected": rejected,
                "total": len(items)}

    def _submit_one(self, conn, item, ts, device_id, fts) -> None:
        sha = validate_sha256(item.get("sha256"))
        kind = str(item.get("kind") or "").strip().lower()
        if kind not in KINDS:
            raise ValidationError("kind no válido", code="invalid_kind")
        version = str(item.get("algo_version")
                      or ALGO_VERSIONS[kind]).strip()[:64]
        if version != ALGO_VERSIONS[kind]:
            # Versión futura/desconocida: se guarda igualmente claveada
            # por su versión (no pisa la vigente ni rompe clientes).
            pass
        status = str(item.get("status") or "done").strip().lower()
        if status not in ("done", "error"):
            raise ValidationError("status no válido",
                                  code="invalid_status")
        error = None
        phash_value = None
        body = None
        if status == "error":
            error = str(item.get("error") or "error")[:200]
        elif kind == "phash":
            parsed = parse_phash(item.get("phash"))
            if parsed is None:
                raise ValidationError("phash debe ser hex de 16",
                                      code="invalid_phash")
            phash_value = to_signed64(parsed)
        elif kind == "ocr":
            raw = item.get("text")
            if not isinstance(raw, str) or len(raw.encode()) > MAX_OCR_BYTES:
                raise ValidationError("text OCR no válido",
                                      code="invalid_ocr_text")
            body = normalize_text(raw)
        elif kind == "labels":
            labels = item.get("labels")
            if not isinstance(labels, list):
                raise ValidationError("labels debe ser lista",
                                      code="invalid_labels")
            self._store_labels(conn, sha, labels, version, ts)
        conn.execute(
            """INSERT INTO analysis_results(
                   sha256, kind, algo_version, status, phash, body,
                   error, attempts, device_id, updated_at)
               VALUES(?,?,?,?,?,?,?,?,?,?)
               ON CONFLICT(sha256, kind, algo_version) DO UPDATE SET
                   status=excluded.status, phash=excluded.phash,
                   body=excluded.body, error=excluded.error,
                   attempts=CASE WHEN excluded.status='error'
                                 THEN analysis_results.attempts+1
                                 ELSE 0 END,
                   device_id=excluded.device_id,
                   updated_at=excluded.updated_at""",
            (sha, kind, version, status, phash_value, body, error,
             1 if status == "error" else 0, device_id, ts))
        if kind == "ocr" and fts:
            conn.execute(
                "DELETE FROM analysis_fts WHERE sha256=? AND kind='ocr'",
                (sha,))
            if status == "done" and body:
                conn.execute(
                    "INSERT INTO analysis_fts(sha256, kind, body) "
                    "VALUES(?, 'ocr', ?)", (sha, body))

    def _store_labels(self, conn, sha, labels, source, ts) -> None:
        kept = 0
        seen = set()
        for entry in labels:
            if kept >= MAX_LABELS_PER_FILE:
                break
            if isinstance(entry, dict):
                raw_label = entry.get("label")
                try:
                    confidence = float(entry.get("confidence") or 0)
                except (TypeError, ValueError):
                    continue
            else:
                raw_label, confidence = entry, 0.0
            label = normalize_label(str(raw_label or ""))
            if (not label or label in seen
                    or confidence < MIN_LABEL_CONFIDENCE
                    or confidence > 1.0):
                continue
            seen.add(label)
            kept += 1
            # Re-sugerir no resucita una rechazada ni degrada una
            # aceptada: el estado editable de Adrian manda.
            conn.execute(
                """INSERT INTO auto_labels(
                       sha256, label, confidence, source, status,
                       updated_at)
                   VALUES(?,?,?,?,'suggested',?)
                   ON CONFLICT(sha256, label, source) DO UPDATE SET
                       confidence=MAX(auto_labels.confidence,
                                      excluded.confidence),
                       updated_at=excluded.updated_at""",
                (sha, label, confidence, source, ts))

    # -- similares (ráfagas / casi-duplicados, NO exactos) ------------
    def similar_groups(self, query: dict) -> dict:
        threshold = parse_int(_first(query, "threshold"),
                              DEFAULT_THRESHOLD, minimum=0,
                              maximum=MAX_THRESHOLD, field="threshold")
        limit = parse_int(_first(query, "limit"), 20, minimum=1,
                          maximum=100, field="limit")
        offset = parse_int(_first(query, "offset"), 0, minimum=0,
                           field="offset")
        with self.db.connect() as conn:
            # Representante por contenido: los exactos (mismo sha) se
            # colapsan y se cuentan aparte; nunca se mezclan con los
            # similares ni se sugiere papelera de exactos desde aquí.
            # Columnas mínimas + representante en Python (bench 50k:
            # la subconsulta correlacionada costaba segundos); las
            # filas completas se piden solo para la página de grupos.
            fingerprint_row = conn.execute(
                """SELECT
                     (SELECT COUNT(*) FROM analysis_results
                       WHERE kind='phash' AND algo_version=?
                         AND status='done') AS hashed,
                     (SELECT COALESCE(MAX(updated_at),0)
                        FROM analysis_results WHERE kind='phash')
                       AS analysis_max,
                     (SELECT COUNT(*) FROM files
                       WHERE deleted_at IS NULL
                         AND mime LIKE 'image/%') AS live_images,
                     (SELECT COALESCE(MAX(updated_at),0) FROM files)
                       AS files_max""",
                (ALGO_VERSIONS["phash"],)).fetchone()
            fingerprint = (threshold, fingerprint_row["hashed"],
                           fingerprint_row["analysis_max"],
                           fingerprint_row["live_images"],
                           fingerprint_row["files_max"])
            cached = self._similar_cache.get("entry")
            if cached is not None and cached[0] == fingerprint:
                _fp, groups, meta, phashes = cached
                return self._similar_page(
                    groups, meta, phashes, threshold, limit, offset)
            phashes = {
                r["sha256"]: int(r["phash"]) & (2**64 - 1)
                for r in conn.execute(
                    """SELECT sha256, phash FROM analysis_results
                        WHERE kind='phash' AND algo_version=?
                          AND status='done' AND phash IS NOT NULL""",
                    (ALGO_VERSIONS["phash"],))}
            meta: dict[str, dict] = {}
            if phashes:
                for row in conn.execute(
                        """SELECT id, sha256, favorite, created_at,
                                  size, width, height FROM files
                            WHERE deleted_at IS NULL
                              AND mime LIKE 'image/%'"""):
                    sha = row["sha256"]
                    if sha not in phashes:
                        continue
                    entry = meta.get(sha)
                    rank = (-(row["favorite"] or 0), row["created_at"],
                            row["id"])
                    if entry is None:
                        meta[sha] = {"row": row, "rank": rank,
                                     "exact_copies": 1}
                    else:
                        entry["exact_copies"] += 1
                        if rank < entry["rank"]:
                            entry["row"] = row
                            entry["rank"] = rank
        items = [(sha, phashes[sha]) for sha in meta]
        groups = group_similar(items, threshold)
        # Meta ligera para la caché (sin filas sqlite vivas).
        light_meta = {
            sha: {"id": entry["row"]["id"],
                  "exact_copies": entry["exact_copies"]}
            for sha, entry in meta.items()}
        self._similar_cache["entry"] = (
            fingerprint, groups, light_meta, phashes)
        return self._similar_page(groups, light_meta, phashes,
                                  threshold, limit, offset)

    def _similar_page(self, groups, meta, phashes, threshold,
                      limit, offset) -> dict:
        total = len(groups)
        page = groups[offset:offset + limit]
        # Filas completas solo de los grupos de la página.
        full: dict[str, object] = {}
        page_ids = [meta[sha]["id"]
                    for group in page for sha in group]
        if page_ids:
            with self.db.connect() as conn:
                placeholders = ",".join("?" for _ in page_ids)
                for row in conn.execute(
                        f"SELECT * FROM files WHERE id IN ({placeholders})",
                        page_ids):
                    full[row["id"]] = row
        by_sha = {}
        for group in page:
            for sha in group:
                row = full[meta[sha]["id"]]
                by_sha[sha] = (row, phashes[sha],
                               meta[sha]["exact_copies"])
        out = []
        for shas in page:
            members = [by_sha[sha] for sha in shas]
            keeper = max(members, key=lambda m: (
                (m[0]["width"] or 0) * (m[0]["height"] or 0),
                m[0]["size"], m[0]["favorite"] or 0,
                -m[0]["created_at"]))
            keeper_row, keeper_hash = keeper[0], keeper[1]
            files = []
            for row, value, exact_copies in sorted(
                    members,
                    key=lambda m: (hamming(m[1], keeper_hash),
                                   m[0]["created_at"], m[0]["id"])):
                entry = file_to_dict(row)
                entry["phash"] = phash_hex(value)
                entry["distance_to_keeper"] = hamming(value, keeper_hash)
                entry["exact_copies"] = exact_copies
                files.append(entry)
            redundant = sum(
                f["size"] for f in files if f["id"] != keeper_row["id"])
            out.append({
                "group_id": "sim-" + keeper_row["sha256"][:16],
                "threshold": threshold,
                "copies": len(files),
                "keeper_file_id": keeper_row["id"],
                "suggested_trash_ids": [
                    f["id"] for f in files
                    if f["id"] != keeper_row["id"]],
                "redundant_logical_bytes": redundant,
                "max_distance": max(f["distance_to_keeper"]
                                    for f in files),
                "files": files,
            })
        out.sort(key=lambda g: -g["redundant_logical_bytes"])
        return {
            "generated_at": now_ts(),
            "threshold": threshold,
            "hashed_images": len(meta),
            "summary": {"similar_groups": total,
                        "auto_purge": False,
                        "exact_duplicates_included": False},
            "similar_groups": out,
            "next_offset": (offset + limit
                            if offset + limit < total else None),
        }

    # -- detalle por archivo + etiquetas editables --------------------
    def file_analysis(self, file_id: str) -> dict:
        with self.db.connect() as conn:
            row = conn.execute(
                "SELECT * FROM files WHERE id=?", (file_id,)).fetchone()
            if row is None:
                raise NotFoundError("Archivo no encontrado",
                                    code="file_not_found")
            sha = row["sha256"]
            # Versión vigente primero; OCR/etiquetas del clúster
            # (tesseract/comando externo, 1.30.0) como respaldo
            # visible, sin pisar el resultado ML Kit del teléfono.
            results = {}
            for r in conn.execute(
                    """SELECT * FROM analysis_results WHERE sha256=?
                       ORDER BY CASE WHEN algo_version IN (?,?,?)
                         THEN 0 ELSE 1 END, updated_at DESC""",
                    (sha, ALGO_VERSIONS["phash"], ALGO_VERSIONS["ocr"],
                     ALGO_VERSIONS["labels"])):
                results.setdefault(r["kind"], r)
            labels = conn.execute(
                """SELECT label, confidence, status, source
                     FROM auto_labels WHERE sha256=?
                    ORDER BY confidence DESC, label ASC""",
                (sha,)).fetchall()
        phash_row = results.get("phash")
        ocr_row = results.get("ocr")
        return {
            "file_id": file_id,
            "sha256": sha,
            "phash": (phash_hex(int(phash_row["phash"]))
                      if phash_row is not None
                      and phash_row["phash"] is not None else None),
            "ocr": {
                "status": ocr_row["status"] if ocr_row else "pending",
                "text": (ocr_row["body"] or "") if ocr_row else "",
            },
            "auto_labels": [
                {"label": r["label"],
                 "confidence": round(r["confidence"], 3),
                 "status": r["status"], "source": r["source"]}
                for r in labels],
            "labels_status": (results["labels"]["status"]
                              if "labels" in results else "pending"),
        }

    def decide_label(self, file_id: str, payload: dict, *,
                     auth=None) -> dict:
        label = normalize_label(str(payload.get("label") or ""))
        decision = str(payload.get("decision") or "").strip().lower()
        if not label or decision not in ("accepted", "rejected",
                                          "suggested"):
            raise ValidationError(
                "label y decision (accepted|rejected|suggested) "
                "obligatorios", code="invalid_label_decision")
        ts = now_ts()
        with self.db.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            row = conn.execute(
                "SELECT sha256 FROM files WHERE id=?",
                (file_id,)).fetchone()
            if row is None:
                raise NotFoundError("Archivo no encontrado",
                                    code="file_not_found")
            cursor = conn.execute(
                """UPDATE auto_labels SET status=?, updated_at=?
                    WHERE sha256=? AND label=?""",
                (decision, ts, row["sha256"], label))
            if cursor.rowcount == 0:
                # Etiqueta manual vía sugerida: Adrian puede añadir la
                # suya; queda aceptada con confianza 1 y fuente manual.
                if decision != "accepted":
                    raise NotFoundError("Etiqueta sugerida no encontrada",
                                        code="auto_label_not_found")
                conn.execute(
                    """INSERT INTO auto_labels(
                           sha256, label, confidence, source, status,
                           updated_at)
                       VALUES(?,?,1.0,'manual','accepted',?)""",
                    (row["sha256"], label, ts))
            self.activity.record(
                conn, event="auto_label_decision", target_type="file",
                target_id=file_id, target_name=label, item_count=1,
                device_id=getattr(auth, "device_id", None),
                created_at=ts)
        return self.file_analysis(file_id)

    # -- backfill pHash en el servidor desde miniaturas ------------------
    def phash_backfill(self, payload: dict) -> dict:
        """dHash desde thumb/preview ya existentes (lote acotado).

        Ligero: imágenes pequeñas, sin tocar originales y solo los
        que faltan. Si Pillow no está en Termux, se declara y el
        trabajo queda para el teléfono (pending kind=phash).
        """
        limit = parse_int(payload.get("limit"), 100, minimum=1,
                          maximum=500, field="limit")
        try:
            from PIL import Image
        except Exception:
            return {"processed": 0, "stored": 0, "skipped": 0,
                    "pillow_available": False,
                    "note": "Sin Pillow en el servidor: el pHash lo "
                            "calcula la APK (pending kind=phash)."}
        ts = now_ts()
        stored = skipped = 0
        with self.db.connect() as conn:
            rows = conn.execute(
                """SELECT f.sha256, f.thumb_path, f.preview_path
                     FROM files f
                    WHERE f.deleted_at IS NULL
                      AND f.mime LIKE 'image/%'
                      AND (f.thumb_path IS NOT NULL
                           OR f.preview_path IS NOT NULL)
                      AND NOT EXISTS (
                          SELECT 1 FROM analysis_results a
                           WHERE a.sha256=f.sha256 AND a.kind='phash'
                             AND a.algo_version=? AND a.status='done')
                    GROUP BY f.sha256 LIMIT ?""",
                (ALGO_VERSIONS["phash"], limit)).fetchall()
            conn.execute("BEGIN IMMEDIATE")
            for row in rows:
                value = None
                for candidate in (row["thumb_path"], row["preview_path"]):
                    if not candidate:
                        continue
                    path = Path(candidate)
                    if not path.is_file():
                        continue
                    try:
                        with Image.open(path) as image:
                            small = image.convert("L").resize((9, 8))
                            pixels = list(small.getdata())
                        gray = [pixels[i * 9:(i + 1) * 9]
                                for i in range(8)]
                        value = dhash64(gray)
                        break
                    except Exception:
                        continue
                if value is None:
                    skipped += 1
                    continue
                conn.execute(
                    """INSERT INTO analysis_results(
                           sha256, kind, algo_version, status, phash,
                           body, error, attempts, device_id, updated_at)
                       VALUES(?,'phash',?,'done',?,NULL,NULL,0,NULL,?)
                       ON CONFLICT(sha256, kind, algo_version)
                       DO UPDATE SET status='done',
                           phash=excluded.phash, error=NULL,
                           attempts=0, updated_at=excluded.updated_at""",
                    (row["sha256"], ALGO_VERSIONS["phash"],
                     to_signed64(value), ts))
                stored += 1
        return {"processed": len(rows), "stored": stored,
                "skipped": skipped, "pillow_available": True}
