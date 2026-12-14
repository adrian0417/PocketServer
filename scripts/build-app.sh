#!/bin/sh
# Build Android con Gradle estándar. Uso:
#   scripts/build-app.sh [--debug|--release|--aab|--test]
# Release/AAB se firman solo si NESTSTORE_KEYSTORE y compañía
# (o legacy REDMI_DRIVE_*) apuntan a un keystore EXTERNO (ver
# app/keystore.properties.example); sin ellas el build FALLA
# (v1.50.0: antes salía sin firmar con un aviso fácil de perder,
# y un APK/AAB sin firmar no es publicable ni instalable como
# actualización). --allow-unsigned solo para inspección local.
# Nunca se genera ni se versiona un keystore.
set -eu
cd "$(dirname "$0")/.."
MODE="${1:---debug}"
ALLOW_UNSIGNED=0
[ "${2:-}" = "--allow-unsigned" ] && ALLOW_UNSIGNED=1
case "$MODE" in
  --debug)   TASK="assembleDebug" ;;
  --release) TASK="assembleRelease" ;;
  --aab)     TASK="bundleRelease" ;;
  --test)    TASK="testDebugUnitTest" ;;
  *) echo "uso: $0 [--debug|--release|--aab|--test]" >&2; exit 2 ;;
esac
KS="${NESTSTORE_KEYSTORE:-${REDMI_DRIVE_KEYSTORE:-}}"
if [ "$MODE" = "--release" ] || [ "$MODE" = "--aab" ]; then
  if [ -z "$KS" ] && [ "$ALLOW_UNSIGNED" != "1" ]; then
    echo "ERROR: sin NESTSTORE_KEYSTORE el artefacto saldría SIN" \
      "FIRMAR (no publicable). Configura el keystore externo o" \
      "usa --allow-unsigned para inspección local." >&2
    exit 1
  elif [ -n "$KS" ] && [ ! -f "$KS" ]; then
    echo "ERROR: keystore no encontrado: $KS" >&2; exit 1
  fi
fi
(cd app && ./gradlew "$TASK")
if [ "$MODE" != "--test" ]; then
  VER=$(grep -oE 'versionName = "[^"]+"' app/app/build.gradle.kts | cut -d'"' -f2)
  mkdir -p dist/app
  case "$MODE" in
    --debug)   SRC="app/app/build/outputs/apk/debug" ;;
    --release) SRC="app/app/build/outputs/apk/release" ;;
    --aab)     SRC="app/app/build/outputs/bundle/release" ;;
  esac
  rm -f dist/app/*.apk dist/app/*.aab
  find "$SRC" -type f \( -name '*.apk' -o -name '*.aab' \) \
    -exec cp {} dist/app/ \;
  (cd dist/app && sha256sum -- * > SHA256SUMS)
  echo "App $VER -> dist/app/"; cat dist/app/SHA256SUMS
fi
