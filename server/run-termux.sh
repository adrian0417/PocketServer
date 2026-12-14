#!/data/data/com.termux/files/usr/bin/sh
# Arranque PocketServer en Termux (NestStore por defecto) (cualquier móvil Android antiguo).
set -eu
cd "$(dirname "$0")"

# Config persistente del instalador: nueva en ~/.config/neststore,
# con fallback a la legacy para no perder cuota/umbral ya calculados.
CONFIG_FILE="${DRIVE_CONFIG_FILE:-$HOME/.config/neststore/env}"
[ -f "$CONFIG_FILE" ] || CONFIG_FILE="$HOME/.config/redmi-drive/env"
if [ -f "$CONFIG_FILE" ]; then
  # shellcheck disable=SC1090
  . "$CONFIG_FILE"
fi

# Datos: legacy si existe (migración sin mover), si no el nuevo.
if [ -z "${DRIVE_DATA_DIR:-}" ] && [ -d "$HOME/redmi-drive-data" ]; then
  DRIVE_DATA_DIR="$HOME/redmi-drive-data"
fi
export DRIVE_HOST="${DRIVE_HOST:-0.0.0.0}"
export DRIVE_PORT="${DRIVE_PORT:-8080}"
export DRIVE_DATA_DIR="${DRIVE_DATA_DIR:-$HOME/neststore-data}"
export DRIVE_QUOTA_BYTES="${DRIVE_QUOTA_BYTES:-10737418240}"
export DRIVE_BACKUP_THRESHOLD_BYTES="${DRIVE_BACKUP_THRESHOLD_BYTES:-5368709120}"
exec python3 server.py
