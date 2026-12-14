#!/bin/sh
# Instalador PocketServer genérico (NestStore por defecto) e idempotente (fase 3).
# Funciona en Termux (móvil antiguo) y en Linux sin root y sin rutas
# fijas: todo cuelga de --data-dir (por defecto ~/drive-data) y del
# directorio de este script. No borra datos, no imprime la frase
# maestra y no abre el router: el servidor escucha en la LAN y los
# servicios ligeros solo en loopback tras el proxy autenticado.
#
# Uso:
#   ./install.sh [--data-dir DIR] [--profile auto|low|medium|high]
#                [--port 8080] [--start] [--check|--dry-run] [--wizard]
set -eu
cd "$(dirname "$0")"
ROOT="$(pwd)"
# Datos: instalación nueva en ~/neststore-data; si existe el
# directorio legacy se reutiliza tal cual (migración de marca sin
# mover datos ni perder emparejamiento/server_id).
if [ -n "${DRIVE_DATA_DIR:-}" ]; then DATA_DIR="$DRIVE_DATA_DIR"
elif [ -d "$HOME/redmi-drive-data" ]; then DATA_DIR="$HOME/redmi-drive-data"
else DATA_DIR="$HOME/neststore-data"; fi
PROFILE="auto"
PORT="${DRIVE_PORT:-8080}"
START=0
CHECK=0
WIZARD=0
while [ $# -gt 0 ]; do
  case "$1" in
    --data-dir) DATA_DIR="$2"; shift 2 ;;
    --profile) PROFILE="$2"; shift 2 ;;
    --port) PORT="$2"; shift 2 ;;
    --start) START=1; shift ;;
    --check|--dry-run) CHECK=1; shift ;;
    --wizard) WIZARD=1; shift ;;
    *) echo "opción no válida: $1" >&2; exit 2 ;;
  esac
done

command -v python3 >/dev/null 2>&1 || {
  echo "Falta python3. En Termux: pkg install python" >&2; exit 1; }

# Adaptador: Termux si PREFIX lo dice; si no, Linux/genérico.
case "${PREFIX:-}" in
  *com.termux*) ADAPTER="termux" ;;
  *) ADAPTER="linux/generic" ;;
esac
echo "Adaptador: $ADAPTER · datos: $DATA_DIR · perfil: $PROFILE"

if [ "$WIZARD" = "1" ]; then
  exec python3 tools/setup_wizard.py --data-dir "$DATA_DIR" \
    --profile "$PROFILE" --port "$PORT" --apply
fi
if [ "$CHECK" = "1" ]; then
  exec python3 tools/bootstrap.py --root "$ROOT" --data-dir "$DATA_DIR" \
    --profile "$PROFILE" --port "$PORT" --check
fi

python3 tools/bootstrap.py --root "$ROOT" --data-dir "$DATA_DIR" \
  --profile "$PROFILE" --port "$PORT"

if [ "$START" = "1" ]; then
  echo "Arrancando en http://0.0.0.0:$PORT (LAN; Ctrl+C para parar)"
  DRIVE_DATA_DIR="$DATA_DIR" DRIVE_HOST="0.0.0.0" DRIVE_PORT="$PORT" \
    DRIVE_PROFILE="$PROFILE" exec python3 server.py
fi
echo "Listo. Arranca con: DRIVE_DATA_DIR=\"$DATA_DIR\" DRIVE_HOST=0.0.0.0 python3 server.py"
echo "Empareja desde la app NestStore en la misma Wi-Fi (asistente, descubrimiento LAN o texto QR en /setup)."
