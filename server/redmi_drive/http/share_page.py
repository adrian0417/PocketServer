"""Página pública mínima de un enlace temporal (1.12.0).

Sin JavaScript ni recursos externos: solo nombre, nº/tamaño,
caducidad y botón de descarga del objetivo. Nunca lista el resto
del Drive. Todo texto del usuario va escapado.
"""
from __future__ import annotations

import html
import time

from ..i18n import format_bytes, format_date, plural, t

_STYLE = """
:root{color-scheme:light dark}
body{font-family:system-ui,-apple-system,'Segoe UI',sans-serif;margin:0;
padding:24px;background:#f4f6fb;color:#17202b;display:flex;
justify-content:center}
main{max-width:520px;width:100%;background:#fff;border:1px solid #d8dee9;
border-radius:20px;padding:28px 24px;box-sizing:border-box}
h1{font-size:22px;margin:0 0 8px;overflow-wrap:anywhere}
p{color:#4b5a6a;line-height:1.5}
a.download{display:block;min-height:48px;box-sizing:border-box;text-align:center;background:#2563eb;color:#fff;
text-decoration:none;font-weight:600;padding:14px 20px;border-radius:14px;
margin-top:20px}
:focus-visible{outline:3px solid #2563eb;outline-offset:2px}
.note{font-size:.9rem;margin-top:16px}
@media(prefers-color-scheme:dark){body{background:#0e141d;color:#e8eef6}
main{background:#17202b;border-color:#2b3a4d}p{color:#a9b8c8}}
"""


def _remaining(expires_at: int, now: int, locale: str) -> str:
    seconds = max(0, expires_at - now)
    if seconds >= 3600:
        return plural("hours", seconds // 3600, locale)
    return plural("minutes", max(1, seconds // 60), locale)


def render_share_page(target, token: str, *, now: int,
                      locale: str = "es") -> str:
    share = target.share
    kind_label = t({
        "file": "share.file", "folder": "share.folder",
        "album": "share.album",
    }.get(share["target_type"], "share.other"), locale)
    count_text = plural("files", target.file_count, locale)
    expires_local = format_date(share["expires_at"], locale)
    remaining_downloads = share.get("downloads_remaining")
    downloads_text = (
        "" if remaining_downloads is None else
        "<p>" + t("share.downloads_left", locale,
                  count=remaining_downloads) + "</p>")
    name = html.escape(target.display_name)
    return f"""<!DOCTYPE html>
<html lang="{locale}"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="referrer" content="no-referrer">
<title>{name} · NestStore</title>
<style>{_STYLE}</style></head><body><main>
<p>{kind_label} · {t("share.lan_only", locale)}</p>
<h1>{name}</h1>
<p>{count_text} · {format_bytes(target.total_size, locale)}</p>
<p>{t("share.expires", locale, date=expires_local,
      remaining=_remaining(share["expires_at"], now, locale))}</p>
{downloads_text}
<a class="download" href="/s/{html.escape(token, quote=True)}/download" download>{t("action.download", locale)}</a>
<p class="note">{t("share.note", locale)}</p>
</main></body></html>"""


def render_share_unavailable(locale: str = "es") -> str:
    return f"""<!DOCTYPE html>
<html lang="{locale}"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="referrer" content="no-referrer">
<title>{t("share.unavailable", locale)} · NestStore</title>
<style>{_STYLE}</style></head><body><main>
<h1>{t("share.unavailable", locale)}</h1>
<p>{t("share.unavailable_help", locale)}</p>
</main></body></html>"""
