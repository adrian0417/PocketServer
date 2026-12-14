from __future__ import annotations

import re
import threading
import time

# Métricas locales en memoria (1.16.0, refactor guiado por métricas).
# Sin telemetría externa, sin persistencia y sin secretos: solo plantilla
# de ruta (nunca query, token de compartido ni ids), método, estado,
# duración y bytes de respuesta. Al reiniciar el servidor se reinician.
_ID_SEGMENT = re.compile(
    r"^(?:[0-9a-fA-F]{8}-[0-9a-fA-F-]{27,}|[0-9a-fA-F]{16,}|\d+|"
    r"[A-Za-z0-9_-]{20,})$")

# Presupuestos de rendimiento locales (mediana objetivo en el servidor con
# catálogo doméstico; ver informe v1.21.0). Solo diagnóstico: superarlos
# no bloquea nada, se señala en /api/diagnostics.
ROUTE_BUDGETS_MS = {
    "GET /health": 50,
    "GET /api/home": 300,
    "GET /api/search": 300,
    "GET /api/timeline": 300,
    "GET /api/timeline/index": 300,
    "GET /api/folders": 300,
    "GET /api/albums": 300,
    "GET /api/activity": 300,
    "GET /api/stats": 500,
    "GET /api/cleanup": 500,
    "GET /api/cleanup/similar": 1000,
    "GET /api/analysis/status": 300,
    "GET /api/analysis/pending": 300,
    "POST /api/analysis/results": 1000,
    "POST /api/uploads": 500,
    "PATCH /api/uploads/{id}": 5000,
    "POST /api/uploads/{id}/complete": 2000,
}


def route_template(path: str) -> str:
    """Plantilla segura de una ruta: ids/tokens -> {id}."""
    segments = [seg for seg in (path or "/").split("/") if seg]
    parts = []
    for i, segment in enumerate(segments):
        # El token de un enlace compartido nunca se guarda, sea cual
        # sea su longitud.
        if segments[0] == "s" and i == 1:
            parts.append("{id}")
        else:
            parts.append("{id}" if _ID_SEGMENT.match(segment) else segment)
    return "/" + "/".join(parts)


def _percentile(sorted_values, pct: float) -> float:
    if not sorted_values:
        return 0.0
    index = min(len(sorted_values) - 1,
                max(0, int(round(pct / 100 * len(sorted_values))) - 1))
    return round(sorted_values[index], 2)


class MetricsRegistry:
    """Agregados por ruta con memoria acotada (nº de rutas fijo).

    1.19.0: p50/p95 desde un anillo de las últimas 128 duraciones por
    ruta (memoria fija) y throughput medio desde el arranque.
    """

    def __init__(self, clock=time.monotonic):
        self._clock = clock
        self._started = clock()
        self._lock = threading.Lock()
        self._routes: dict[str, dict] = {}

    def record(self, method: str, path: str, status: int,
               duration_ms: float, response_bytes: int,
               request_bytes: int = 0) -> None:
        key = f"{method} {route_template(path)}"
        with self._lock:
            entry = self._routes.get(key)
            if entry is None:
                entry = self._routes[key] = {
                    "count": 0, "errors": 0, "bytes": 0,
                    "request_bytes": 0,
                    "total_ms": 0.0, "max_ms": 0.0, "last_ms": 0.0,
                    "last_status": 0, "durations": [],
                }
            entry["count"] += 1
            if status >= 400:
                entry["errors"] += 1
            entry["bytes"] += max(0, int(response_bytes))
            entry["request_bytes"] += max(0, int(request_bytes))
            entry["total_ms"] += max(0.0, float(duration_ms))
            entry["max_ms"] = max(entry["max_ms"], float(duration_ms))
            entry["last_ms"] = float(duration_ms)
            entry["last_status"] = int(status)
            durations = entry.setdefault("durations", [])
            durations.append(float(duration_ms))
            if len(durations) > 128:
                del durations[:len(durations) - 128]

    def snapshot(self) -> dict:
        with self._lock:
            routes = []
            for key, e in sorted(self._routes.items()):
                avg = e["total_ms"] / e["count"] if e["count"] else 0.0
                budget = ROUTE_BUDGETS_MS.get(key)
                ordered = sorted(e.get("durations") or [])
                p95 = _percentile(ordered, 95)
                routes.append({
                    "route": key,
                    "count": e["count"],
                    "errors": e["errors"],
                    "error_rate": round(
                        e["errors"] / e["count"], 4) if e["count"] else 0,
                    "bytes": e["bytes"],
                    "request_bytes": e.get("request_bytes", 0),
                    "avg_ms": round(avg, 2),
                    "p50_ms": _percentile(ordered, 50),
                    "p95_ms": p95,
                    "max_ms": round(e["max_ms"], 2),
                    "last_ms": round(e["last_ms"], 2),
                    "last_status": e["last_status"],
                    "budget_ms": budget,
                    "over_budget": bool(budget and p95 > budget),
                })
            total = sum(r["count"] for r in routes)
            errors = sum(r["errors"] for r in routes)
            total_bytes = sum(r["bytes"] for r in routes)
        uptime = max(0.001, self._clock() - self._started)
        request_bytes = sum(r["request_bytes"] for r in routes)
        return {
            "uptime_seconds": round(uptime, 1),
            "requests": total,
            "errors": errors,
            "error_rate": round(errors / total, 4) if total else 0,
            "response_bytes": total_bytes,
            "request_bytes": request_bytes,
            "throughput": {
                "requests_per_minute": round(total / uptime * 60, 2),
                "response_bytes_per_second": round(total_bytes / uptime),
                "request_bytes_per_second": round(request_bytes / uptime),
            },
            "routes": routes,
        }
