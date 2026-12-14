#!/data/data/com.termux/files/usr/bin/sh
# Supervisor mínimo: wake lock + relanzamiento si el servidor cae.
# Idempotente mediante pidfile validado; seguro de llamar desde
# Termux:Boot y desde los instaladores.
#
# v4: el pidfile sobrevive al reinicio, así que un PID reutilizado por
# otro proceso ya no se confunde con un supervisor vivo. Cada invocación
# queda registrada con timestamp en ~/logs/boot.log para poder medir
# cuánto tarda Termux:Boot en levantar el servicio tras reiniciar.
set -u
cd "$(dirname "$0")" || exit 1

if [ -n "${DRIVE_DATA_DIR:-}" ]; then DATA_DIR="$DRIVE_DATA_DIR"
elif [ -d "$HOME/redmi-drive-data" ]; then DATA_DIR="$HOME/redmi-drive-data"
else DATA_DIR="$HOME/neststore-data"; fi
export DRIVE_DATA_DIR="$DATA_DIR"
mkdir -p "$DATA_DIR" "$HOME/logs"
PID_FILE="$DATA_DIR/server-supervisor.pid"
BOOT_LOG="$HOME/logs/boot.log"
SERVER_LOG="$HOME/logs/neststore.log"

log_boot() {
  echo "$(date '+%Y-%m-%d %H:%M:%S') $*" >> "$BOOT_LOG"
}

is_supervisor_pid() {
  pid="$1"
  case "$pid" in
    ''|*[!0-9]*) return 1 ;;
  esac
  [ "$pid" != "$$" ] || return 1
  kill -0 "$pid" 2>/dev/null || return 1
  # /proc/<pid>/cmdline viene separado por NUL. Si no se puede leer o no
  # menciona este supervisor, el pidfile es obsoleto (p. ej. PID
  # reutilizado tras un reinicio) y no debe bloquear el arranque.
  cmdline="$(tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null || true)"
  case "$cmdline" in
    *start-server.sh*) return 0 ;;
    *) return 1 ;;
  esac
}

log_boot "start-server.sh invocado (PID $$)"

if [ -f "$PID_FILE" ]; then
  OLD_PID="$(cat "$PID_FILE" 2>/dev/null || true)"
  if is_supervisor_pid "$OLD_PID"; then
    log_boot "supervisor ya en marcha (PID $OLD_PID); no se duplica"
    echo "El servidor ya está supervisado (PID $OLD_PID)."
    exit 0
  fi
  if [ -n "$OLD_PID" ]; then
    log_boot "pidfile obsoleto descartado (PID $OLD_PID)"
  fi
  rm -f "$PID_FILE"
fi

echo "$$" > "$PID_FILE"
CHILD_PID=""
stop_supervisor() {
  log_boot "supervisor detenido (PID $$)"
  [ -n "$CHILD_PID" ] && kill "$CHILD_PID" 2>/dev/null || true
  rm -f "$PID_FILE"
  exit 0
}
trap stop_supervisor INT TERM

command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock || true

while true; do
  log_boot "arrancando server.py"
  sh ./run-termux.sh >> "$SERVER_LOG" 2>&1 &
  CHILD_PID=$!
  wait "$CHILD_PID" || true
  CHILD_PID=""
  log_boot "server.py detenido; relanzando en 5 s"
  echo "$(date '+%Y-%m-%d %H:%M:%S') servidor detenido; relanzando en 5 s" >> "$SERVER_LOG"
  sleep 5 &
  CHILD_PID=$!
  wait "$CHILD_PID" || true
  CHILD_PID=""
done
