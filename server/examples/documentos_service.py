#!/usr/bin/env python3
"""Documentos: buscar/abrir documentos del Drive desde el snapshot
del supervisor. Abrir = ruta autenticada del Drive (download o
preview PDF); este proceso no copia documentos ni ve la BD."""
import sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
from service_common import ServiceHandler, load_index, search, serve


class Handler(ServiceHandler):
    service_name = "documentos"

    def route(self, path, query):
        index = load_index()
        docs = index.get("items") or []
        if path in ("/", "/docs"):
            found = search(docs, query.get("q", ""),
                           int(query.get("limit", "100") or 100))
            return 200, {"service": "documentos", "total": len(docs),
                         "permission_denied": bool(
                             index.get("permission_denied")),
                         "generated_at": index.get("generated_at"),
                         "documents": [self._doc(d) for d in found]}
        if path.startswith("/docs/"):
            did = path.split("/", 2)[2]
            for doc in docs:
                if str(doc.get("id")) == did:
                    return 200, {"document": self._doc(doc)}
            return 404, {"error": "document_not_found"}
        return 404, {"error": "not_found"}

    @staticmethod
    def _doc(doc):
        mime = str(doc.get("mime", ""))
        action = "preview" if mime == "application/pdf" else "download"
        return {**doc,
                "open_path": f"/api/files/{doc.get('id')}/{action}",
                "download_path": f"/api/files/{doc.get('id')}/download"}


if __name__ == "__main__":
    serve(Handler)
