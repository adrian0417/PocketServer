"""Notas real: CRUD con fecha, sin truncado silencioso ni colisión
de ids, compatible con datos y API antiguos."""
import importlib.util
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from redmi_drive.portable import Capabilities, choose_profile
from redmi_drive.runtime import ServiceRuntime

ROOT = Path(__file__).resolve().parent.parent
_spec = importlib.util.spec_from_file_location(
    "notes_service", ROOT / "examples" / "notes_service.py")
notes_service = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(notes_service)
NoteStore, NoteError = notes_service.NoteStore, notes_service.NoteError


class NoteStoreTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data = Path(self.tmp.name)
        self.now = [1_700_000_000]
        self.store = NoteStore(self.data, clock=lambda: self.now[0])

    def tearDown(self):
        self.tmp.cleanup()

    def seed(self, notes):
        (self.data / "notes.json").write_text(
            json.dumps(notes), encoding="utf-8")

    def test_create_edit_delete_with_dates(self):
        note, total = self.store.create("  primera  ")
        self.assertEqual((note["id"], note["text"], total),
                         (1, "primera", 1))
        self.assertEqual(note["created_at"], self.now[0])
        self.assertEqual(note["updated_at"], self.now[0])
        self.now[0] += 60
        edited, _ = self.store.update(1, "editada")
        self.assertEqual(edited["text"], "editada")
        self.assertEqual(edited["created_at"], 1_700_000_000)
        self.assertEqual(edited["updated_at"], self.now[0])
        deleted, total = self.store.delete(1)
        self.assertEqual((deleted["id"], total), (1, 0))
        with self.assertRaises(NoteError) as ctx:
            self.store.get(1)
        self.assertEqual(ctx.exception.status, 404)

    def test_ids_never_reused_after_delete(self):
        self.store.create("a")
        second, _ = self.store.create("b")
        self.store.delete(second["id"])
        third, _ = self.store.create("c")
        self.assertEqual(third["id"], 3)
        # Ni tras reiniciar el proceso (contador persistido).
        reopened = NoteStore(self.data, clock=lambda: self.now[0])
        reopened.delete(3)
        fourth, _ = reopened.create("d")
        self.assertEqual(fourth["id"], 4)

    def test_legacy_data_compat_and_duplicate_ids_repaired(self):
        self.seed([
            {"id": 1, "text": "vieja", "created_at": 100},
            {"id": 1, "text": "duplicada", "created_at": 200},
            {"text": "sin id ni fecha"},
            {"id": 7, "text": "con extra", "created_at": 300,
             "pinned": True},
        ])
        notes = self.store.list()
        self.assertEqual([n["text"] for n in notes],
                         ["vieja", "duplicada", "sin id ni fecha",
                          "con extra"])
        ids = [n["id"] for n in notes]
        self.assertEqual(len(set(ids)), 4)
        self.assertEqual(ids[0], 1)
        self.assertEqual(ids[3], 7)
        self.assertTrue(all(i > 7 for i in ids[1:3]))
        self.assertEqual(notes[0]["updated_at"], 100)
        self.assertIsNone(notes[2]["created_at"])
        self.assertTrue(notes[3]["pinned"])
        created, _ = self.store.create("nueva")
        self.assertNotIn(created["id"], ids)
        # La reparación queda persistida en el formato lista legacy.
        raw = json.loads((self.data / "notes.json").read_text())
        self.assertIsInstance(raw, list)
        self.assertEqual(len({n["id"] for n in raw}), len(raw))

    def test_no_silent_truncation(self):
        with self.assertRaises(NoteError) as ctx:
            self.store.create("x" * (notes_service.MAX_TEXT_CHARS + 1))
        self.assertEqual(ctx.exception.status, 413)
        self.assertEqual(ctx.exception.payload["error"],
                         "texto_demasiado_largo")
        ok, _ = self.store.create("x" * notes_service.MAX_TEXT_CHARS)
        self.assertEqual(len(ok["text"]),
                         notes_service.MAX_TEXT_CHARS)
        with self.assertRaises(NoteError):
            self.store.create("   ")
        with self.assertRaises(NoteError):
            self.store.update(ok["id"], "")
        self.assertEqual(self.store.get(ok["id"])["text"],
                         "x" * notes_service.MAX_TEXT_CHARS)

    def test_note_limit_is_explicit_not_dropping_oldest(self):
        self.seed([{"id": i + 1, "text": f"n{i}", "created_at": i}
                   for i in range(notes_service.MAX_NOTES)])
        with self.assertRaises(NoteError) as ctx:
            self.store.create("una más")
        self.assertEqual(ctx.exception.status, 409)
        notes = self.store.list()
        self.assertEqual(len(notes), notes_service.MAX_NOTES)
        self.assertEqual(notes[0]["text"], "n0")  # nada se perdió
        self.store.delete(notes[0]["id"])
        created, _ = self.store.create("una más")
        self.assertGreater(created["id"], notes_service.MAX_NOTES)

    def test_corrupt_data_is_not_overwritten(self):
        (self.data / "notes.json").write_text("{roto",
                                              encoding="utf-8")
        with self.assertRaises(NoteError) as ctx:
            self.store.create("nueva")
        self.assertEqual(ctx.exception.status, 500)
        self.assertEqual((self.data / "notes.json").read_text(),
                         "{roto")
        self.assertIsNone(self.store.count())


