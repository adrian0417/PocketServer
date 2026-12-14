#!/usr/bin/env python3
"""Copias: estado de copias del Drive desde el snapshot del
supervisor (permiso backups:read). Solo lectura: crear/descargar/
confirmar copias sigue en la API del Drive con sus salvaguardas;
este servicio nunca borra ni confirma nada."""
import sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
from service_common import ServiceHandler, load_index, serve


class Handler(ServiceHandler):
    service_name = "copias"

    def route(self, path, query):
        if path not in ("/", "/status"):
            return 404, {"error": "not_found"}
        index = load_index()
        return 200, {"service": "copias",
                     "permission_denied": bool(
                         index.get("permission_denied")),
                     "generated_at": index.get("generated_at"),
                     **(index.get("backup") or {})}


if __name__ == "__main__":
    serve(Handler)
