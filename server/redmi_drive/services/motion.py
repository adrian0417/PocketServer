"""Backfill de fotos en movimiento al arrancar (1.27.0).

La migración v15 solo añade columnas (sin escanear objetos, para
no bloquear el arranque del móvil servidor). Este servicio revisa
los objetos ``is_motion IS NULL`` en un hilo daemon acotado por
número de objetos y plazo: con el catálogo real (~707 objetos) una
pasada basta, y si el plazo se agota el resto queda NULL para el
próximo arranque. Idempotente: lo ya revisado no se reescanea.
"""
from __future__ import annotations

import threading
import time

from ..db import Database
from ..motion import backfill_motion

# Cotas por arranque: sobran para el catálogo doméstico y evitan
# que un catálogo enorme monopolice CPU/disco tras cada reinicio.
MAX_OBJECTS_PER_START = 2000
MAX_SECONDS_PER_START = 300


class MotionService:
    def __init__(self, db: Database):
        self.db = db
        self._lock = threading.Lock()
        self._thread: threading.Thread | None = None
        self.last_result: dict | None = None

    def pending_objects(self) -> int:
        try:
            with self.db.connect() as conn:
                columns = {r[1] for r in conn.execute(
                    "PRAGMA table_info(files)")}
                if "is_motion" not in columns:
                    return 0
                return int(conn.execute(
                    "SELECT COUNT(DISTINCT sha256) c FROM files "
                    "WHERE is_motion IS NULL").fetchone()["c"] or 0)
        except Exception:
            return 0

    def run_once(self, *, limit: int = MAX_OBJECTS_PER_START,
                 max_seconds: float = MAX_SECONDS_PER_START) -> dict:
        """Una pasada acotada y síncrona (tests/arranque manual)."""
        deadline = time.monotonic() + max(0.0, max_seconds)
        with self.db.connect() as conn:
            result = backfill_motion(conn, limit=limit,
                                     deadline=deadline)
        self.last_result = result
        return result

    def start_async(self) -> threading.Thread | None:
        """Lanza el backfill en segundo plano si hay pendientes.

        No bloquea el arranque ni duplica hilos; cualquier fallo
        queda en ``last_result`` sin tumbar el servidor.
        """
        with self._lock:
            if self._thread is not None and self._thread.is_alive():
                return self._thread
            if self.pending_objects() <= 0:
                return None

            def worker():
                try:
                    self.run_once()
                except Exception as exc:  # BD cerrada/borrada, etc.
                    self.last_result = {"error": type(exc).__name__}

            self._thread = threading.Thread(
                target=worker, name="neststore-motion-backfill",
                daemon=True)
            self._thread.start()
            return self._thread
