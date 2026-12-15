"""Experiencia por servicios + búsqueda global (1.26.0, bloque 5).

Inicio por servicios y búsqueda global agregada sin duplicar lógica:
archivos reutilizan SearchService (nombre/OCR/etiquetas), documentos
y música son la clasificación por MIME de esos mismos resultados,
notas se leen del directorio propio del servicio (solo si está
instalado; nunca se arranca un servicio para buscar) y servicios
salen del catálogo del runtime. Todo acotado y de solo lectura.
"""
from __future__ import annotations

import json
from pathlib import Path

from ..analysis import fold
from ..errors import ValidationError
from ..i18n import format_bytes, plural, t

QUICK_ACTIONS = (
    # Sin Search: la búsqueda global ya está encima.
    {"id": "upload", "target": "sync", "icon": "upload"},
    {"id": "gallery", "target": "gallery", "icon": "gallery"},
    {"id": "notes", "target": "service:notas", "icon": "notes"},
    {"id": "backups", "target": "backups", "icon": "backup"},
    {"id": "settings", "target": "settings", "icon": "settings"},
)
_DOC_MIMES = ("application/pdf", "text/plain", "text/markdown",
              "application/msword",
              "application/vnd.openxmlformats-officedocument."
              "wordprocessingml.document",
              "application/vnd.ms-excel",
              "application/vnd.openxmlformats-officedocument."
              "spreadsheetml.sheet",
              "application/vnd.ms-powerpoint",
              "application/vnd.openxmlformats-officedocument."
              "presentationml.presentation")


def classify_file(entry: dict) -> str:
    mime = str(entry.get("mime") or "")
    if mime.startswith("audio/"):
        return "music"
    if mime in _DOC_MIMES or mime.startswith("text/"):
        return "documents"
    return "files"


def service_state_key(service: dict) -> str:
    if service.get("id") == "drive":
        return "service.state.resident"
    if not service.get("installed"):
        return "service.state.available"
    if not service.get("enabled"):
        return "service.state.disabled"
    if service.get("status") == "running" or service.get("healthy"):
        return "service.state.running"
    return "service.state.stopped"


def localize_service(service: dict, locale: str) -> dict:
    sid = str(service.get("id") or "")
    name_key, desc_key = f"service.{sid}", f"service.{sid}.desc"
    return {
        "id": sid,
        "name": t(name_key, locale) if name_key != t(name_key, "es")
        or sid in ("drive", "notas", "voz", "asistente",
                    "sensores")
        else service.get("name") or sid,
        "description": (t(desc_key, locale)
                        if sid in ("drive", "notas", "voz",
                                   "asistente", "sensores")
                        else service.get("description") or ""),
        "category": service.get("category") or "",
        "installed": bool(service.get("installed", sid == "drive")),
        "enabled": bool(service.get("enabled", sid == "drive")),
        "status": service.get("status") or "stopped",
        "state_label": t(service_state_key(service), locale),
        "version": service.get("installed_version")
        or service.get("available_version") or service.get("version"),
        "update_available": bool(service.get("update_available")),
        "proxy_path": service.get("proxy_path") or f"/svc/{sid}/",
        "data_bytes": service.get("data_bytes") or 0,
        "data_label": format_bytes(service.get("data_bytes") or 0,
                                   locale),
    }


def quick_actions(locale: str) -> list:
    return [{**a, "label": t(f"action.{a['id']}", locale)}
            for a in QUICK_ACTIONS]


