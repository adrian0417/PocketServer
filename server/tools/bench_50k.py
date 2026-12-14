#!/usr/bin/env python3
"""Bench sintético 50k (1.19.0, C1): escala sin tocar datos reales.

Crea un catálogo temporal con N archivos (metadatos + pHash/OCR/
etiquetas sintéticos, sin objetos), migra con el código real y mide
las rutas calientes a nivel servicio: timeline/búsqueda (nombre y
OCR FTS5), similares por bandas, cleanup exactos, estado de
análisis y diagnósticos. Imprime JSON con ms por operación y
presupuestos; sale !=0 si alguno se supera en esta máquina.

Uso: python3 tools/bench_50k.py [--files 50000] [--json salida.json]
En el Redmi los números serán peores: el presupuesto es de la VM de
desarrollo y sirve como regresión, no como promesa de hardware.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import random
import sqlite3
import sys
import tempfile
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from redmi_drive.analysis import ALGO_VERSIONS  # noqa: E402
from redmi_drive.config import Config  # noqa: E402
from redmi_drive.db import Database  # noqa: E402
from redmi_drive.services.analysis import AnalysisService  # noqa: E402
from redmi_drive.services.cleanup import CleanupService  # noqa: E402
from redmi_drive.services.search import SearchService  # noqa: E402

BUDGETS_MS = {
    "search_name": 300, "search_ocr_fts": 300, "search_label": 300,
    "similar_groups_cold": 6000, "similar_groups_warm": 300, "cleanup_exact": 1000,
    "analysis_status": 300, "pending_ocr": 300,
}


def build_catalog(db_path: Path, count: int) -> None:
    rng = random.Random(20261212)
    conn = sqlite3.connect(db_path)
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA synchronous=OFF")
    base_ts = 1_700_000_000
    files, analysis, labels, fts = [], [], [], []
    words = ("factura playa perro comida viaje familia trabajo "
             "captura documento receta").split()
    for i in range(count):
        sha = hashlib.sha256(f"synthetic-{i}".encode()).hexdigest()
        # ~2% exactos: reutiliza el sha de un anterior.
        if i > 100 and i % 50 == 0:
            sha = hashlib.sha256(
                f"synthetic-{i - 50}".encode()).hexdigest()
        created = base_ts + i * 61
        files.append((
            f"file-{i:06d}", f"IMG_{i:06d}.jpg", "Pictures/Camera",
            "image/jpeg", rng.randint(200_000, 6_000_000), sha,
            f"/synthetic/{sha}", None, None, "stored", None,
            created, None, None, None, None,
            1 if i % 97 == 0 else 0, created, created - 3600,
            "exif", 4032, 3024, None, None, 1))
        # pHash: base aleatoria; cada 200, casi-duplicado del anterior
        # (ráfaga sintética a distancia <=3).
        if i % 200 == 199 and analysis:
            prev = analysis[-1][4]
            value = prev ^ 0b101
        else:
            value = rng.getrandbits(64)
            if value >= 2**63:
                value -= 2**64
        analysis.append((sha, "phash", ALGO_VERSIONS["phash"], "done",
                         value, None, None, 0, None, created))
        if i % 5 == 0:
            body = (f"{words[i % len(words)]} numero {i} "
                    f"total {i % 900} euros texto de ejemplo")
            analysis.append((sha, "ocr", ALGO_VERSIONS["ocr"], "done",
                             None, body, None, 0, None, created))
            fts.append((sha, "ocr", body))
        if i % 7 == 0:
            labels.append((sha, words[i % len(words)], 0.9,
                           ALGO_VERSIONS["labels"], "suggested",
                           created))
    conn.executemany(
        """INSERT OR IGNORE INTO files(
               id,name,folder,mime,size,sha256,object_path,thumb_path,
               preview_path,status,derivative_error,created_at,
               backup_ready_at,backed_up_at,deleted_at,folder_id,
               favorite,updated_at,taken_at,taken_source,width,height,
               duration_ms,codec,version_no)
           VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
        files)
    conn.executemany(
        """INSERT OR IGNORE INTO analysis_results(
               sha256,kind,algo_version,status,phash,body,error,
               attempts,device_id,updated_at)
           VALUES(?,?,?,?,?,?,?,?,?,?)""", analysis)
    conn.executemany(
        """INSERT OR IGNORE INTO auto_labels(
               sha256,label,confidence,source,status,updated_at)
           VALUES(?,?,?,?,?,?)""", labels)
    try:
        conn.executemany(
            "INSERT INTO analysis_fts(sha256,kind,body) VALUES(?,?,?)",
            fts)
    except sqlite3.Error:
        pass  # sin FTS5: la búsqueda cae a LIKE (se declara)
    conn.commit()
    conn.close()


def measure(name, fn, results):
    best = None
    out = None
    for _ in range(3):
        start = time.perf_counter()
        out = fn()
        elapsed = (time.perf_counter() - start) * 1000
        best = elapsed if best is None else min(best, elapsed)
    results[name] = {
        "ms": round(best, 1),
        "budget_ms": BUDGETS_MS[name],
        "over_budget": best > BUDGETS_MS[name],
    }
    return out


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--files", type=int, default=50000)
    parser.add_argument("--json", type=Path, default=None)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        config = Config(root=root, data_dir=root / "data",
                        token="bench")
        db = Database(config)
        db.migrate()
        build_catalog(config.db_path, args.files)
        db.migrate()  # idempotente sobre el sintético ya poblado
        search = SearchService(db)
        analysis = AnalysisService(db)
        cleanup = CleanupService(db)
        results: dict = {}
        measure("search_name",
                lambda: search.search({"q": ["IMG_049"]}), results)
        found = measure("search_ocr_fts",
                        lambda: search.search({"q": ["factura"]}),
                        results)
        measure("search_label",
                lambda: search.search({"q": ["playa"]}), results)
        # Similares: frío (agrupar 50k pHash en Python) y caliente
        # (caché con huella). El frío solo se paga tras cambios.
        start = time.perf_counter()
        similar = analysis.similar_groups({})
        cold_ms = (time.perf_counter() - start) * 1000
        results["similar_groups_cold"] = {
            "ms": round(cold_ms, 1),
            "budget_ms": BUDGETS_MS["similar_groups_cold"],
            "over_budget": cold_ms > BUDGETS_MS["similar_groups_cold"]}
        measure("similar_groups_warm",
                lambda: analysis.similar_groups({}), results)
        measure("cleanup_exact", lambda: cleanup.cleanup({}), results)
        measure("analysis_status", analysis.status, results)
        measure("pending_ocr",
                lambda: analysis.pending({"kind": ["ocr"]}), results)
        report = {
            "files": args.files,
            "fts5": db.fts_available(),
            "ocr_hits_page": len(found["files"]),
            "similar_groups_total":
                similar["summary"]["similar_groups"],
            "hashed_images": similar["hashed_images"],
            "results": results,
            "note": "Sintético temporal; presupuestos de VM, no del "
                    "Redmi. Sin objetos ni datos reales.",
        }
    print(json.dumps(report, ensure_ascii=False, indent=2))
    if args.json:
        args.json.write_text(json.dumps(report, ensure_ascii=False,
                                        indent=2) + "\n")
    return 1 if any(r["over_budget"] for r in results.values()) else 0


if __name__ == "__main__":
    raise SystemExit(main())
