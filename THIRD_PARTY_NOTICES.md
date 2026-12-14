# Third-party notices

NestStore's own code is licensed under Apache-2.0 (see `LICENSE`).
Bundled or linked third-party components are not relicensed by that
grant and remain under their respective terms:

| Component | Use | License / terms |
|---|---|---|
| AndroidX Core KTX, WorkManager | Android client | Apache-2.0 |
| OkHttp | Android HTTP client | Apache-2.0 |
| ZXing core | QR decoding | Apache-2.0 |
| Google ML Kit text recognition / image labeling | On-device analysis, models packaged in the APK | Google ML Kit terms; review before redistribution |
| Pillow (optional, server) | Image derivatives when installed | HPND-style Pillow license |
| Gradle wrapper | Build tooling | Apache-2.0 |

Before publishing binaries, verify the exact dependency versions in
`app/app/build.gradle.kts` and include any notices required by those
components. In particular, ML Kit is governed by Google's terms rather
than Apache-2.0.

## Voz y Asistente (dependencias opcionales en Termux)

- eSpeak NG: GPL-3.0 o posterior. No se redistribuye en este repo;
  se instala como paquete del sistema en Termux.
- PulseAudio: LGPL-2.1 o posterior. No se redistribuye aquí.
- llama.cpp: MIT. No se redistribuye aquí.
- Qwen3-0.6B: Apache-2.0. El modelo GGUF no va en el repo; el
  servicio lo descarga explícitamente y verifica su SHA-256.
- Efectos de sonido de Voz: sintetizados por el propio código,
  CC0, sin assets de terceros.