class ExperienceService:
    def __init__(self, *, search=None, home=None, runtime=None,
                 data_dir=None, notes_path=None):
        self.search = search
        self.home_service = home
        self.runtime = runtime
        self.data_dir = Path(data_dir) if data_dir else None
        self.notes_path = Path(notes_path) if notes_path else None

    # -- catálogo ---------------------------------------------------
    def _services(self, locale: str) -> list:
        raw = []
        if self.runtime is not None:
            try:
                raw = self.runtime.catalog().get("services") or []
            except Exception:
                raw = []
        if not raw:
            raw = [{"id": "drive", "name": "NestStore Drive",
                    "installed": True, "enabled": True,
                    "status": "running"}]
        order = {"drive": 0, "notas": 1, "voz": 2,
                 "asistente": 3, "sensores": 4}
        services = [localize_service(s, locale) for s in raw]
        return sorted(services,
                      key=lambda s: (order.get(s["id"], 99), s["id"]))

    def home(self, locale: str = "es") -> dict:
        services = self._services(locale)
        base = {}
        if self.home_service is not None:
            try:
                base = self.home_service.home()
            except Exception:
                base = {}
        counts = base.get("counts") or {}
        return {
            "locale": locale,
            "title": t("home.title", locale),
            "subtitle": t("home.subtitle", locale),
            "quick_actions": quick_actions(locale),
            "quick_actions_label": t("home.quick_actions", locale),
            "services": services,
            "services_label": t("home.services", locale),
            "services_summary": plural("services", len(services),
                                       locale),
            "recent_files": base.get("recent_files") or [],
            "recent_label": t("home.recent", locale),
            "counts": counts,
            "files_summary": plural(
                "files", int(counts.get("live_files") or 0), locale),
            "search": {"label": t("search.global", locale),
                       "hint": t("search.hint", locale),
                       "placeholder": t("search.placeholder", locale)},
            "accessibility": {"label": t("a11y.title", locale),
                              "help": t("a11y.help", locale)},
            "language": {"label": t("language.title", locale),
                         "help": t("language.help", locale),
                         "options": [
                             {"id": "system",
                              "label": t("language.system", locale)},
                             {"id": "es",
                              "label": t("language.es", locale)},
                             {"id": "en",
                              "label": t("language.en", locale)}]},
        }

    # -- notas (solo lectura, sin arrancar el servicio) -------------
    def _notes(self, services: list) -> list:
        installed = any(s["id"] == "notas" and s["installed"]
                        for s in services)
        path = self.notes_path
        if path is None and self.data_dir is not None:
            path = (self.data_dir / "services" / "notas" / "data"
                    / "notes.json")
        if path is None or (self.runtime is not None and not installed):
            return []
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return []
        if not isinstance(data, list):
            return []
        return [n for n in data if isinstance(n, dict)]

    # -- búsqueda global --------------------------------------------
    def global_search(self, query: dict, locale: str = "es") -> dict:
        q = ((query.get("q") or [""])[0] or "").strip()
        if len(q) > 200:
            raise ValidationError("q demasiado larga",
                                  code="invalid_query")
        try:
            limit = int((query.get("limit") or ["20"])[0])
        except (TypeError, ValueError):
            limit = 20
        limit = max(1, min(60, limit))
        services = self._services(locale)
        needle = fold(q)

        matched_services = [
            s for s in services
            if not needle or needle in fold(
                f"{s['id']} {s['name']} {s['description']} "
                f"{s['category']}")][:limit]

        groups: dict[str, list] = {"files": [], "documents": [],
                                   "music": []}
        total_files = 0
        if self.search is not None and q:
            found = self.search.search(
                {"q": [q], "limit": [str(limit * 3)]})
            total_files = int(found.get("total") or 0)
            for entry in found.get("files") or []:
                group = classify_file(entry)
                if len(groups[group]) < limit:
                    groups[group].append({
                        "id": entry.get("id"),
                        "name": entry.get("name"),
                        "mime": entry.get("mime"),
                        "size": entry.get("size"),
                        "size_label": format_bytes(
                            entry.get("size") or 0, locale),
                        "folder": entry.get("folder") or "",
                        "favorite": bool(entry.get("favorite")),
                        "is_motion": bool(entry.get("is_motion")),
                        "motion_duration_ms":
                            entry.get("motion_duration_ms"),
                        "matched_in": entry.get("matched_in") or [],
                        "snippet": entry.get("ocr_snippet") or "",
                        "open_path": f"/api/files/{entry.get('id')}/"
                                     "download",
                    })

        notes = []
        for note in reversed(self._notes(services)):
            text = str(note.get("text") or "")
            if needle and needle not in fold(text):
                continue
            notes.append({"id": note.get("id"), "text": text[:500],
                          "text_truncated": len(text) > 500,
                          "created_at": note.get("created_at"),
                          "updated_at": note.get("updated_at")
                          or note.get("created_at"),
                          "open_path": "/svc/notas/notes"})
            if len(notes) >= limit:
                break

        ordered = []
        for gid, items in (("services", matched_services),
                           ("files", groups["files"]),
                           ("documents", groups["documents"]),
                           ("music", groups["music"]),
                           ("notes", notes)):
            if items:
                ordered.append({
                    "id": gid,
                    "label": t(f"search.group.{gid}", locale),
                    "count": len(items), "items": items})
        total = sum(g["count"] for g in ordered)
        return {
            "locale": locale, "query": q, "total": total,
            "total_label": plural("results", total, locale),
            "total_files_matched": total_files,
            "groups": ordered,
            "empty_label": t("search.none", locale) if not total
            else "",
            "quick_actions": quick_actions(locale),
        }
