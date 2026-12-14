from __future__ import annotations

from pathlib import Path

from ..taken_at import effective_taken_source
from ..validation import now_ts, parse_scopes, sanitize_album_theme


def _get(row, key, default=None):
    try:
        return row[key]
    except (KeyError, IndexError):
        return default


def file_to_dict(row) -> dict:
    taken_at = _get(row, "taken_at")
    return {
        "id": row["id"],
        "name": row["name"],
        "folder": row["folder"],
        "folder_id": _get(row, "folder_id"),
        "owner_user_id": _get(row, "owner_user_id"),
        "space_id": _get(row, "space_id"),
        "mime": row["mime"],
        "size": row["size"],
        "sha256": row["sha256"],
        "status": row["status"],
        "favorite": bool(_get(row, "favorite", 0)),
        "has_thumbnail": bool(row["thumb_path"]),
        "has_preview": bool(row["preview_path"]),
        "derivative_error": row["derivative_error"],
        "created_at": row["created_at"],
        # Fecha de captura: taken_at null si se desconoce;
        # timeline_at es la clave de orden de la timeline y
        # taken_source es la fuente real (1.10.1: exif/mediastore/
        # container/pdf/date_modified/filename), "capture" si es un
        # taken_at legacy sin fuente y "upload" si no hay fecha.
        "taken_at": taken_at,
        "timeline_at": taken_at if taken_at is not None else row["created_at"],
        "taken_source": effective_taken_source(
            taken_at, _get(row, "taken_source")),
        "updated_at": _get(row, "updated_at", row["created_at"]),
        "backup_ready_at": row["backup_ready_at"],
        "backed_up_at": row["backed_up_at"],
        "deleted_at": row["deleted_at"],
        "trashed": row["deleted_at"] is not None,
        # Trash age at serialization time (null when live) so clients
        # can show "en papelera desde hace X" without clock math.
        # Detalles ricos (1.14.0): nulos si se desconocen; la
        # ubicación EXIF nunca viaja aquí (solo opt-in en detalle).
        "version_no": _get(row, "version_no", 1) or 1,
        "device_id": _get(row, "device_id"),
        "width": _get(row, "width"),
        "height": _get(row, "height"),
        "duration_ms": _get(row, "duration_ms"),
        "codec": _get(row, "codec"),
        # Foto en movimiento (1.27.0): is_motion siempre bool en la
        # API (NULL interno = backfill pendiente se lee como false);
        # offset/longitud/duración del MP4 embebido o null.
        "is_motion": bool(_get(row, "is_motion", 0)),
        "motion_offset": _get(row, "motion_offset")
        if _get(row, "is_motion", 0) else None,
        "motion_length": _get(row, "motion_length")
        if _get(row, "is_motion", 0) else None,
        "motion_duration_ms": _get(row, "motion_duration_ms")
        if _get(row, "is_motion", 0) else None,
        "trashed_age_seconds": (
            max(0, now_ts() - row["deleted_at"])
            if row["deleted_at"] is not None else None
        ),
    }


def folder_to_dict(row, extra: dict | None = None) -> dict:
    result = {
        "id": row["id"],
        "parent_id": row["parent_id"],
        "name": row["name"],
        "path": row["path"],
        "created_at": row["created_at"],
        "updated_at": row["updated_at"],
        "deleted_at": row["deleted_at"],
        "child_folder_count": _get(row, "child_folder_count"),
        "file_count": _get(row, "file_count"),
    }
    if extra:
        # Agregados recursivos (servidor 1.9.0): la carpeta es el reflejo
        # de la ruta local subida; recursive_file_count=0 => vacía en
        # vista normal (sin vivos ni en descendientes; la papelera no
        # cuenta como contenido). cover_file_id: miniatura reciente.
        result.update(extra)
    return result


def upload_to_dict(row) -> dict:
    return {
        "upload_id": row["id"],
        "id": row["id"],
        "name": row["name"],
        "folder": row["folder"],
        "folder_id": _get(row, "folder_id"),
        "owner_user_id": _get(row, "owner_user_id"),
        "space_id": _get(row, "space_id"),
        "mime": row["mime"],
        "offset": row["offset"],
        "size": row["expected_size"],
        "status": row["status"],
        "file_id": row["file_id"],
        "taken_at": _get(row, "taken_at"),
        "taken_source": effective_taken_source(
            _get(row, "taken_at"), _get(row, "taken_source")),
        "created_at": row["created_at"],
        "updated_at": row["updated_at"],
    }


def album_to_dict(row) -> dict:
    """Álbum tematizado con agregados de archivos VIVOS.

    ``cover_file_id`` es la portada EFECTIVA: la elegida si
    ``cover_mode=chosen`` y sigue siendo miembro vivo; si no, la
    automática (vivo reciente con miniatura). ``chosen_cover_file_id``
    conserva la elección aunque ahora caiga a la automática, para
    recuperarla si el archivo vuelve. Filas legacy sin tema
    serializan los defectos minimal/default/auto/fecha descendente,
    así los clientes viejos ven lo mismo de siempre más campos que
    ignoran. ``cover_file_id``/``latest_at`` pueden ser null en un
    álbum vacío; sin agregados, conteos a cero.
    """
    theme = sanitize_album_theme(row)
    auto_cover = _get(row, "auto_cover_file_id", _get(row, "cover_file_id"))
    chosen_live = bool(_get(row, "chosen_cover_is_live", 0))
    cover = theme["chosen_cover_file_id"] \
        if theme["cover_mode"] == "chosen" and chosen_live else auto_cover
    return {
        "id": row["id"],
        "name": row["name"],
        "created_at": row["created_at"],
        "updated_at": row["updated_at"],
        "file_count": _get(row, "file_count", 0) or 0,
        "total_size": _get(row, "total_size", 0) or 0,
        "cover_file_id": cover,
        "auto_cover_file_id": auto_cover,
        "latest_at": _get(row, "latest_at"),
        "template": theme["template"],
        "description": theme["description"],
        "accent": theme["accent"],
        "cover_mode": theme["cover_mode"],
        "chosen_cover_file_id": theme["chosen_cover_file_id"],
        "cover_is_chosen": cover is not None
        and theme["cover_mode"] == "chosen" and chosen_live,
        "sort_order": theme["sort_order"],
    }


