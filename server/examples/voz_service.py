#!/usr/bin/env python3
"""Voz: TTS audible en el móvil servidor + efectos sintetizados.

Motor principal sin root: eSpeak NG (GPL-3.0+) genera WAV y
PulseAudio/OpenSL ES lo reproduce por el altavoz del servidor.
Fallback: termux-media-player para WAV y termux-tts-speak para texto
si Termux:API está instalado. Los efectos no son assets de terceros:
se sintetizan aquí con matemáticas (CC0, ver docs/servicios.md) y se
insertan en el texto como marcadores [ding] o símbolos 🔔.
"""
from __future__ import annotations

import array
import math
import os
import pwd
import json
import queue
import random
import re
import shutil
import subprocess
import sys
import threading
import time
import uuid
import wave
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from service_common import DATA, ServiceHandler, serve  # noqa: E402

RATE = 22050
EFFECTS = {
    "ding": ("🔔", "Campana", "Bell"),
    "applause": ("👏", "Aplausos", "Applause"),
    "drum": ("🥁", "Tambor", "Drum"),
    "fanfare": ("🎺", "Fanfarria", "Fanfare"),
    "alarm": ("⏰", "Alarma", "Alarm"),
    "boom": ("💥", "Explosión", "Boom"),
    "rain": ("🌧️", "Lluvia", "Rain"),
    "success": ("✅", "Éxito", "Success"),
    "error": ("❌", "Error", "Error"),
    "pause": ("⏸️", "Pausa", "Pause"),
}
_ALIASES = {k: k for k in EFFECTS}
_ALIASES.update({v[0].rstrip("️"): k for k, v in EFFECTS.items()})
_ALIASES.update({"campana": "ding", "aplausos": "applause",
                 "tambor": "drum", "fanfarria": "fanfare",
                 "explosion": "boom", "explosión": "boom",
                 "lluvia": "rain", "éxito": "success", "exito": "success"})
_TOKEN_RE = re.compile(
    r"\[([a-záéíóúñ]+)\]|(" + "|".join(
        re.escape(v[0]) for v in EFFECTS.values()) + ")")


def parse_segments(text: str) -> list[tuple[str, str]]:
    """Texto -> [('text', ...), ('effect', 'ding'), ...]."""
    segments, pos = [], 0
    for match in _TOKEN_RE.finditer(text):
        if match.start() > pos:
            chunk = text[pos:match.start()].strip()
            if chunk:
                segments.append(("text", chunk))
        name = (match.group(1) or "").lower()
        effect = _ALIASES.get(name) or _ALIASES.get(
            (match.group(2) or "").rstrip("️"))
        if effect:
            segments.append(("effect", effect))
        elif match.group(0):
            segments.append(("text", match.group(0)))
        pos = match.end()
    tail = text[pos:].strip()
    if tail:
        segments.append(("text", tail))
    return segments


def _tone(freq: float, seconds: float, volume: float = 0.5,
          decay: float = 3.0, freq_end: float | None = None):
    out = array.array("h")
    total = int(RATE * seconds)
    phase = 0.0
    for i in range(total):
        t = i / RATE
        f = freq if freq_end is None else freq + (
            freq_end - freq) * i / max(1, total)
        phase += 2 * math.pi * f / RATE
        env = math.exp(-decay * t) * min(1.0, i / 200)
        out.append(int(32767 * volume * env * math.sin(phase)))
    return out


def _noise(seconds: float, volume: float = 0.4, decay: float = 1.0,
           seed: int = 7, bursts: int = 0):
    rnd = random.Random(seed)
    out = array.array("h")
    total = int(RATE * seconds)
    smooth = 0.0
    for i in range(total):
        t = i / RATE
        smooth = 0.82 * smooth + 0.18 * rnd.uniform(-1, 1)
        env = math.exp(-decay * t)
        if bursts:
            env *= 0.35 + 0.65 * abs(math.sin(
                math.pi * bursts * t / seconds)) ** 3
        out.append(int(32767 * volume * env * smooth * 2.2))
    return out


