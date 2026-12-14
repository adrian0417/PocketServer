# Publicación y releases

Estado (app 1.51.2 / servidor 1.35.2, fase 4 bloque E): monorepo local listo para publicar; **sin remoto creado,
sin cuentas, sin subir nada**. Antes de subir a cualquier forge,
completa el checklist. Esta guía no automatiza la subida a
propósito.

## Checklist previo (bloqueante)

- [x] **Licencia Apache-2.0** aplicada: texto oficial en
      `LICENSE`, titular en `NOTICE` y terceros en
      `THIRD_PARTY_NOTICES.md` (AndroidX/OkHttp/ZXing Apache-2.0;
      ML Kit bajo términos de Google, revisar antes de
      redistribuir binarios).
- [x] Nombre de plataforma: **PocketServer**; NestStore es el
      servicio por defecto. Paquete
      `es.redmidrive.app` e identificadores legacy se conservan
      por compatibilidad salvo decisión expresa con migración.
- [ ] Keystore de release **fuera del repo** con copia segura;
      variables `NESTSTORE_*` (o legacy `REDMI_DRIVE_*`)
      configuradas (ver `app/keystore.properties.example`). Sin
      él no hay APK/AAB publicable. Ojo: cambiar de firma impide
      actualizar instalaciones previas firmadas con otra clave;
      la firma actual de las instalaciones existentes debe
      reutilizarse si se quiere actualizarlas.
- [ ] `scripts/scan-secrets.sh` en verde y revisión manual de
      `git log -p` (el historial inicial debe nacer limpio: sin
      secretos, datos, builds, IPs ni nombres personales).
- [ ] Identidad Git real del autor (el commit local inicial usa
      placeholder `adrian@localhost`; enmiéndalo antes de subir:
      `git commit --amend --author=...` o reescribe el historial).
- [ ] Decidir visibilidad (público/privado) y forge; crear el
      remoto a mano y `git remote add origin <url>` + push.
      Alternativa sin cuenta previa: `git bundle` (ver abajo).
- [ ] Beta cerrada con hardware variado antes de publicación
      abierta: guía lista en `docs/beta.md` (hardware variado y
      no técnicos, segundo nodo paso a paso); falta ejecutarla
      con personas/hardware reales fuera de casa.

## Versionado semántico

- App y servidor versionan por separado (SemVer): tags
  `app-vX.Y.Z` (versionName + versionCode creciente) y
  `server-vX.Y.Z`.
- `VERSION` y `shared/versions.json` reflejan el estado;
  `scripts/check-versions.py` verifica coherencia con el código.
- Cambios de API incompatibles suben el prefijo (`/api/v2`);
  migraciones de schema siempre idempotentes y aditivas.
- `CHANGELOG.md` (raíz) resume; `server/CHANGELOG.md` detalla.

## Construir una release (local, reproducible)

```sh
scripts/test.sh                       # servidor + escaneo
scripts/test.sh --app                 # + tests Android
scripts/package-release.sh            # servidor + fuente + checksums
scripts/package-release.sh --with-app # + APK/AAB release (firmados
                                      #   solo con keystore externo)
```

Genera en `dist/` (ignorado por git): tarball del servidor, zip de
fuentes desde `HEAD`, APK/AAB si aplica, `SHA256SUMS` y notas de
release. Los tarballs son reproducibles (orden, propietarios y
mtime fijados por `SOURCE_DATE_EPOCH`, por defecto el commit);
verifica siempre los SHA-256 antes de instalar.

CI (`.github/workflows/ci.yml`): versiones, escaneo de secretos,
tests del servidor, instalador dry-run + temporal idempotente,
tarball reproducible y build+tests Android (APK debug y AAB
release sin firmar) en cada push/PR. La workflow de release se
dispara con tags `app-v*`/`server-v*` y sube los artefactos de
`dist/`; la firma en CI exige secretos del forge (`NESTSTORE_*`),
nunca en el repo. Nada de esto se ejecuta hasta que exista remoto.

## Bundle listo para remoto futuro

Sin crear cuentas ni subir nada, el repo se puede transportar como
un único archivo verificable:

```sh
git bundle create pocketserver.bundle --all
git bundle verify pocketserver.bundle
sha256sum pocketserver.bundle
# En el destino: git clone pocketserver.bundle PocketServer
```

El bundle contiene historial y tags locales; no contiene datos,
secretos ni artefactos de `dist/` (van aparte con sus checksums).
