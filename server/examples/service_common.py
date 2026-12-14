"""Base común de los servicios ligeros del catálogo NestStore.

Stdlib puro. Cada servicio escucha solo en 127.0.0.1:SERVICE_PORT,
exige Bearer SERVICE_TOKEN salvo /health y solo ve su
SERVICE_DATA_DIR. El supervisor deja ahí un `index.json` de solo
lectura (snapshot acotado del catálogo del Drive) únicamente si el
permiso correspondiente está concedido; sin permiso el snapshot va
vacío y marcado. El servicio nunca recibe la frase maestra, tokens
de dispositivo ni acceso a la base de datos del Drive.
"""
from __future__ import annotations

import hmac
import json
import os
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, unquote, urlparse

DATA = Path(os.environ.get("SERVICE_DATA_DIR", ".")).resolve()
PORT = int(os.environ.get("SERVICE_PORT", "18081"))
TOKEN = os.environ.get("SERVICE_TOKEN", "")
SERVICE_ID = os.environ.get("SERVICE_ID", "servicio")


def load_index() -> dict:
    try:
        data = json.loads((DATA / "index.json").read_text(
            encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def search(items: list, query: str, limit: int = 100) -> list:
    needle = query.strip().lower()
    if needle:
        items = [i for i in items
                 if needle in str(i.get("name", "")).lower()]
    return items[:max(1, min(500, limit))]


class ServiceHandler(BaseHTTPRequestHandler):
    server_version = "NestStoreServicio"
    sys_version = ""
    service_name = SERVICE_ID

    def log_message(self, fmt, *args):  # sin query en logs
        print(f"{self.service_name} {self.command} "
              f"{self.path.split('?')[0]}", flush=True)

    def _json(self, payload, status=200):
        body = json.dumps(payload, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type",
                         "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _authorized(self) -> bool:
        return bool(TOKEN) and hmac.compare_digest(
            self.headers.get("Authorization", ""), f"Bearer {TOKEN}")

    def route(self, path: str, query: dict):  # -> (status, payload)
        raise NotImplementedError

    def route_post(self, path: str, payload: dict):
        return 404, {"error": "not_found"}

    def do_GET(self):
        parsed = urlparse(self.path)
        path = unquote(parsed.path)
        query = {k: v[0] for k, v in parse_qs(parsed.query).items()}
        if path == "/health":
            return self._json({"ok": True, "service": self.service_name})
        if not self._authorized():
            return self._json({"error": "unauthorized"}, 401)
        try:
            status, payload = self.route(path, query)
        except Exception as exc:  # un fallo no tumba el proceso
            status, payload = 500, {"error": "service_error",
                                    "detail": str(exc)[:160]}
        return self._json(payload, status)

    def do_POST(self):
        if not self._authorized():
            return self._json({"error": "unauthorized"}, 401)
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if length < 0 or length > 64 * 1024:
                return self._json({"error": "payload_too_large"}, 413)
            payload = json.loads(self.rfile.read(length) or b"{}")
            if not isinstance(payload, dict):
                raise ValueError("object required")
        except (ValueError, TypeError):
            return self._json({"error": "invalid_json"}, 400)
        path = unquote(urlparse(self.path).path)
        try:
            status, result = self.route_post(path, payload)
        except Exception as exc:
            status, result = 500, {"error": "service_error",
                                   "detail": str(exc)[:160]}
        return self._json(result, status)


def serve(handler_cls) -> None:
    DATA.mkdir(parents=True, exist_ok=True)
    print(f"{handler_cls.service_name} escuchando en "
          f"127.0.0.1:{PORT}", flush=True)
    ThreadingHTTPServer(("127.0.0.1", PORT), handler_cls).serve_forever()
