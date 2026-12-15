#!/usr/bin/env python3
"""Servicio Notas de PocketServer: notas de texto propias.

Stdlib puro, un proceso, datos solo en SERVICE_DATA_DIR y escucha solo
en 127.0.0.1:SERVICE_PORT. El supervisor le pasa SERVICE_TOKEN por
entorno; sin ese token (salvo /health) responde 401. El cliente llega
por el proxy autenticado /svc/notas/... del servidor, nunca directo.

API (compatible con la antigua GET/POST /notes):
  GET    /notes          lista completa
  POST   /notes          crea {text} -> 201 {note, notes}
  GET    /notes/{id}     una nota
  PUT|PATCH /notes/{id}  edita {text}, conserva created_at y
                         actualiza updated_at
  DELETE /notes/{id}     borra -> {deleted, notes}

Sin truncado silencioso: texto, cuerpo y número de notas tienen
límites explícitos y superarlos es un error (413/409), nunca un
recorte. Los ids son crecientes y no se reutilizan tras borrar: el
siguiente id se persiste en notes-state.json (notes.json sigue siendo
la lista legacy, legible por clientes/servidores antiguos).
"""
from __future__ import annotations

import hmac
import json
import os
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import unquote, urlparse

DATA = Path(os.environ.get("SERVICE_DATA_DIR", ".")).resolve()
PORT = int(os.environ.get("SERVICE_PORT", "18081"))
TOKEN = os.environ.get("SERVICE_TOKEN", "")

MAX_TEXT_CHARS = 2000
MAX_NOTES = 500
MAX_BODY_BYTES = 64 * 1024


class NoteError(Exception):
    def __init__(self, status: int, code: str, **extra):
        super().__init__(code)
        self.status = status
        self.payload = {"error": code, **extra}


def _valid_id(value) -> bool:
    return isinstance(value, int) and not isinstance(value, bool) \
        and value > 0


def _valid_ts(value):
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    return int(value) if value > 0 else None


def normalize_notes(raw) -> list:
    """Lista legacy -> notas normalizadas sin perder ninguna.

    Conserva orden, texto, fechas y campos desconocidos. Ids
    duplicados/ausentes/inválidos (posibles con el antiguo
    ``len(notes)+1`` tras el recorte a 500) se reasignan por encima
    del máximo existente, de forma determinista: la primera
    aparición conserva su id. Datos que no son una lista de notas se
    rechazan en vez de tratarse como vacío y sobrescribirse.
    """
    if not isinstance(raw, list):
        raise NoteError(500, "datos_no_validos")
    max_id = max((n["id"] for n in raw
                  if isinstance(n, dict) and _valid_id(n.get("id"))),
                 default=0)
    seen: set[int] = set()
    notes = []
    for entry in raw:
        if not isinstance(entry, dict) \
                or not isinstance(entry.get("text"), str):
            raise NoteError(500, "datos_no_validos")
        note = dict(entry)
        if _valid_id(note.get("id")) and note["id"] not in seen:
            note_id = note["id"]
        else:
            max_id += 1
            note_id = max_id
        seen.add(note_id)
        created = _valid_ts(note.get("created_at"))
        updated = _valid_ts(note.get("updated_at"))
        note.update(id=note_id, created_at=created,
                    updated_at=updated if updated is not None
                    else created)
        notes.append(note)
    return notes


def validate_text(value) -> str:
    if not isinstance(value, str):
        raise NoteError(400, "text_requerido")
    text = value.strip()
    if not text:
        raise NoteError(400, "text_requerido")
    if len(text) > MAX_TEXT_CHARS:
        raise NoteError(413, "texto_demasiado_largo",
                        max_chars=MAX_TEXT_CHARS)
    return text


