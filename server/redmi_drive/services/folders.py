from __future__ import annotations

import sqlite3

from ..db import Database
from ..errors import ConflictError, NotFoundError, ValidationError
from ..http.serializers import folder_to_dict
from ..repositories import (ActivityRepository, FolderRepository,
                            ShareRepository)
from ..validation import now_ts, safe_folder_name, safe_folder_path


class FolderService:
    def __init__(self, db: Database, folders: FolderRepository,
                 audit=None, shares: ShareRepository | None = None,
                 activity=None):
        self.db = db
        self.folders = folders
        self.audit = audit
        self.shares = shares or ShareRepository(db)
        self.activity = activity or ActivityRepository(db)

    def resolve_path(self, conn, path: str) -> tuple[str | None, str]:
        clean = safe_folder_path(path)
        return self.folders.ensure_path(conn, clean), clean

    def resolve_id(self, conn, folder_id) -> tuple[str | None, str]:
        if folder_id in (None, "", "root"):
            return None, ""
        row = self.folders.get_live(conn, str(folder_id))
        if not row:
            raise NotFoundError("Carpeta no encontrada")
        return row["id"], row["path"]

    def _enriched(self, conn) -> list[dict]:
        """Todas las carpetas vivas con agregados recursivos.

        3 consultas en total (carpetas, agregados directos, portadas) y
        propagación hijo->padre en memoria: sin N+1 aunque el árbol
        crezca. Orden de salida: por ruta, como antes.
        """
        rows = self.folders.list_live(conn)
        direct = self.folders.direct_aggregates(conn)
        by_id = {r["id"]: r for r in rows}
        children: dict[str, list[str]] = {}
        for r in rows:
            if r["parent_id"] in by_id:
                children.setdefault(r["parent_id"], []).append(r["id"])
        memo: dict[str, dict] = {}

        def aggregate(folder_id: str, seen: frozenset) -> dict:
            if folder_id in memo:
                return memo[folder_id]
            base = direct.get(folder_id, {})
            result = {
                "recursive_file_count": base.get("live_count", 0),
                "recursive_size": base.get("live_size", 0),
                "recursive_trashed_count": base.get("trashed_count", 0),
                "latest_file_at": base.get("latest_at"),
                "cover_file_id": base.get("cover_file_id"),
                "_cover_at": base.get("cover_at"),
                "nonempty_child_folder_count": 0,
            }
            if folder_id not in seen:  # ciclo defensivo: no recursar
                for child_id in children.get(folder_id, []):
                    child = aggregate(child_id, seen | {folder_id})
                    result["recursive_file_count"] += child["recursive_file_count"]
                    result["recursive_size"] += child["recursive_size"]
                    result["recursive_trashed_count"] += child["recursive_trashed_count"]
                    if child["recursive_file_count"] > 0:
                        result["nonempty_child_folder_count"] += 1
                    latest = child["latest_file_at"]
                    if latest is not None and (
                        result["latest_file_at"] is None
                        or latest > result["latest_file_at"]
                    ):
                        result["latest_file_at"] = latest
                    cover_at = child["_cover_at"]
                    if child["cover_file_id"] and (
                        result["_cover_at"] is None
                        or (cover_at or 0) > result["_cover_at"]
                    ):
                        result["cover_file_id"] = child["cover_file_id"]
                        result["_cover_at"] = cover_at
            memo[folder_id] = result
            return result

        enriched = []
        for r in rows:
            extra = dict(aggregate(r["id"], frozenset()))
            extra.pop("_cover_at", None)
            enriched.append(folder_to_dict(r, extra))
        return enriched

    def list_folders(self, parent_id=None) -> dict:
        with self.db.connect() as conn:
            if parent_id and parent_id not in ("root", ""):
                if not self.folders.get_live(conn, parent_id):
                    raise NotFoundError("Carpeta no encontrada")
            folders = self._enriched(conn)
        if parent_id in ("root", ""):
            folders = [f for f in folders if f["parent_id"] is None]
        elif parent_id:
            folders = [f for f in folders if f["parent_id"] == parent_id]
        return {"folders": folders}

    def get_folder(self, folder_id: str) -> dict:
        with self.db.connect() as conn:
            rows = [f for f in self._enriched(conn) if f["id"] == folder_id]
        if not rows:
            raise NotFoundError("Carpeta no encontrada")
        return {"folder": rows[0]}

    def create_folder(self, payload: dict, *, auth=None) -> dict:
        # Accept {name,parent_id}, {path} or {name,parent_path} for reuse.
        with self.db.connect() as conn:
            if payload.get("path") and not payload.get("name"):
                folder_id, _ = self.resolve_path(conn, str(payload["path"]))
                if not folder_id:
                    raise ValidationError("Ruta de carpeta no válida")
                row = self.folders.get_live(conn, folder_id)
                return {"folder": folder_to_dict(row)}
            name = safe_folder_name(payload.get("name"))
            if "parent_id" in payload:
                parent_id, parent_path = self.resolve_id(conn, payload.get("parent_id"))
            elif payload.get("parent_path"):
                parent_id, parent_path = self.resolve_path(conn, str(payload["parent_path"]))
            else:
                parent_id, parent_path = None, ""
            path = f"{parent_path}/{name}" if parent_path else name
            existing = self.folders.get_by_path(conn, path)
            if existing:
                raise ConflictError("Ya existe una carpeta con ese nombre", folder=folder_to_dict(existing))
            try:
                row = self.folders.create(conn, name, parent_id, path)
            except sqlite3.IntegrityError:
                raise ConflictError("Ya existe una carpeta con ese nombre")
            self.activity.record(
                conn, event="folder_create", target_type="folder",
                target_id=row["id"], target_name=row["path"],
                device_id=getattr(auth, "device_id", None),
                created_at=now_ts())
        return {"folder": folder_to_dict(row)}

    def update_folder(self, folder_id: str, payload: dict, *,
                      auth=None) -> dict:
        with self.db.connect() as conn:
            row = self.folders.get_live(conn, folder_id)
            if not row:
                raise NotFoundError("Carpeta no encontrada")
            name = safe_folder_name(payload["name"]) if "name" in payload else row["name"]
            if "parent_id" in payload:
                parent_id, parent_path = self.resolve_id(conn, payload.get("parent_id"))
            elif "parent_path" in payload:
                parent_id, parent_path = self.resolve_path(conn, str(payload.get("parent_path") or ""))
            else:
                parent_id = row["parent_id"]
                parent_path = row["path"].rsplit("/", 1)[0] if "/" in row["path"] else ""
            if parent_id == folder_id:
                raise ConflictError("Una carpeta no puede ser su propio padre")
            descendant_ids = {r["id"] for r in self.folders.descendants(conn, folder_id)}
            if parent_id in descendant_ids:
                raise ConflictError("No se puede mover una carpeta dentro de un descendiente")
            new_path = f"{parent_path}/{name}" if parent_path else name
            conflict = self.folders.get_by_path(conn, new_path)
            if conflict and conflict["id"] != folder_id:
                raise ConflictError("Ya existe una carpeta con ese nombre")
            old_path = row["path"]
            ts = now_ts()
            try:
                conn.execute(
                    "UPDATE folders SET name=?, parent_id=?, path=?, updated_at=? WHERE id=?",
                    (name, parent_id, new_path, ts, folder_id),
                )
            except sqlite3.IntegrityError:
                raise ConflictError("Ya existe una carpeta con ese nombre")
            if old_path != new_path:
                self._rewrite_descendant_paths(conn, old_path, new_path, ts)
            updated = self.folders.get_live(conn, folder_id)
            if old_path != new_path:
                self.activity.record(
                    conn, event="folder_rename", target_type="folder",
                    target_id=folder_id, target_name=new_path,
                    device_id=getattr(auth, "device_id", None),
                    created_at=ts)
        return {"folder": folder_to_dict(updated)}

    @staticmethod
    def _rewrite_descendant_paths(conn, old_path: str, new_path: str, ts: int) -> None:
        prefix = old_path + "/"
        for row in conn.execute(
            "SELECT id,path FROM folders WHERE deleted_at IS NULL AND path LIKE ?", (prefix + "%",)
        ).fetchall():
            conn.execute(
                "UPDATE folders SET path=?, updated_at=? WHERE id=?",
                (new_path + row["path"][len(old_path):], ts, row["id"]),
            )
        for table in ("files", "uploads"):
            for row in conn.execute(
                f"SELECT id,folder FROM {table} WHERE folder=? OR folder LIKE ?",
                (old_path, prefix + "%"),
            ).fetchall():
                conn.execute(
                    f"UPDATE {table} SET folder=? WHERE id=?",
                    (new_path + row["folder"][len(old_path):], row["id"]),
                )
        conn.execute("UPDATE files SET updated_at=? WHERE folder=? OR folder LIKE ?",
                     (ts, new_path, new_path + "/%"))

    def delete_folder(self, folder_id: str, *, auth=None) -> dict:
        with self.db.connect() as conn:
            row = self.folders.get_live(conn, folder_id)
            if not row:
                raise NotFoundError("Carpeta no encontrada")
            child_folders, files = self.folders.content_counts(conn, folder_id)
            if child_folders or files:
                raise ConflictError(
                    "La carpeta no está vacía",
                    child_folder_count=child_folders,
                    file_count=files,
                )
            ts = now_ts()
            conn.execute(
                "UPDATE folders SET deleted_at=?, updated_at=? WHERE id=?",
                (ts, ts, folder_id),
            )
            self.activity.record(
                conn, event="folder_delete", target_type="folder",
                target_id=folder_id, target_name=row["path"],
                device_id=getattr(auth, "device_id", None),
                created_at=ts)
            # Borrar la carpeta invalida sus enlaces temporales.
            revoked = self.shares.revoke_for_targets(
                conn, "folder", [folder_id], ts)
            if revoked and self.audit is not None:
                self.audit.record(
                    conn, event="share_revoke", device_id=None, ip=None,
                    detail=f"target_type=folder shares={revoked} "
                           "reason=target_deleted",
                    created_at=ts)
        return {"deleted": True, "id": folder_id}
