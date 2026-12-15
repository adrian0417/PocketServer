"""Bloque 5 fase 3 (1.26.0): experiencia por servicios + ES/EN.

Inicio/catálogo, búsqueda global (archivos/servicios/notas/docs/
música), catálogo i18n con paridad de claves y fallback español,
formatos/plurales locales, errores localizados, web/invitado
accesibles y 401 sin autenticar. Solo lectura: nada se borra.
"""
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from test_server import TempDrive  # noqa: E402

from redmi_drive.http.share_page import (  # noqa: E402
    render_share_unavailable)
from redmi_drive.http.web import INDEX_HTML, SETUP_HTML  # noqa: E402
from redmi_drive.i18n import (  # noqa: E402
    STRINGS, WEB_ES_EN, catalog, format_bytes, format_date,
    format_number, has_spanish_residual, plural, resolve_locale,
    t, translate_ui_text)
from redmi_drive.services.experience import (  # noqa: E402
    ExperienceService, classify_file)


class I18nUnitTests(unittest.TestCase):
    def test_key_parity_and_fallback(self):
        self.assertEqual(set(STRINGS["es"]), set(STRINGS["en"]))
        self.assertGreaterEqual(len(STRINGS["es"]), 80)
        for key, value in STRINGS["en"].items():
            self.assertTrue(value.strip(), key)
        self.assertEqual(t("clave.inexistente", "en"),
                         "clave.inexistente")
        self.assertEqual(resolve_locale(lang="en-US"), "en")
        self.assertEqual(resolve_locale(lang="fr"), "es")
        self.assertEqual(resolve_locale(
            accept_language="en-GB,en;q=0.9"), "en")
        self.assertEqual(resolve_locale(lang="es",
                                        accept_language="en"), "es")
        self.assertEqual(catalog("en")["strings"]["nav.home"], "Home")

    def test_local_formats_and_plurals(self):
        self.assertEqual(format_number(1234, "es"), "1.234")
        self.assertEqual(format_number(1234, "en"), "1,234")
        self.assertEqual(format_number(1234.5, "es"), "1.234,5")
        self.assertIn(",", format_bytes(1536, "es"))
        self.assertIn(".", format_bytes(1536, "en"))
        self.assertTrue(format_date(1767225600, "es").startswith(
            ("01/01/2026", "31/12/2025")))
        self.assertEqual(plural("files", 1, "es"), "1 archivo")
        self.assertEqual(plural("files", 2, "en"), "2 files")
        self.assertEqual(plural("results", 1, "en"), "1 result")

    def test_classify_and_notes_search_without_runtime(self):
        self.assertEqual(classify_file({"mime": "audio/mpeg"}), "music")
        self.assertEqual(classify_file(
            {"mime": "application/pdf"}), "documents")
        self.assertEqual(classify_file({"mime": "image/jpeg"}), "files")
        with tempfile.TemporaryDirectory() as tmp:
            notes = Path(tmp) / "notes.json"
            notes.write_text(json.dumps(
                [{"id": 1, "text": "Compra pan y leche",
                  "created_at": 1},
                 {"id": 2, "text": "Otra cosa", "created_at": 2}]),
                encoding="utf-8")
            svc = ExperienceService(notes_path=notes)
            out = svc.global_search({"q": ["pan"]}, "en")
            groups = {g["id"]: g for g in out["groups"]}
            self.assertEqual(groups["notes"]["label"], "Notes")
            self.assertEqual(groups["notes"]["count"], 1)
            home = svc.home("en")
            self.assertEqual(home["title"], "Home by services")
            self.assertEqual(home["services"][0]["name"], "NestStore")
            self.assertTrue(home["quick_actions"])