class NotesHttpTest(unittest.TestCase):
    """API antigua intacta + edición/borrado por el proxy runtime."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data = Path(self.tmp.name)
        caps = Capabilities(
            ram_bytes=int(3.5 * 1024**3), cpu_count=8,
            disk_free_bytes=30 * 1024**3, battery_percent=None,
            battery_charging=None, python_version="3.12.0",
            sqlite_version="3.40")
        self.runtime = ServiceRuntime(
            root=ROOT, data_dir=self.data,
            profile=choose_profile(caps), drive_port=18095)
        self.runtime.install("notas")

    def tearDown(self):
        self.runtime.shutdown()
        self.tmp.cleanup()

    def invoke(self, method, path, payload=None):
        body = json.dumps(payload).encode() if payload is not None \
            else b""
        status, raw, _ = self.runtime.invoke(
            "notas", path, method, body, "application/json")
        return status, json.loads(raw)

    def test_old_and_new_api(self):
        status, body = self.invoke("POST", "notes",
                                   {"text": "hola"})
        self.assertEqual(status, 201)
        note = body["note"]
        self.assertEqual(body["notes"], 1)
        self.assertIn("created_at", note)
        self.assertEqual(note["updated_at"], note["created_at"])
        status, body = self.invoke("GET", "notes")
        self.assertEqual(body["service"], "notas")
        self.assertEqual(body["notes"][0]["text"], "hola")
        status, body = self.invoke(
            "PATCH", f"notes/{note['id']}", {"text": "hola editada"})
        self.assertEqual(status, 200)
        self.assertEqual(body["note"]["text"], "hola editada")
        self.assertEqual(body["note"]["created_at"],
                         note["created_at"])
        self.assertGreaterEqual(body["note"]["updated_at"],
                                note["updated_at"])
        status, body = self.invoke(
            "PUT", f"notes/{note['id']}", {"text": "otra vez"})
        self.assertEqual(status, 200)
        status, body = self.invoke("GET", f"notes/{note['id']}")
        self.assertEqual(body["note"]["text"], "otra vez")
        status, body = self.invoke("DELETE", f"notes/{note['id']}")
        self.assertEqual(status, 200)
        self.assertEqual(body["notes"], 0)
        status, _ = self.invoke("DELETE", f"notes/{note['id']}")
        self.assertEqual(status, 404)
        # Sin índice legacy generado en los datos del servicio.
        self.assertFalse((self.data / "services/notas/data"
                          / "index.json").exists())

    def test_http_limits_are_errors_not_truncation(self):
        status, body = self.invoke(
            "POST", "notes",
            {"text": "x" * (notes_service.MAX_TEXT_CHARS + 1)})
        self.assertEqual(status, 413)
        self.assertEqual(body["error"], "texto_demasiado_largo")
        status, body = self.invoke("GET", "notes")
        self.assertEqual(body["notes"], [])


if __name__ == "__main__":
    unittest.main()
