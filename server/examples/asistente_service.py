#!/usr/bin/env python3
"""Asistente: LLM ligero local con llama.cpp, bajo demanda.

Modelo por defecto Qwen3-0.6B Q4_K_M (Apache-2.0, 462 MiB),
medido en Redmi 10C: ~39 tok/s prefill y ~21 tok/s generación
(4 hilos, ctx 1024). llama-server escucha solo en loopback y solo
arranca al primer chat; el supervisor para todo el servicio por
inactividad. Sin modelo no se inventa respuesta: estado claro y
descarga explícita verificada por SHA-256.
"""
from __future__ import annotations

import hashlib
import json
import os
import shutil
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from service_common import DATA, ServiceHandler, serve  # noqa: E402

MODEL_NAME = "Qwen3-0.6B-Q4_K_M.gguf"
MODEL_URL = ("https://huggingface.co/bartowski/"
             "Qwen_Qwen3-0.6B-GGUF/resolve/main/"
             "Qwen_Qwen3-0.6B-Q4_K_M.gguf")
MODEL_SHA256 = ("9acfc1e001311f34b4252001b626f2e466d592a42065f66571"
                "bff3790d4e1b14")
MODEL_BYTES = 484_220_000  # aprox. 462 MiB; el hash manda
LLAMA_PORT = 18099
SYSTEM_ES = ("Eres el asistente local de PocketServer. Responde en "
             "español, breve y útil. No inventes datos del servidor "
             "que no te hayan dado. /no_think")
SYSTEM_EN = ("You are PocketServer's local assistant. Answer in "
             "English, briefly and helpfully. Do not invent server "
             "data you were not given. /no_think")


def model_path() -> Path:
    return DATA / MODEL_NAME