def effect_pcm(name: str) -> array.array:
    if name == "ding":
        return _tone(1568, 0.9, 0.45, 4) 
    if name == "applause":
        return _noise(1.6, 0.5, 0.7, bursts=14)
    if name == "drum":
        return _tone(120, 0.45, 0.8, 7, 55)
    if name == "fanfare":
        out = array.array("h")
        for freq in (523, 659, 784, 1047):
            out.extend(_tone(freq, 0.22, 0.4, 1.2))
        return out
    if name == "alarm":
        out = array.array("h")
        for _ in range(3):
            out.extend(_tone(880, 0.18, 0.4, 0.5))
            out.extend(array.array("h", [0] * int(RATE * 0.08)))
        return out
    if name == "boom":
        out = _noise(1.1, 0.75, 3.5, seed=11)
        low = _tone(55, 1.1, 0.7, 3, 32)
        return array.array("h", [
            max(-32767, min(32767, a + b)) for a, b in zip(out, low)])
    if name == "rain":
        return _noise(1.8, 0.28, 0.15, seed=23)
    if name == "success":
        out = array.array("h")
        for freq in (784, 1047):
            out.extend(_tone(freq, 0.18, 0.4, 1.5))
        return out
    if name == "error":
        out = array.array("h")
        for freq in (220, 185):
            out.extend(_tone(freq, 0.25, 0.45, 1))
        return out
    return array.array("h", [0] * int(RATE * 0.5))  # pause


def _read_wav(path: Path) -> array.array:
    with wave.open(str(path), "rb") as wav:
        frames = wav.readframes(wav.getnframes())
        channels, width, rate = (wav.getnchannels(), wav.getsampwidth(),
                                 wav.getframerate())
    if width != 2:
        raise RuntimeError("eSpeak devolvió un WAV no PCM16")
    pcm = array.array("h")
    pcm.frombytes(frames)
    if channels > 1:
        pcm = array.array("h", [pcm[i] for i in range(0, len(pcm),
                                                       channels)])
    if rate != RATE and pcm:
        count = int(len(pcm) * RATE / rate)
        pcm = array.array("h", [
            pcm[min(len(pcm) - 1, int(i * rate / RATE))]
            for i in range(count)])
    return pcm


