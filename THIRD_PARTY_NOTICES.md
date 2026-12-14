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
