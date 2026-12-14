#!/bin/sh
# Tarball reproducible del servidor (código + instalador +
# ejemplos de servicios + docs del servidor). Sin datos ni secretos.
set -eu
cd "$(dirname "$0")/.."
VER=$(grep -oE '__version__ = "[^"]+"' server/redmi_drive/__init__.py | cut -d'"' -f2)
OUT="dist/server"
mkdir -p "$OUT"
STAGE=$(mktemp -d)
trap 'rm -rf "$STAGE"' EXIT
mkdir -p "$STAGE/pocketserver-server-$VER"
cp -R server/. "$STAGE/pocketserver-server-$VER/"
cp LICENSE NOTICE THIRD_PARTY_NOTICES.md "$STAGE/pocketserver-server-$VER/" 2>/dev/null || true
find "$STAGE" -name __pycache__ -type d -prune -exec rm -rf {} +
find "$STAGE" -type f \( -name '*.pyc' -o -name 'token.txt' \
  -o -name 'server-id.txt' -o -name '*.sqlite3*' \
  -o -name '*.keystore' -o -name '*.jks' \) -delete
EPOCH="${SOURCE_DATE_EPOCH:-$(git log -1 --format=%ct 2>/dev/null || echo 0)}"
# gzip -n: sin nombre/mtime en la cabecera (reproducible).
tar --sort=name --owner=0 --group=0 --numeric-owner \
  --mtime="@$EPOCH" -cf - -C "$STAGE" "pocketserver-server-$VER" \
  | gzip -n > "$OUT/pocketserver-server-$VER.tar.gz"
(cd "$OUT" && sha256sum "pocketserver-server-$VER.tar.gz" \
  > "pocketserver-server-$VER.tar.gz.sha256")
echo "Servidor $VER -> $OUT/pocketserver-server-$VER.tar.gz"
cat "$OUT/pocketserver-server-$VER.tar.gz.sha256"
