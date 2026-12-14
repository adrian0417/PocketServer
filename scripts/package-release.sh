#!/bin/sh
# Release completa en dist/: servidor + fuentes + checksums.
# --with-app añade APK/AAB release (firmados si hay keystore externo).
# No sube nada a ningún remoto: empaquetar != publicar.
# Árbol sucio = ERROR (v1.51.2): antes solo avisaba y el zip de
# fuentes salía de HEAD, distinto del servidor empaquetado del
# árbol: una release incoherente en silencio. --allow-dirty solo
# para pruebas locales, nunca para una release publicable.
set -eu
cd "$(dirname "$0")/.."
ALLOW_DIRTY=0; WITH_APP=0
for arg in "$@"; do
  case "$arg" in
    --allow-dirty) ALLOW_DIRTY=1 ;;
    --with-app) WITH_APP=1 ;;
    *) echo "uso: $0 [--with-app] [--allow-dirty]" >&2; exit 2 ;;
  esac
done
if [ -n "$(git status --porcelain 2>/dev/null)" ] && \
   [ "$ALLOW_DIRTY" != "1" ]; then
  echo "ERROR: árbol sucio; commitea antes de empaquetar una" \
    "release (o --allow-dirty para prueba local)." >&2
  git status --short >&2
  exit 1
fi
python3 scripts/check-versions.py
sh scripts/scan-secrets.sh
sh scripts/build-server.sh
if [ "$WITH_APP" = "1" ]; then
  sh scripts/build-app.sh --release
  sh scripts/build-app.sh --aab
fi
mkdir -p dist
APP_VER=$(grep -oE 'versionName = "[^"]+"' app/app/build.gradle.kts | cut -d'"' -f2)
SRV_VER=$(grep -oE '__version__ = "[^"]+"' server/redmi_drive/__init__.py | cut -d'"' -f2)
if git rev-parse --verify HEAD >/dev/null 2>&1; then
  git archive --format=zip \
    --prefix="pocketserver-app$APP_VER-server$SRV_VER/" \
    -o "dist/pocketserver-fuente-app$APP_VER-server$SRV_VER.zip" HEAD
else
  echo "AVISO: sin commit HEAD, zip de fuentes omitido" >&2
fi
cat > dist/RELEASE-NOTES.md <<EOF
# PocketServer — app NestStore $APP_VER / servidor $SRV_VER

- Servidor: pocketserver-server-$SRV_VER.tar.gz (Termux/Linux,
  instalador idempotente con --check/--dry-run, ver
  docs/instalacion.md).
- App: APK/AAB $APP_VER si se construyó con --with-app
  (firmada con keystore externo; sin él, build-app.sh falla).
- Licencia: Apache-2.0 (ver LICENSE y NOTICE).
  Verifica SHA256SUMS antes de instalar.
EOF
(cd dist && find . -type f ! -name SHA256SUMS -print0 | sort -z | \
  xargs -0 sha256sum > SHA256SUMS)
echo "Release en dist/:"; cat dist/SHA256SUMS
