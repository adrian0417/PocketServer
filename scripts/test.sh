#!/bin/sh
# Tests: servidor (unittest) + versiones + escaneo.
# --app añade tests unitarios Android vía Gradle.
# Sin pipes que enmascaren el código de salida.
set -eu
cd "$(dirname "$0")/.."
python3 scripts/check-versions.py
sh scripts/scan-secrets.sh
(cd server && python3 -m unittest discover -s tests)
if [ "${1:-}" = "--app" ]; then
  (cd app && ./gradlew testDebugUnitTest)
fi
echo "Tests OK"