class NoteStore:
    """Persistencia JSON atómica con lock (el servidor es threaded)."""

    def __init__(self, data_dir: Path, clock=time.time):
        self.data_dir = Path(data_dir)
        self.notes_path = self.data_dir / "notes.json"
        self.state_path = self.data_dir / "notes-state.json"
        self.clock = clock
        self._lock = threading.Lock()

    # -- disco ------------------------------------------------------
    def _load(self) -> list:
        try:
            raw = json.loads(self.notes_path.read_text(
                encoding="utf-8"))
        except FileNotFoundError:
            return []
        except (OSError, ValueError):
            raise NoteError(500, "datos_no_validos")
        return normalize_notes(raw)

    def _write_json(self, path: Path, payload) -> None:
        self.data_dir.mkdir(parents=True, exist_ok=True)
        tmp = path.with_suffix(".tmp")
        with tmp.open("w", encoding="utf-8") as handle:
            handle.write(json.dumps(payload, ensure_ascii=False))
            handle.flush()
            os.fsync(handle.fileno())
        tmp.replace(path)

    def _save(self, notes: list) -> None:
        self._write_json(self.notes_path, notes)

    def _reserve_id(self, notes: list) -> int:
        """Id nuevo sin reutilizar: contador persistido manda, y el
        máximo en disco cubre datos legacy sin contador."""
        stored = 0
        try:
            state = json.loads(self.state_path.read_text(
                encoding="utf-8"))
            if isinstance(state, dict) and _valid_id(
                    state.get("next_id")):
                stored = state["next_id"]
        except (OSError, ValueError):
            stored = 0
        note_id = max(stored,
                      max((n["id"] for n in notes), default=0) + 1)
        # Contador primero: un corte entre ambas escrituras deja un
        # hueco en los ids, nunca una colisión.
        self._write_json(self.state_path, {"next_id": note_id + 1})
        return note_id

    # -- operaciones --------------------------------------------------
    def list(self) -> list:
        with self._lock:
            return self._load()

    def count(self):
        try:
            return len(self.list())
        except NoteError:
            return None

    def get(self, note_id: int) -> dict:
        with self._lock:
            for note in self._load():
                if note["id"] == note_id:
                    return note
        raise NoteError(404, "nota_no_encontrada")

    def create(self, value) -> tuple[dict, int]:
        text = validate_text(value)
        with self._lock:
            notes = self._load()
            if len(notes) >= MAX_NOTES:
                raise NoteError(409, "limite_notas",
                                max_notes=MAX_NOTES)
            now = int(self.clock())
            note = {"id": self._reserve_id(notes), "text": text,
                    "created_at": now, "updated_at": now}
            notes.append(note)
            self._save(notes)
            return note, len(notes)

    def update(self, note_id: int, value) -> tuple[dict, int]:
        text = validate_text(value)
        with self._lock:
            notes = self._load()
            for note in notes:
                if note["id"] == note_id:
                    note["text"] = text
                    previous = note.get("updated_at") \
                        or note.get("created_at") or 0
                    note["updated_at"] = max(int(self.clock()),
                                              previous)
                    self._save(notes)
                    return note, len(notes)
        raise NoteError(404, "nota_no_encontrada")

    def delete(self, note_id: int) -> tuple[dict, int]:
        with self._lock:
            notes = self._load()
            for index, note in enumerate(notes):
                if note["id"] == note_id:
                    del notes[index]
                    self._save(notes)
                    return note, len(notes)
        raise NoteError(404, "nota_no_encontrada")


STORE = NoteStore(DATA)


class Handler(BaseHTTPRequestHandler):
    server_version = "PocketServerNotas"
    sys_version = ""

    def log_message(self, fmt, *args):  # sin rutas con datos en logs
        print(f"notas {self.command} {self.path.split('?')[0]}",
              flush=True)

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
        supplied = self.headers.get("Authorization", "")
        return bool(TOKEN) and hmac.compare_digest(
            supplied, f"Bearer {TOKEN}")

    def _payload(self) -> dict:
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            raise NoteError(400, "json_no_valido")
        if length < 0:
            raise NoteError(400, "json_no_valido")
        if length > MAX_BODY_BYTES:
            raise NoteError(413, "payload_demasiado_grande",
                            max_bytes=MAX_BODY_BYTES)
        try:
            payload = json.loads(self.rfile.read(length) or b"{}")
        except (ValueError, TypeError):
            raise NoteError(400, "json_no_valido")
        if not isinstance(payload, dict):
            raise NoteError(400, "json_no_valido")
        return payload

    def _route(self):
        path = unquote(urlparse(self.path).path)
        if len(path) > 1:
            path = path.rstrip("/")
        if path == "/health" and self.command == "GET":
            count = STORE.count()
            return self._json({"ok": True, "service": "notas",
                               "notes": count,
                               "data_ok": count is not None})
        if not self._authorized():
            return self._json({"error": "unauthorized"}, 401)
        parts = [p for p in path.split("/") if p]
        note_id = None
        if len(parts) == 2 and parts[0] == "notes" \
                and parts[1].isdigit():
            note_id = int(parts[1])
        try:
            if path in ("/", "/notes"):
                if self.command == "GET":
                    return self._json({"service": "notas",
                                       "notes": STORE.list()})
                if self.command == "POST":
                    note, total = STORE.create(
                        self._payload().get("text"))
                    return self._json({"note": note, "notes": total},
                                      201)
                raise NoteError(405, "metodo_no_permitido")
            if note_id is not None:
                if self.command == "GET":
                    return self._json({"note": STORE.get(note_id)})
                if self.command in ("PUT", "PATCH"):
                    note, total = STORE.update(
                        note_id, self._payload().get("text"))
                    return self._json({"note": note, "notes": total})
                if self.command == "DELETE":
                    note, total = STORE.delete(note_id)
                    return self._json({"deleted": note,
                                       "notes": total})
                raise NoteError(405, "metodo_no_permitido")
            if len(parts) == 2 and parts[0] == "notes":
                raise NoteError(404, "nota_no_encontrada")
            raise NoteError(404, "not_found")
        except NoteError as exc:
            return self._json(exc.payload, exc.status)

    do_GET = _route
    do_POST = _route
    do_PUT = _route
    do_PATCH = _route
    do_DELETE = _route


if __name__ == "__main__":
    DATA.mkdir(parents=True, exist_ok=True)
    print(f"notas escuchando en 127.0.0.1:{PORT}", flush=True)
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
