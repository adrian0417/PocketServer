"""Voz (efectos/marcadores) y Asistente (límites/estado)."""
import importlib.util
import os
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
os.environ.setdefault("SERVICE_DATA_DIR",
                      tempfile.mkdtemp(prefix="voz-test-"))
os.environ.setdefault("SERVICE_TOKEN", "test")


def load(name):
    spec = importlib.util.spec_from_file_location(
        name, ROOT / "examples" / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


voz = load("voz_service")
asistente = load("asistente_service")


class VozTest(unittest.TestCase):
    def test_parse_markers_and_symbols(self):
        segments = voz.parse_segments(
            "Hola [ding] mundo 👏 [desconocido] fin")
        self.assertEqual(segments[0], ("text", "Hola"))
        self.assertEqual(segments[1], ("effect", "ding"))
        self.assertIn(("effect", "applause"), segments)
        self.assertTrue(any("desconocido" in value
                            for kind, value in segments
                            if kind == "text"))

    def test_effects_are_synthesized_pcm(self):
        for name in voz.EFFECTS:
            pcm = voz.effect_pcm(name)
            self.assertGreater(len(pcm), 1000, name)
            self.assertLessEqual(max(abs(v) for v in pcm), 32767)

    def test_enqueue_validation(self):
        queue = voz.VoiceQueue()
        self.assertEqual(queue.enqueue({"text": ""})[0], 400)
        self.assertEqual(queue.enqueue(
            {"text": "hola", "lang": "fr"})[0], 400)
        status, payload = queue.enqueue(
            {"text": "[ding] hola", "rate": 9999, "pitch": -5})
        self.assertEqual(status, 202)
        self.assertEqual(payload["job"]["rate"], 320)
        self.assertEqual(payload["job"]["pitch"], 0)
        queue.stop()


class AsistenteTest(unittest.TestCase):
    def test_status_and_missing_model(self):
        assistant = asistente.Assistant()
        status = assistant.status()
        self.assertEqual(status["model"], "Qwen3-0.6B Q4_K_M")
        self.assertEqual(status["model_license"], "Apache-2.0")
        self.assertGreater(
            status["measured_redmi_10c"]
            ["generation_tokens_per_second"], 10)
        code, payload = assistant.chat({"message": "hola"})
        # Sin runtime/modelo en CI: 503 claro, nunca respuesta falsa.
        if not status["ready"]:
            self.assertEqual(code, 503)
            self.assertEqual(payload["error"],
                             "assistant_unavailable")
        self.assertEqual(assistant.chat({"message": ""})[0], 400)


if __name__ == "__main__":
    unittest.main()
