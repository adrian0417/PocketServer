#!/bin/sh
# Escaneo de secretos/datos/builds antes de publicar. Falla si
# encuentra credenciales, datos de usuario o artefactos.
set -eu
cd "$(dirname "$0")/.."
FAIL=0
BAD=$(find . -path ./.git -prune -o -path ./dist -prune -o -type f \( \
  -name '*.keystore' -o -name '*.jks' -o -name 'token.txt' -o \
  -name 'server-id.txt' -o -name '*.sqlite3*' -o -name '*.apk' -o \
  -name '*.aab' -o -name '*.rdbk' -o -name 'local.properties' -o \
  -name '*.pem' -o -name 'id_rsa*' \) -print)
if [ -n "$BAD" ]; then echo "Archivos prohibidos:"; echo "$BAD"; FAIL=1; fi
if grep -R -I -E -n \
  'BEGIN (RSA |EC |OPENSSH )?PRIVATE KEY|ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|AKIA[0-9A-Z]{16}|rd1\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{20,}|rg1\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{20,}' \
  --exclude-dir=.git --exclude-dir=dist \
  --exclude=scan-secrets.sh . ; then
  echo "Posibles secretos (arriba)"; FAIL=1
fi
if grep -R -I -E -n \
  '(password|passwd|secret|api[_-]?key)[[:space:]]*[:=][[:space:]]*"[^"$][^"]{7,}"' \
  --exclude-dir=.git --exclude-dir=dist --exclude=scan-secrets.sh \
  --exclude='*.example' . | grep -v -i 'ejemplo\|example\|placeholder' ; then
  echo "Posibles credenciales literales (arriba)"; FAIL=1
fi
if grep -R -I -E -n '100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\.[0-9]+\.[0-9]+' \
  --exclude-dir=.git --exclude-dir=dist --exclude=scan-secrets.sh . \
  | grep -vE '100\.64\.0\.(0|1)([^0-9]|$)' ; then
  echo "Posibles IPs CGNAT/Tailscale reales (arriba); usa 100.64.0.1 de ejemplo"; FAIL=1
fi
[ "$FAIL" = "0" ] && echo "Escaneo OK: sin secretos/datos/builds"
exit "$FAIL"
