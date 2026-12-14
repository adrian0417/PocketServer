#!/usr/bin/env python3
"""Música: índice de audio del Drive (snapshot del supervisor) y
ruta de streaming autenticada del propio Drive. No copia audio a su
directorio ni ve la base de datos: el cliente reproduce desde
/api/files/{id}/download con su token de dispositivo."""
import sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
from service_common import ServiceHandler, load_index, search, serve


class Handler(ServiceHandler):
    service_name = "musica"

    def route(self, path, query):
        index = load_index()
        tracks = index.get("items") or []
        if path in ("/", "/tracks"):
            found = search(tracks, query.get("q", ""),
                           int(query.get("limit", "100") or 100))
            return 200, {"service": "musica", "total": len(tracks),
                         "permission_denied": bool(
                             index.get("permission_denied")),
                         "generated_at": index.get("generated_at"),
                         "tracks": [self._track(t) for t in found]}
        if path.startswith("/tracks/"):
            tid = path.split("/", 2)[2]
            for track in tracks:
                if str(track.get("id")) == tid:
                    return 200, {"track": self._track(track)}
            return 404, {"error": "track_not_found"}
        return 404, {"error": "not_found"}

    @staticmethod
    def _track(track):
        return {**track,
                "stream_path": f"/api/files/{track.get('id')}/download"}


if __name__ == "__main__":
    serve(Handler)
