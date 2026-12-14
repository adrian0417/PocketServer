from __future__ import annotations

import base64
import json

from ..db import Database
from ..errors import ValidationError
from ..repositories.activity import ACTIVITY_EVENTS, ActivityRepository
from ..validation import parse_int

_CURSOR_TAG = "activity-v1"

# Categorías comprensibles para el filtro de la APK.
CATEGORIES = {
    "uploads": ("upload",),
    "trash": ("trash", "restore", "purge", "bulk_trash",
              "bulk_restore", "bulk_purge"),
    "albums": ("album_create", "album_update", "album_delete",
               "album_add", "album_remove"),
    "shares": ("share_create", "share_revoke", "share_download"),
    "files": ("favorite", "unfavorite", "rename", "move",
              "folder_create", "folder_rename", "folder_delete",
              "version_create", "version_restore", "tag_add",
              "tag_remove", "comment_add", "comment_update",
              "comment_delete", "cleanup_trash", "cleanup_restore"),
}


def encode_activity_cursor(item_id: int) -> str:
    raw = json.dumps([_CURSOR_TAG, int(item_id)],
                     separators=(",", ":")).encode()
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


def decode_activity_cursor(cursor: str) -> int:
    try:
        if not isinstance(cursor, str) or not cursor or len(cursor) > 256:
            raise ValueError
        padded = cursor + "=" * (-len(cursor) % 4)
        payload = json.loads(base64.urlsafe_b64decode(padded))
        if (not isinstance(payload, list) or len(payload) != 2
                or payload[0] != _CURSOR_TAG
                or not isinstance(payload[1], int)
                or isinstance(payload[1], bool) or payload[1] <= 0):
            raise ValueError
        return payload[1]
    except Exception:
        raise ValidationError("Cursor no válido", code="invalid_cursor")


class ActivityService:
    """GET /api/activity: paginada por cursor (id DESC), filtrable por
    categoría o evento. Sin IP, sin tokens, sin rutas físicas."""

    def __init__(self, db: Database, activity: ActivityRepository):
        self.db = db
        self.activity = activity

    def list_activity(self, query: dict) -> dict:
        def first(key):
            values = query.get(key)
            return values[0] if values else None

        limit = parse_int(first("limit"), 50, minimum=1, maximum=200,
                          field="limit")
        cursor = first("cursor")
        before_id = decode_activity_cursor(cursor) if cursor else None
        events = None
        category = (first("category") or "").strip().lower()
        event = (first("event") or "").strip().lower()
        if category:
            if category not in CATEGORIES:
                raise ValidationError(
                    "category no válida (uploads|trash|albums|shares|files)",
                    code="invalid_category")
            events = list(CATEGORIES[category])
        if event:
            if event not in ACTIVITY_EVENTS:
                raise ValidationError("event no válido",
                                      code="invalid_event")
            events = [event]
        with self.db.connect() as conn:
            if not self.activity.table_exists(conn, "activity_log"):
                return {"activity": [], "next_cursor": None}
            rows = self.activity.list_page(
                conn, before_id=before_id, limit=limit + 1, events=events)
        page = rows[:limit]
        return {
            "activity": [{
                "id": r["id"],
                "event": r["event"],
                "target_type": r["target_type"],
                "target_id": r["target_id"],
                "target_name": r["target_name"],
                "item_count": r["item_count"],
                "created_at": r["created_at"],
            } for r in page],
            "next_cursor": (encode_activity_cursor(page[-1]["id"])
                            if len(rows) > limit and page else None),
        }