class ExperienceHttpTests(unittest.TestCase):
    def test_home_global_search_i18n_and_401(self):
        with TempDrive() as d:
            d.upload(name="informe-playa.pdf", content=b"%PDF-playa",
                     mime="application/pdf")
            d.upload(name="playa-cancion.mp3", content=b"ID3playa",
                     mime="audio/mpeg")
            d.upload(name="foto-playa.jpg", content=b"jpegplaya",
                     mime="image/jpeg")
            for path in ("/api/experience/home",
                         "/api/v1/experience/home",
                         "/api/experience/search?q=playa",
                         "/api/v1/experience/search?q=playa",
                         "/api/i18n", "/api/v1/i18n?lang=en"):
                self.assertEqual(
                    d.request("GET", path, auth=False)[0], 401, path)

            status, home = d.request(
                "GET", "/api/experience/home?lang=en")
            self.assertEqual(status, 200, home)
            self.assertEqual(home["title"], "Home by services")
            ids = [s["id"] for s in home["services"]]
            self.assertIn("drive", ids)
            self.assertIn("notas", ids)
            notas = next(s for s in home["services"]
                         if s["id"] == "notas")
            self.assertEqual(notas["name"], "Notes")
            self.assertEqual(
                [a["id"] for a in home["quick_actions"]][:2],
                ["upload", "gallery"])
            self.assertNotIn(
                "search", [a["id"] for a in home["quick_actions"]])

            status, home_es = d.request(
                "GET", "/api/experience/home",
                headers={"Accept-Language": "es-ES"})
            self.assertEqual(home_es["title"], "Inicio por servicios")

            status, found = d.request(
                "GET", "/api/experience/search?q=playa&lang=en")
            self.assertEqual(status, 200, found)
            groups = {g["id"]: g for g in found["groups"]}
            self.assertEqual(groups["documents"]["count"], 1)
            self.assertEqual(groups["music"]["count"], 1)
            self.assertEqual(groups["files"]["count"], 1)
            self.assertEqual(groups["documents"]["label"], "Documents")

            status, svc = d.request(
                "GET", "/api/experience/search?q=notas&lang=es")
            self.assertIn("services",
                          {g["id"] for g in svc["groups"]})

            status, cat = d.request("GET", "/api/i18n?lang=en")
            self.assertEqual(cat["locale"], "en")
            self.assertEqual(set(cat["strings"]), set(STRINGS["es"]))

            # Error localizado aditivo: mensaje original intacto.
            status, err = d.request(
                "GET", "/api/experience/search?q=" + "x" * 201,
                headers={"Accept-Language": "en"})
            self.assertEqual(status, 400, err)
            self.assertIn("error", err)
            self.assertEqual(err["error_localized"],
                             "Invalid search.")
            self.assertEqual(err["locale"], "en")

    def test_web_and_guest_accessible_bilingual(self):
        for marker in ('id="langSel"', 'value="system"',
                       'value="en"', "neststoreLang",
                       'id="experience"', 'id="globalQ"',
                       "doGlobalSearch", "data-i18n",
                       "aria-live", "data-contrast",
                       "Home by services", "Búsqueda global"):
            self.assertIn(marker, INDEX_HTML, marker)
        self.assertIn('id="langSel"', SETUP_HTML)
        self.assertIn("Setup assistant", SETUP_HTML)
        # v1.47: capa ES->EN de texto web hardcodeado inyectada.
        for marker in ("UI_ES_EN", "translateDom", "confirmUi",
                       "Empty trash", "Move everything to trash",
                       "MutationObserver"):
            self.assertIn(marker, INDEX_HTML, marker)
        self.assertNotIn("__UI_DICT__", INDEX_HTML)
        self.assertNotIn("__UI_DICT__", SETUP_HTML)
        self.assertIn("function prefSet", SETUP_HTML)
        self.assertIn("translateDom", SETUP_HTML)

    def test_web_hardcoded_dictionary(self):
        self.assertGreaterEqual(len(WEB_ES_EN), 120)
        for es, en in WEB_ES_EN.items():
            self.assertTrue(es.strip() and en.strip(), es)
        self.assertEqual(translate_ui_text("Vaciar papelera", "en"),
                         "Empty trash")
        self.assertEqual(translate_ui_text("12 archivos", "en"),
                         "12 files")
        self.assertEqual(
            translate_ui_text("Estado · Papelera", "en"),
            "Status · Trash")
        # Datos del usuario y español: identidad.
        self.assertEqual(translate_ui_text("foto-playa.jpg", "en"),
                         "foto-playa.jpg")
        self.assertEqual(translate_ui_text("Mi álbum bonito", "en"),
                         "Mi álbum bonito")
        self.assertEqual(translate_ui_text("Vaciar papelera", "es"),
                         "Vaciar papelera")
        self.assertTrue(catalog("en")["ui_dictionary"])
        self.assertEqual(catalog("es")["ui_dictionary"], {})
        en = render_share_unavailable("en")
        self.assertIn('lang="en"', en)
        self.assertIn("Link unavailable", en)
        es = render_share_unavailable("es")
        self.assertIn("no válido o caducado", es)

    def test_web_composed_no_partial_translation(self):
        # v1.47.2: compuestos completos (captura Copias en app,
        # misma clase de fallo en web): nunca fragmentos ES/EN.
        cases = {
            "1. Crear el paquete en el servidor":
                "1. Create the package on the server",
            "1. Crear el paquete (en el servidor aún no es "
            "copia externa)":
                "1. Create the package (on the server it is not "
                "an external backup yet)",
            "Última copia externa confirmada: nunca":
                "Last confirmed external backup: never",
            "Sin backup externo: 1,5 GB (aviso a partir de "
            "13 GB)":
                "Without external backup: 1,5 GB (warning "
                "from 13 GB)",
            "12 archivos en papelera": "12 files in trash",
            "3 archivos · 1,5 GB físicos · libre en disco 2 GB":
                "3 files · 1,5 GB physical · free on disk 2 GB",
            "paquete listo desde hace 3 días: descárgalo fuera "
            "y confirma":
                "ready package for 3 days: download it "
                "elsewhere and confirm",
            "Batería al 20% sin cargar":
                "Battery at 20% not charging",
            "warning: Copia externa pendiente":
                "warning: External backup pending",
            "Se purgarán 5 archivos (1,2 GB lógicos).":
                "5 files will be purged (1,2 GB logical).",
            "Error: Papelera vacía.": "Error: Trash is empty.",
        }
        for spanish, english in cases.items():
            self.assertEqual(
                translate_ui_text(spanish, "en"), english, spanish)
            self.assertEqual(
                translate_ui_text(spanish, "es"), spanish)
            self.assertFalse(has_spanish_residual(english), english)
        # Inventario web: ningún valor EN con español residual
        # (salvo nombres propios como Español/VACIAR).
        bad = [es for es, en in WEB_ES_EN.items()
               if has_spanish_residual(en)]
        self.assertEqual(bad, [])
        self.assertGreaterEqual(len(WEB_ES_EN), 200)
        # Desconocido con fragmento conocido: original entero.
        unknown = "Inventado en el servidor mañana"
        self.assertEqual(translate_ui_text(unknown, "en"), unknown)

    def test_web_reliability_logs_no_mix(self):
        # Bloque i18n v1.54: pasos/notas conocidos de Fiabilidad
        # (migración, expansión, restauración) y compuestos web
        # sin mezcla; hashes/nombres quedan intactos.
        cases = {
            "1. En el servidor nuevo instala NestStore y deja un "
            "directorio de datos vacío.":
                "1. On the new server install NestStore and leave "
                "an empty data directory.",
            "5. Solo tras verificar, retira el origen. El origen "
            "no se borra en ningún paso automático.":
                "5. Only after verifying, retire the source. The "
                "source is not deleted in any automatic step.",
            "Plan en seco: no se ha copiado, movido ni borrado "
            "nada, y la cuota actual no ha cambiado.":
                "Dry-run plan: nothing was copied, moved or "
                "deleted, and the current quota has not changed.",
            "El clúster no sustituye la copia externa":
                "The cluster does not replace the external backup",
            "2 paquetes en cadena": "2 packages in the chain",
            "4. Arranca con DRIVE_DATA_DIR=<volumen>/neststore-"
            "data y DRIVE_QUOTA_BYTES=123.":
                "4. Start with DRIVE_DATA_DIR=<volume>/neststore-"
                "data and DRIVE_QUOTA_BYTES=123.",
            "Migración sin secretos": "Secret-free migration",
        }
        for spanish, english in cases.items():
            self.assertEqual(
                translate_ui_text(spanish, "en"), english, spanish)
            self.assertEqual(
                translate_ui_text(spanish, "es"), spanish)
            self.assertFalse(has_spanish_residual(english), english)
        # El resultado JSON de Fiabilidad traduce solo mensajes
        # conocidos (trKnownValues), no datos crudos.
        self.assertIn("trKnownValues", INDEX_HTML)
        self.assertIn("trUi(label)", INDEX_HTML)