class Assistant:
    def __init__(self):
        self.lock = threading.Lock()
        self.proc: subprocess.Popen | None = None
        self.downloading = False
        self.download_error = ""
        self.last_error = ""
        self.chats = 0

    def status(self) -> dict:
        model = model_path()
        return {
            "service": "asistente",
            "ready": bool(shutil.which("llama-server")
                          and model.is_file()),
            "runtime": "llama.cpp" if shutil.which("llama-server")
                       else None,
            "model": "Qwen3-0.6B Q4_K_M",
            "model_license": "Apache-2.0",
            "model_installed": model.is_file(),
            "model_bytes": model.stat().st_size
                           if model.is_file() else 0,
            "model_download_bytes": MODEL_BYTES,
            "downloading": self.downloading,
            "download_error": self.download_error,
            "loaded": self.proc is not None
                      and self.proc.poll() is None,
            "chats": self.chats,
            "last_error": self.last_error,
            "measured_redmi_10c": {
                "prefill_tokens_per_second": 38.7,
                "generation_tokens_per_second": 20.8,
                "context_tokens": 1024, "threads": 4},
            "limits": {"max_prompt_chars": 4000,
                       "max_output_tokens": 192,
                       "concurrency": 1},
        }

    def download(self) -> tuple[int, dict]:
        if model_path().is_file():
            return 200, self.status()
        with self.lock:
            if self.downloading:
                return 202, self.status()
            self.downloading = True
            self.download_error = ""
        threading.Thread(target=self._download, daemon=True).start()
        return 202, self.status()

    def _download(self):
        tmp = DATA / (MODEL_NAME + ".part")
        try:
            digest = hashlib.sha256()
            request = urllib.request.Request(
                MODEL_URL, headers={"User-Agent": "PocketServer"})
            with urllib.request.urlopen(request, timeout=60) as resp, \
                    tmp.open("wb") as out:
                while True:
                    chunk = resp.read(1024 * 1024)
                    if not chunk:
                        break
                    digest.update(chunk)
                    out.write(chunk)
            if digest.hexdigest() != MODEL_SHA256:
                raise RuntimeError("SHA-256 del modelo no coincide")
            tmp.replace(model_path())
        except Exception as exc:
            tmp.unlink(missing_ok=True)
            self.download_error = str(exc)[:200]
        finally:
            self.downloading = False

    def _ensure_server(self) -> None:
        if self.proc is not None and self.proc.poll() is None:
            return
        if not shutil.which("llama-server"):
            raise RuntimeError(
                "Falta llama.cpp: pkg install llama-cpp en Termux")
        if not model_path().is_file():
            raise RuntimeError(
                "Modelo no instalado: descárgalo desde Asistente "
                "(462 MiB, Apache-2.0)")
        log = (DATA / "llama-server.log").open("ab")
        try:
            self.proc = subprocess.Popen(
                ["llama-server", "-m", str(model_path()), "-c", "1024",
                 "-t", "4", "--host", "127.0.0.1", "--port",
                 str(LLAMA_PORT), "--parallel", "1"],
                stdout=log, stderr=subprocess.STDOUT,
                stdin=subprocess.DEVNULL)
        finally:
            log.close()
        deadline = time.time() + 60
        while time.time() < deadline:
            if self.proc.poll() is not None:
                raise RuntimeError("llama-server terminó al arrancar")
            try:
                with urllib.request.urlopen(
                        f"http://127.0.0.1:{LLAMA_PORT}/health",
                        timeout=2) as resp:
                    if resp.status == 200:
                        return
            except Exception:
                time.sleep(0.5)
        raise RuntimeError("llama-server no respondió en 60 s")

    def chat(self, payload: dict) -> tuple[int, dict]:
        message = str(payload.get("message") or "").strip()[:4000]
        if not message:
            return 400, {"error": "message_required"}
        lang = "en" if str(payload.get("lang") or "es") == "en" else "es"
        history = payload.get("history") or []
        messages = [{"role": "system",
                     "content": SYSTEM_EN if lang == "en" else SYSTEM_ES}]
        if isinstance(history, list):
            for item in history[-6:]:
                if isinstance(item, dict) and item.get("role") in (
                        "user", "assistant"):
                    messages.append({
                        "role": item["role"],
                        "content": str(item.get("content") or "")[:2000]})
        messages.append({"role": "user", "content": message})
        with self.lock:  # una inferencia cada vez en 4 GB
            started = time.time()
            try:
                self._ensure_server()
                body = json.dumps({
                    "messages": messages, "max_tokens": 192,
                    "temperature": 0.7, "stream": False,
                }).encode()
                request = urllib.request.Request(
                    f"http://127.0.0.1:{LLAMA_PORT}/v1/chat/completions",
                    data=body, method="POST",
                    headers={"Content-Type": "application/json"})
                with urllib.request.urlopen(request,
                                            timeout=120) as resp:
                    result = json.loads(resp.read())
                answer = str(result["choices"][0]["message"]
                             ["content"]).strip()
                # Qwen3 puede emitir <think> pese a /no_think.
                if "</think>" in answer:
                    answer = answer.split("</think>", 1)[1].strip()
                usage = result.get("usage") or {}
                self.chats += 1
                self.last_error = ""
                return 200, {
                    "answer": answer,
                    "model": "Qwen3-0.6B Q4_K_M",
                    "elapsed_seconds": round(time.time() - started, 1),
                    "usage": usage}
            except Exception as exc:
                self.last_error = str(exc)[:200]
                return 503, {"error": "assistant_unavailable",
                             "detail": self.last_error}

    def unload(self) -> dict:
        with self.lock:
            if self.proc is not None and self.proc.poll() is None:
                self.proc.terminate()
                try:
                    self.proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    self.proc.kill()
            self.proc = None
        return self.status()


ASSISTANT = Assistant()


class Handler(ServiceHandler):
    service_name = "asistente"

    def route(self, path, query):
        if path in ("/", "/status"):
            return 200, ASSISTANT.status()
        return 404, {"error": "not_found"}

    def route_post(self, path, payload):
        if path == "/chat":
            return ASSISTANT.chat(payload)
        if path == "/model/download":
            return ASSISTANT.download()
        if path == "/unload":
            return 200, ASSISTANT.unload()
        return 404, {"error": "not_found"}


if __name__ == "__main__":
    serve(Handler)
