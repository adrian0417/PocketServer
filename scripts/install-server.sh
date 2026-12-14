#!/bin/sh
# Atajo al instalador del servidor (idempotente, Termux/Linux).
# Argumentos tal cual: --data-dir, --check/--dry-run, --wizard,
# --profile, --port, --start. Ver docs/instalacion.md.
set -eu
cd "$(dirname "$0")/.."
exec sh server/install.sh "$@"
