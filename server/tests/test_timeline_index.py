"""Índice timeline completo para el scrubber (1.28.0).

Contrato: GET /api/timeline/index (+ alias /api/v1/timeline/index,
autenticado scope drive) -> {ok,total,min_at,max_at,
tz_offset_minutes,sections:[{year,month,count,min_at,max_at,offset,
cursor}]} en orden descendente por COALESCE(taken_at,created_at),
con el rango completo (también fechas antiguas no cargadas),
offset acumulado y cursor de salto compatible con GET /api/timeline.
Mismos filtros que la timeline (timeline_query_filters): q/search,
favorite, motion/type, folder_id/folder, album_id/album, trashed.
ETag fuerte + If-None-Match -> 304.
"""
from __future__ import annotations

import sys
import unittest
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import quote

sys.path.insert(0, str(Path(__file__).resolve().parent))

from test_albums_timeline import db, make_album, set_times  # noqa: E402
from test_security import MASTER, full_request, pair  # noqa: E402
from test_server import TempDrive  # noqa: E402


def ts(year, month, day=15, hour=12):
    return int(datetime(year, month, day, hour,
                        tzinfo=timezone.utc).timestamp())


def add(drive, name, at, folder="Cam", mime="image/jpeg", *,
        taken=True):
    record, _ = drive.upload(name, folder, (name * 3).encode(), mime)
    set_times(drive, record["id"], created_at=at,
              taken_at=at if taken else None)
    return record


def index(drive, query=""):
    status, payload = drive.request(
        "GET", f"/api/timeline/index{query}")
    assert status == 200, payload
    return payload


def timeline_names(drive, query=""):
    status, payload = drive.request("GET", f"/api/timeline{query}")
    assert status == 200, payload
    return [f["name"] for f in payload["files"]]


