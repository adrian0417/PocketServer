#!/usr/bin/env python3
"""Backfill de ``taken_at``/``taken_source`` desde los originales.

Uso (en el Redmi, con el servidor parado o en marcha; SQLite WAL y
transacciones por lote lo hacen seguro en ambos casos):

  python3 tools/backfill_taken_at.py --dry-run
  python3 tools/backfill_taken_at.py --limit 500
  python3 tools/backfill_taken_at.py --limit 500 --after-id <next_after_id>

Escanea el catálogo en orden de id (cursor reanudable: pasa el
``next_after_id`` del informe anterior), agrupando por SHA-256 para
parsear cada objeto una vez por lote. Fuentes, por prioridad: EXIF
(DateTimeOriginal/CreateDate/DateTime con su offset, Pillow; HEIC/WebP
según la build), contenedor MP4/MOV (mvhd/tkhd, UTC), PDF
CreationDate y nombre de archivo conservador (IMG_/VID_/PXL_/
Screenshot_/Screenshot-/MVIMG_ con fecha/hora completas). Solo se
sustituye una fuente por otra de prioridad estrictamente mayor
(exif/mediastore 100 > container/pdf 90 > date_modified 50 >
filename 20 > upload/none 0), así que repetir la pasada es idempotente
y una fecha mediastore del cliente nunca se pisa con una de nombre.

EXIF sin offset y la fecha del nombre se interpretan en la hora local
del servidor (la zona de Android/Termux en el Redmi). Todo candidato
se valida en 1990..ahora+48h. Los originales nunca se modifican: solo
se abren en lectura y los escaneos de vídeo/PDF están acotados.

Imprime el informe en JSON por stdout: total escaneado, con/sin fecha,
conteo por fuente, rango, actualizados (o que se actualizarían con
--dry-run), omitidos, objetos ausentes, ejemplos y cursor siguiente.
No lee la frase maestra ni tokens: construye la configuración con
valores ficticios solo para localizar el catálogo y migrarlo a
schema v5 si hiciera falta.
"""
from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from redmi_drive.config import Config  # noqa: E402
from redmi_drive.db import Database  # noqa: E402
from redmi_drive.repositories import FileRepository  # noqa: E402
from redmi_drive.services.taken_at import TakenAtService  # noqa: E402


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="Backfill taken_at/taken_source desde los originales")
    parser.add_argument(
        "--data-dir", type=Path, default=None,
        help="directorio de datos (defecto: $DRIVE_DATA_DIR o "
             "~/redmi-drive-data)")
    parser.add_argument(
        "--limit", type=int, default=None,
        help="máximo de filas a escanear en esta pasada")
    parser.add_argument(
        "--after-id", default=None,
        help="cursor: escanear solo filas con id mayor que este "
             "(next_after_id de una pasada anterior)")
    parser.add_argument(
        "--batch-size", type=int, default=200,
        help="filas por lote transaccional (defecto 200)")
    parser.add_argument(
        "--examples", type=int, default=10,
        help="ejemplos de cambios en el informe (0-50, defecto 10)")
    parser.add_argument(
        "--dry-run", action="store_true",
        help="no escribir; el informe cuenta lo que cambiaría")
    args = parser.parse_args(argv)
    if args.limit is not None and args.limit <= 0:
        parser.error("--limit debe ser positivo")
    if args.batch_size <= 0:
        parser.error("--batch-size debe ser positivo")

    root = Path(__file__).resolve().parent.parent
    data_dir = (args.data_dir
                or Path(os.environ.get("DRIVE_DATA_DIR",
                                       Path.home() / "redmi-drive-data"))
                ).expanduser().resolve()
    if not (data_dir / "catalog.sqlite3").is_file():
        print(json.dumps({
            "error": f"no hay catalog.sqlite3 en {data_dir}",
            "code": "catalog_not_found",
        }, ensure_ascii=False))
        return 2
    # Token/server_id ficticios: ensure_layout (vía migrate) no debe
    # leer token.txt/server-id.txt; esta herramienta no autentica nada.
    config = Config(root=root, data_dir=data_dir,
                    token="backfill-sin-autenticacion",
                    server_id="backfill")
    db = Database(config)
    db.migrate()  # idempotente; crea taken_source (schema v5) si falta
    service = TakenAtService(db, FileRepository(db))
    report = service.backfill(
        limit=args.limit, after_id=args.after_id, dry_run=args.dry_run,
        batch_size=args.batch_size, examples_limit=args.examples)
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