def device_to_dict(row) -> dict:
    """Serialize a device row. Deliberately never includes token_hash."""
    return {
        "id": row["id"],
        "name": row["name"],
        "scopes": parse_scopes(_get(row, "scopes", "drive")),
        "created_at": row["created_at"],
        "last_used_at": _get(row, "last_used_at"),
        "revoked_at": _get(row, "revoked_at"),
        "user_id": _get(row, "user_id"),
    }


def backup_to_dict(row, package_available: bool | None = None) -> dict:
    """Serialize a backup row.

    ``status`` is ``ready`` (unconfirmed, package on disk), ``missing``
    (unconfirmed, package gone: it can neither be downloaded nor
    confirmed) or ``confirmed``. A confirmed package may legitimately be
    deleted locally after the external copy, so confirmed backups keep
    ``status="confirmed"`` and report that via ``package_available``.
    """
    if package_available is None:
        package_path = _get(row, "package_path")
        package_available = bool(package_path) and Path(package_path).is_file()
    confirmed = row["confirmed_at"] is not None
    if confirmed:
        status = "confirmed"
    elif package_available:
        status = "ready"
    else:
        status = "missing"
    return {
        "id": row["id"],
        "filename": row["filename"],
        "size": row["size"],
        "sha256": row["package_sha256"],
        "file_count": row["file_count"],
        "created_at": row["created_at"],
        "confirmed_at": row["confirmed_at"],
        "confirmed": confirmed,
        # C3: paquete cifrado .rdbk opcional junto al .tar.gz.
        "encrypted_filename": _get(row, "encrypted_filename"),
        "encrypted_sha256": _get(row, "encrypted_sha256"),
        "encrypted_size": _get(row, "encrypted_size"),
        "encrypted_at": _get(row, "encrypted_at"),
        "encrypted_available": bool(_get(row, "encrypted_filename")),
        "status": status,
        "package_available": package_available,
        # Fiabilidad (1.25.0): evidencia de la copia externa, sin
        # rutas ni secretos (etiqueta libre acotada del dueño).
        "confirm_evidence_type": _get(row, "confirm_evidence_type"),
        "confirm_destination_label":
            _get(row, "confirm_destination_label"),
    }


def share_to_dict(row, *, now: int | None = None, target_name=None,
                  file_count=None, total_size=None,
                  target_exists: bool = True) -> dict:
    """Enlace temporal sin token ni hash, con estado calculado.

    Precedencia: revoked > expired > exhausted > target_missing >
    active. ``target_name`` es el nombre actual si el objetivo vive;
    si no, el snapshot de creación.
    """
    ts = now_ts() if now is None else now
    max_downloads = _get(row, "max_downloads")
    download_count = _get(row, "download_count", 0) or 0
    if _get(row, "revoked_at") is not None:
        status = "revoked"
    elif row["expires_at"] <= ts:
        status = "expired"
    elif max_downloads is not None and download_count >= max_downloads:
        status = "exhausted"
    elif not target_exists:
        status = "target_missing"
    else:
        status = "active"
    return {
        "id": row["id"],
        "target_type": row["target_type"],
        "target_id": row["target_id"],
        "target_name": target_name if target_name is not None
        else _get(row, "target_name"),
        "target_exists": target_exists,
        "status": status,
        "created_at": row["created_at"],
        "expires_at": row["expires_at"],
        "max_downloads": max_downloads,
        "download_count": download_count,
        "downloads_remaining": (None if max_downloads is None
                                else max(0, max_downloads - download_count)),
        "revoked_at": _get(row, "revoked_at"),
        "last_download_at": _get(row, "last_download_at"),
        "created_by_device_id": _get(row, "created_by_device_id"),
        "file_count": file_count,
        "total_size": total_size,
    }


def version_to_dict(row, *, current_version_no=None) -> dict:
    return {
        "id": row["id"], "file_id": row["file_id"],
        "version_no": row["version_no"], "name": row["name"],
        "mime": row["mime"], "size": row["size"],
        "sha256": row["sha256"],
        "has_thumbnail": bool(_get(row, "thumb_path")),
        "has_preview": bool(_get(row, "preview_path")),
        "device_id": _get(row, "device_id"),
        "source": _get(row, "source", "upload"),
        "created_at": row["created_at"],
        "is_current": current_version_no is not None
        and row["version_no"] == current_version_no,
    }


def tag_to_dict(row) -> dict:
    return {"id": row["id"], "name": row["name"],
            "created_at": _get(row, "created_at"),
            "file_count": _get(row, "file_count"),
            "album_count": _get(row, "album_count")}


def comment_to_dict(row) -> dict:
    return {"id": row["id"], "target_type": row["target_type"],
            "target_id": row["target_id"], "body": row["body"],
            "device_id": _get(row, "device_id"),
            "created_at": row["created_at"],
            "updated_at": row["updated_at"]}
