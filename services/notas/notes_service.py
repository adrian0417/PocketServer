#!/usr/bin/env python3
"""Servicio de ejemplo del runtime ligero: notas de texto.

Stdlib puro, un proceso, datos solo en SERVICE_DATA_DIR y escucha solo
en 127.0.0.1:SERVICE_PORT. El supervisor le pasa SERVICE_TOKEN por
entorno; sin ese token (salvo /health) responde 401. El cliente llega
por el proxy autenticado /svc/notas/... del Drive, nunca directo.
"""
from __future__ import annotations

import hmac
import json
import os
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

DATA = Path(os.environ.get("SERVICE_DATA_DIR", ".")).resolve()
PORT = int(os.environ.get("SERVICE_PORT", "18081"))
TOKEN = os.environ.get("SERVICE_TOKEN", "")
NOTES = DATA / "notes.json"


def load_notes() -> list:
    try:
        data = json.loads(NOTES.read_text(encoding="utf-8"))
        return data if isinstance(data, list) else []
    except (OSError, ValueError):
        return []


def save_notes(notes: list) -> None:
    DATA.mkdir(parents=True, exist_ok=True)
    tmp = NOTES.with_suffix(".tmp")
    tmp.write_text(json.dumps(notes, ensure_ascii=False),
                   encoding="utf-8")
    tmp.replace(NOTES)


class Handler(BaseHTTPRequestHandler):
    server_version = "NotasEjemplo"
    sys_version = ""

    def log_message(self, fmt, *args):  # sin rutas con datos en logs
        print(f"notas {self.command} {self.path.split('?')[0]}",
              flush=True)

    def _json(self, payload, status=200):
        body = json.dumps(payload, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _authorized(self) -> bool:
        supplied = self.headers.get("Authorization", "")
        return bool(TOKEN) and hmac.compare_digest(
            supplied, f"Bearer {TOKEN}")

    def do_GET(self):
        if self.path == "/health":
            return self._json({"ok": True, "service": "notas",
                               "notes": len(load_notes())})
        if not self._authorized():
            return self._json({"error": "unauthorized"}, 401)
        if self.path in ("/", "/notes"):
            return self._json({"service": "notas",
                               "notes": load_notes()})
        return self._json({"error": "not_found"}, 404)

    def do_POST(self):
        if not self._authorized():
            return self._json({"error": "unauthorized"}, 401)
        if self.path != "/notes":
            return self._json({"error": "not_found"}, 404)
        try:
            length = min(int(self.headers.get("Content-Length", "0")),
                         64 * 1024)
            payload = json.loads(self.rfile.read(length) or b"{}")
            text = str(payload.get("text", "")).strip()[:2000]
        except (ValueError, TypeError):
            return self._json({"error": "json_no_valido"}, 400)
        if not text:
            return self._json({"error": "text_requerido"}, 400)
        notes = load_notes()
        note = {"id": len(notes) + 1, "text": text,
                "created_at": int(time.time())}
        notes.append(note)
        save_notes(notes[-500:])  # acotado: ejemplo ligero, no un archivo
        return self._json({"note": note, "notes": len(notes)}, 201)


if __name__ == "__main__":
    DATA.mkdir(parents=True, exist_ok=True)
    print(f"notas escuchando en 127.0.0.1:{PORT}", flush=True)
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