if __name__ == "__main__":
    unittest.main()


class SetupHardeningTest(unittest.TestCase):
    """v1.35.2: /setup escapa datos y el join es explícito."""

    def test_setup_escapes_and_join_is_explicit(self):
        from redmi_drive.http.web import SETUP_HTML, INDEX_HTML
        # Datos de usuario/clúster nunca van crudos a innerHTML.
        for needle in ("escapeHtml(c.cluster_name)",
                       "escapeHtml(n.name)", "escapeHtml(u.name)",
                       "escapeHtml(p.qr_text)",
                       "escapeHtml(jt.qr_text)"):
            self.assertIn(needle, SETUP_HTML)
        self.assertNotIn("'+c.cluster_name+'", SETUP_HTML)
        self.assertNotIn("'+u.name+", SETUP_HTML)
        # El secreto join solo se genera al pulsar el botón.
        self.assertIn('id="joinBtn"', SETUP_HTML)
        load_block = SETUP_HTML.split("$('load').addEventListener")[1]
        load_block = load_block.split("$('joinBtn')")[0]
        self.assertNotIn("join-code", load_block)
        self.assertNotIn("join-qr", load_block)
        # Errores web: localizado, nunca el cuerpo JSON crudo.
        self.assertIn("error_localized", INDEX_HTML)
        self.assertNotIn("new Error(await r.text())", INDEX_HTML)