class TimelineIndexTests(unittest.TestCase):
    def test_complete_index_old_dates_offsets_and_cursor_jump(self):
        with TempDrive() as d:
            # Diciembre 2026 x2 (empate en el max_at de la sección),
            # enero 2026 x2 (empate en su max_at), junio 2020 sin
            # taken_at (manda created_at) y marzo 1995: el índice
            # llega hasta la fecha antigua sin paginar.
            add(d, "dic-a.jpg", ts(2026, 12, 20))
            add(d, "dic-b.jpg", ts(2026, 12, 20))
            add(d, "dic-c.jpg", ts(2026, 12, 2))
            add(d, "ene-a.jpg", ts(2026, 1, 31))
            add(d, "ene-b.jpg", ts(2026, 1, 31))
            add(d, "jun2020.jpg", ts(2020, 6, 10), taken=False)
            add(d, "mar1995.jpg", ts(1995, 3, 5))
            gone = add(d, "papelera.jpg", ts(2026, 12, 25))
            d.request("DELETE", f"/api/files/{gone['id']}")

            payload = index(d)
            self.assertTrue(payload["ok"])
            self.assertEqual(payload["total"], 7)  # papelera fuera
            self.assertEqual(payload["max_at"], ts(2026, 12, 20))
            self.assertEqual(payload["min_at"], ts(1995, 3, 5))
            self.assertEqual(payload["tz_offset_minutes"], 0)
            sections = payload["sections"]
            self.assertEqual(
                [(s["year"], s["month"], s["count"], s["offset"])
                 for s in sections],
                [(2026, 12, 3, 0), (2026, 1, 2, 3), (2020, 6, 1, 5),
                 (1995, 3, 1, 6)])
            self.assertEqual(sections[0]["min_at"], ts(2026, 12, 2))
            self.assertEqual(sections[0]["max_at"], ts(2026, 12, 20))
            self.assertEqual(sections[-1]["min_at"],
                             sections[-1]["max_at"])

            # limit/cursor no recortan el índice: es el rango entero.
            self.assertEqual(
                index(d, "?limit=1&cursor=basura"), payload)
            # Alias v1 idéntico.
            status, alias = d.request("GET", "/api/v1/timeline/index")
            self.assertEqual((status, alias), (200, payload))

            # Salto por cursor a cada sección: empieza exactamente
            # en su primer elemento (empates incluidos, nada de la
            # sección anterior) y sigue hasta el final.
            full = timeline_names(d, "?limit=100")
            self.assertEqual(len(full), 7)
            for section in sections:
                names = timeline_names(
                    d, "?limit=100&cursor="
                    + quote(section["cursor"], safe=""))
                self.assertEqual(names, full[section["offset"]:],
                                 section)
                self.assertEqual(len(names),
                                 payload["total"] - section["offset"])
            # La primera sección salta al principio, como sin cursor.
            self.assertEqual(
                timeline_names(
                    d, "?limit=100&cursor="
                    + quote(sections[0]["cursor"], safe="")), full)

    def test_empty_index(self):
        with TempDrive() as d:
            self.assertEqual(index(d), {
                "ok": True, "total": 0, "min_at": None,
                "max_at": None, "tz_offset_minutes": 0,
                "sections": []})

    def test_filters_match_timeline(self):
        with TempDrive() as d:
            fav = add(d, "fav-cam.jpg", ts(2026, 12, 10), "Cam")
            add(d, "otra-cam.jpg", ts(2026, 11, 10), "Cam")
            vid = add(d, "clip.mp4", ts(2026, 10, 10), "Docs",
                      "video/mp4")
            motion = add(d, "motion.jpg", ts(2026, 9, 10), "Cam")
            gone = add(d, "borrada.jpg", ts(2026, 8, 10), "Cam")
            d.request("PATCH", f"/api/files/{fav['id']}",
                      {"favorite": True})
            with db(d).connect() as conn:
                conn.execute("UPDATE files SET is_motion=1 WHERE id=?",
                             (motion["id"],))
            album = make_album(d)
            d.request("POST", f"/api/albums/{album['id']}/files",
                      {"file_ids": [fav["id"], vid["id"], gone["id"]]})
            d.request("DELETE", f"/api/files/{gone['id']}")

            def total(query):
                return index(d, query)["total"]

            self.assertEqual(total(""), 4)               # vivos
            self.assertEqual(total("?q=cam"), 3)         # carpeta
            self.assertEqual(total("?search=clip"), 1)   # alias q
            self.assertEqual(total("?favorite=true"), 1)
            self.assertEqual(total("?favorite=false"), 3)
            self.assertEqual(total("?type=video"), 1)
            self.assertEqual(total("?type=motion"), 1)
            self.assertEqual(total("?motion=1"), 1)
            self.assertEqual(total("?motion=0"), 3)
            self.assertEqual(total("?folder=Cam"), 3)
            self.assertEqual(
                total(f"?folder_id={fav['folder_id']}"), 3)
            self.assertEqual(total("?folder_id=root"), 0)
            self.assertEqual(total(f"?album_id={album['id']}"), 2)
            self.assertEqual(total(f"?album={album['id']}"), 2)
            self.assertEqual(total("?trashed=true"), 1)
            self.assertEqual(total("?trashed=all"), 5)
            self.assertEqual(total("?trashed=false"), 4)
            # Combinados (AND) como en la timeline.
            self.assertEqual(total("?folder=Cam&favorite=false"), 2)

            # La timeline honra los mismos filtros nuevos y el
            # cursor del índice filtrado salta dentro de ese conjunto.
            self.assertEqual(
                timeline_names(d, "?folder=Docs"), ["clip.mp4"])
            self.assertEqual(
                timeline_names(d, f"?album_id={album['id']}"),
                ["fav-cam.jpg", "clip.mp4"])
            self.assertEqual(
                timeline_names(d, "?trashed=true"), ["borrada.jpg"])
            filtered = index(d, "?favorite=false")
            oldest = filtered["sections"][-1]
            self.assertEqual(
                timeline_names(
                    d, "?favorite=false&cursor="
                    + quote(oldest["cursor"], safe="")),
                ["motion.jpg"])

            for bad in ("?type=raro", "?trashed=quizas",
                        "?favorite=quizas", "?tz_offset_minutes=x"):
                self.assertEqual(
                    d.request("GET", f"/api/timeline/index{bad}")[0],
                    400, bad)

    def test_tz_offset_shifts_section_month(self):
        with TempDrive() as d:
            # 2026-12-01 00:30 UTC: en UTC es diciembre; con offset
            # -60 (hora local 23:30 del 30-nov) es noviembre. El
            # min/max_at no se desplazan, solo la etiqueta.
            at = ts(2026, 12, 1, hour=0) + 1800
            add(d, "borde.jpg", at)
            utc = index(d)["sections"][0]
            self.assertEqual((utc["year"], utc["month"]), (2026, 12))
            shifted = index(d, "?tz_offset_minutes=-60")
            section = shifted["sections"][0]
            self.assertEqual((section["year"], section["month"]),
                             (2026, 11))
            self.assertEqual(section["min_at"], at)
            self.assertEqual(shifted["tz_offset_minutes"], -60)
            # Fuera de rango se recorta, no rompe.
            self.assertEqual(
                index(d, "?tz_offset_minutes=99999")
                ["tz_offset_minutes"], 840)

    def test_etag_304_and_auth(self):
        with TempDrive() as d:
            add(d, "a.jpg", ts(2026, 12, 10))
            # Sin auth: 401 en ambas rutas; con token de dispositivo
            # (scope drive) sí, como la timeline.
            for path in ("/api/timeline/index",
                         "/api/v1/timeline/index"):
                self.assertEqual(
                    full_request(d, "GET", path, token=None)[0], 401)
            device = pair(d)
            status, _h, _b, _j = full_request(
                d, "GET", "/api/timeline/index",
                token=device["token"])
            self.assertEqual(status, 200)
            status, health = d.request("GET", "/health", auth=False)
            self.assertEqual(health["version"], "1.35.2")

            status, headers, body, payload = full_request(
                d, "GET", "/api/timeline/index", token=MASTER)
            self.assertEqual(status, 200)
            etag = headers.get("ETag")
            self.assertTrue(etag and etag.startswith('"'))
            # Un solo Cache-Control y es el revalidable, no no-store.
            self.assertEqual(headers.get_all("Cache-Control"),
                             ["private, no-cache"])

            for candidate in (etag, f"W/{etag}", "*",
                              f'"otro", {etag}'):
                status, headers2, body2, _j = full_request(
                    d, "GET", "/api/timeline/index", token=MASTER,
                    headers={"If-None-Match": candidate})
                self.assertEqual(status, 304, candidate)
                self.assertEqual(body2, b"")
                self.assertEqual(headers2.get("ETag"), etag)
                self.assertEqual(headers2.get("Cache-Control"),
                                 "private, no-cache")

            # ETag ajeno -> 200 con cuerpo; y si el índice cambia,
            # el ETag viejo ya no valida y el nuevo es distinto.
            status, _h, body3, _j = full_request(
                d, "GET", "/api/timeline/index", token=MASTER,
                headers={"If-None-Match": '"no-es-este"'})
            self.assertEqual((status, body3), (200, body))
            add(d, "b.jpg", ts(2025, 5, 10))
            status, headers4, _b, payload4 = full_request(
                d, "GET", "/api/timeline/index", token=MASTER,
                headers={"If-None-Match": etag})
            self.assertEqual(status, 200)
            self.assertNotEqual(headers4.get("ETag"), etag)
            self.assertEqual(payload4["total"], 2)
            # Filtros distintos, ETag distinto.
            _s, headers5, _b, _j = full_request(
                d, "GET", "/api/timeline/index?favorite=true",
                token=MASTER)
            self.assertNotEqual(headers5.get("ETag"),
                                headers4.get("ETag"))


if __name__ == "__main__":
    unittest.main()