def _write_wav(path: Path, pcm: array.array) -> None:
    with wave.open(str(path), "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(RATE)
        wav.writeframes(pcm.tobytes())


def _real_home() -> str:
    try:
        return pwd.getpwuid(os.getuid()).pw_dir
    except Exception:
        return os.environ.get("HOME", str(DATA))


def engine_status() -> dict:
    return {
        "espeak": shutil.which("espeak") is not None,
        "paplay": shutil.which("paplay") is not None,
        "pulseaudio": shutil.which("pulseaudio") is not None,
        "termux_media_player": shutil.which(
            "termux-media-player") is not None,
        "termux_tts": shutil.which("termux-tts-speak") is not None,
    }


# Presets de voz libres (eSpeak NG, GPL-3.0+). "loquendo-es" imita el
# estilo claro y sintético tipo Loquendo con acento es-ES; NO es Loquendo
# ni usa voces propietarias. Piper es_ES queda como opción instalable
# futura: sin binario Termux/bionic viable hoy, no se fuerza.
VOICE_PRESETS = {
    "loquendo-es": {"voice": "es+m3", "lang": "es", "rate": 170,
                    "pitch": 45, "name_es": "Español España (tipo Loquendo)",
                    "name_en": "Spain Spanish (Loquendo-like)"},
    "es-clara": {"voice": "es", "lang": "es", "rate": 165, "pitch": 50,
                 "name_es": "Español España clara",
                 "name_en": "Spain Spanish clear"},
    "es-femenina": {"voice": "es+f2", "lang": "es", "rate": 165,
                    "pitch": 55, "name_es": "Español España femenina",
                    "name_en": "Spain Spanish female"},
    "es-grave": {"voice": "es+m1", "lang": "es", "rate": 155,
                 "pitch": 35, "name_es": "Español España grave",
                 "name_en": "Spain Spanish deep"},
    "en": {"voice": "en", "lang": "en", "rate": 165, "pitch": 50,
           "name_es": "English", "name_en": "English"},
}


def _volume_file() -> Path:
    return DATA / "volume.json"


def load_volume() -> int:
    try:
        value = int(json.loads(_volume_file().read_text())["volume"])
        return max(0, min(100, value))
    except Exception:
        return 80


def apply_gain(pcm: array.array, volume: int) -> array.array:
    """Ganancia del servicio (no del móvil): 0-100, con clipping."""
    factor = max(0, min(100, volume)) / 100.0
    if factor == 1.0:
        return pcm
    return array.array("h", (max(-32768, min(32767, int(v * factor)))
                             for v in pcm))


def server_sink_volume() -> int | None:
    """Volumen del sink PulseAudio si se puede leer (solo lectura)."""
    if not shutil.which("pactl"):
        return None
    try:
        out = subprocess.run(
            ["pactl", "get-sink-volume", "@DEFAULT_SINK@"],
            env={**os.environ, "HOME": _real_home()},
            capture_output=True, text=True, timeout=5, check=False)
        match = re.search(r"(\d+)%", out.stdout)
        return int(match.group(1)) if match else None
    except Exception:
        return None


class VoiceQueue:
    def __init__(self):
        self.jobs: queue.Queue = queue.Queue(maxsize=20)
        self.lock = threading.Lock()
        self.current: dict | None = None
        self.player: subprocess.Popen | None = None
        self.last_error = ""
        self.completed = 0
        self.volume = load_volume()
        threading.Thread(target=self._worker, daemon=True).start()

    def status(self) -> dict:
        engines = engine_status()
        ready = (engines["espeak"] and
                 (engines["paplay"] or engines["termux_media_player"])
                 ) or engines["termux_tts"]
        with self.lock:
            return {"service": "voz", "ready": ready,
                    "engines": engines,
                    "speaking": self.current is not None,
                    "current": self.current,
                    "queued": self.jobs.qsize(),
                    "completed": self.completed,
                    "last_error": self.last_error,
                    "effects": [
                        {"id": k, "marker": f"[{k}]", "symbol": v[0],
                         "name_es": v[1], "name_en": v[2]}
                        for k, v in EFFECTS.items()],
                    "voice_presets": [
                        {"id": k, "name_es": v["name_es"],
                         "name_en": v["name_en"], "lang": v["lang"],
                         "rate": v["rate"], "pitch": v["pitch"]}
                        for k, v in VOICE_PRESETS.items()],
                    "default_preset": "loquendo-es",
                    "volume": self.volume,
                    "muted": self.volume == 0,
                    "volume_scope": "service",
                    "server_sink_volume": server_sink_volume(),
                    "license": "Efectos sintetizados CC0; "
                               "eSpeak NG GPL-3.0+"}

    def set_volume(self, payload: dict) -> tuple[int, dict]:
        try:
            volume = max(0, min(100, int(payload.get("volume"))))
        except (TypeError, ValueError):
            return 400, {"error": "invalid_volume"}
        with self.lock:
            self.volume = volume
        try:
            DATA.mkdir(parents=True, exist_ok=True)
            _volume_file().write_text(json.dumps({"volume": volume}))
        except OSError:
            pass
        return 200, {"volume": volume, "muted": volume == 0,
                     "volume_scope": "service"}

    def enqueue(self, payload: dict) -> tuple[int, dict]:
        text = str(payload.get("text") or "").strip()[:2000]
        if not text:
            return 400, {"error": "text_required"}
        preset_id = str(payload.get("voice_preset")
                        or "loquendo-es").lower()
        preset = VOICE_PRESETS.get(preset_id)
        if preset is None:
            return 400, {"error": "voice_preset_not_supported"}
        lang = str(payload.get("lang") or preset["lang"]).lower()
        if lang not in ("es", "en"):
            return 400, {"error": "lang_not_supported"}
        try:
            rate = max(80, min(320, int(payload.get("rate")
                                        or preset["rate"])))
            pitch = max(0, min(99, int(payload.get("pitch")
                                       if payload.get("pitch") is not None
                                       else preset["pitch"])))
        except (TypeError, ValueError):
            return 400, {"error": "invalid_voice_options"}
        if payload.get("volume") is not None:
            code, _ = self.set_volume(payload)
            if code != 200:
                return code, {"error": "invalid_volume"}
        job = {"id": uuid.uuid4().hex[:12], "text": text,
               "lang": lang, "voice": preset["voice"],
               "voice_preset": preset_id,
               "rate": rate, "pitch": pitch,
               "queued_at": int(time.time())}
        try:
            self.jobs.put_nowait(job)
        except queue.Full:
            return 429, {"error": "voice_queue_full"}
        return 202, {"job": {k: job[k] for k in
                             ("id", "lang", "voice_preset", "rate", "pitch")},
                     "queued": self.jobs.qsize()}

    def stop(self) -> dict:
        cleared = 0
        while True:
            try:
                self.jobs.get_nowait()
                cleared += 1
            except queue.Empty:
                break
        with self.lock:
            player = self.player
        if player is not None and player.poll() is None:
            player.terminate()
        if shutil.which("termux-media-player"):
            subprocess.run(["termux-media-player", "stop"],
                           stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL, timeout=5,
                           check=False)
        return {"stopped": True, "cleared": cleared}

    def _worker(self):
        while True:
            job = self.jobs.get()
            with self.lock:
                self.current = {k: job[k] for k in
                                ("id", "lang", "voice_preset", "rate", "pitch")}
            try:
                self._speak(job)
                with self.lock:
                    self.completed += 1
                    self.last_error = ""
            except Exception as exc:  # la cola sigue viva
                with self.lock:
                    self.last_error = str(exc)[:200]
            finally:
                with self.lock:
                    self.current = None
                    self.player = None

    def _speak(self, job: dict) -> None:
        engines = engine_status()
        if engines["espeak"] and (engines["paplay"] or
                                  engines["termux_media_player"]):
            pcm = array.array("h")
            tmp = DATA / f"voz-{job['id']}.wav"
            try:
                for kind, value in parse_segments(job["text"]):
                    if kind == "effect":
                        pcm.extend(effect_pcm(value))
                        continue
                    subprocess.run(
                        ["espeak", "-v", job.get("voice", job["lang"]), "-s",
                         str(job["rate"]), "-p", str(job["pitch"]),
                         "-w", str(tmp), value],
                        check=True, timeout=30,
                        stdout=subprocess.DEVNULL,
                        stderr=subprocess.PIPE)
                    pcm.extend(_read_wav(tmp))
                _write_wav(tmp, apply_gain(pcm, self.volume))
                self._play(tmp, engines)
            finally:
                tmp.unlink(missing_ok=True)
            return
        if engines["termux_tts"]:
            plain = " ".join(v for k, v in parse_segments(job["text"])
                             if k == "text")
            subprocess.run(
                ["termux-tts-speak", "-l", job["lang"], "-s", "MUSIC",
                 "-r", str(job["rate"] / 165), "-p",
                 str(0.5 + job["pitch"] / 100), plain],
                check=True, timeout=120)
            return
        raise RuntimeError(
            "Sin motor de voz: instala espeak+pulseaudio en Termux "
            "(pkg install espeak pulseaudio) o Termux:API")

    def _play(self, path: Path, engines: dict) -> None:
        env = {**os.environ, "HOME": _real_home()}
        if engines["paplay"]:
            if engines["pulseaudio"]:
                subprocess.run(["pulseaudio", "--start",
                                "--exit-idle-time=-1"], env=env,
                               stdout=subprocess.DEVNULL,
                               stderr=subprocess.DEVNULL, timeout=10,
                               check=False)
            command = ["paplay", str(path)]
        else:
            command = ["termux-media-player", "play", str(path)]
        with self.lock:
            self.player = subprocess.Popen(
                command, env=env, stdout=subprocess.DEVNULL,
                stderr=subprocess.PIPE)
            player = self.player
        _, stderr = player.communicate(timeout=180)
        if player.returncode not in (0, -15):
            raise RuntimeError(
                "No se pudo reproducir en el servidor: " +
                stderr.decode(errors="replace")[:160])


VOICE = VoiceQueue()


class Handler(ServiceHandler):
    service_name = "voz"

    def route(self, path, query):
        if path in ("/", "/status", "/effects"):
            return 200, VOICE.status()
        return 404, {"error": "not_found"}

    def route_post(self, path, payload):
        if path == "/speak":
            return VOICE.enqueue(payload)
        if path == "/volume":
            return VOICE.set_volume(payload)
        if path == "/stop":
            return 200, VOICE.stop()
        return 404, {"error": "not_found"}


if __name__ == "__main__":
    serve(Handler)
