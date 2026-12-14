#!/data/data/com.termux/files/usr/bin/sh
# Instalación PocketServer en cualquier móvil Android antiguo con Termux
# (+ Termux:Boot). Idempotente: no borra datos, frase ni identidad
# existentes; si hay instalación legacy se reutiliza sin mover nada.
set -eu
cd "$(dirname "$0")"
PROJECT_DIR="$(pwd)"

# Datos y config: legacy si existen, si no los nombres NestStore.
if [ -d "$HOME/redmi-drive-data" ]; then DATA_DIR="$HOME/redmi-drive-data"
else DATA_DIR="$HOME/neststore-data"; fi
if [ -f "$HOME/.config/redmi-drive/env" ] && [ ! -f "$HOME/.config/neststore/env" ]; then
  CONFIG_DIR="$HOME/.config/redmi-drive"
else CONFIG_DIR="$HOME/.config/neststore"; fi
echo "== PocketServer/NestStore: datos en $DATA_DIR =="

echo "== Instalando dependencias =="
pkg update -y
pkg install -y python python-pillow curl unzip iproute2
python3 -c "from PIL import Image; print('Pillow OK')"

echo "== Asistente: hardware/perfil/compatibilidad =="
python3 tools/setup_wizard.py --data-dir "$DATA_DIR" || true

echo "== Calculando cuota según espacio libre =="
# df -Pk: columna 4 = disponible en KiB.
AVAIL_KB="$(df -Pk "$HOME" | awk 'NR==2 {print $4}')"
AVAIL_BYTES=$((AVAIL_KB * 1024))
RESERVE_BYTES=$((8 * 1024 * 1024 * 1024))
QUOTA_BYTES=$((AVAIL_BYTES - RESERVE_BYTES))
MIN_QUOTA=$((5 * 1024 * 1024 * 1024))
MAX_QUOTA=$((40 * 1024 * 1024 * 1024))
[ "$QUOTA_BYTES" -lt "$MIN_QUOTA" ] && QUOTA_BYTES="$MIN_QUOTA"
[ "$QUOTA_BYTES" -gt "$MAX_QUOTA" ] && QUOTA_BYTES="$MAX_QUOTA"
BACKUP_BYTES=$((QUOTA_BYTES / 2))
MAX_BACKUP=$((20 * 1024 * 1024 * 1024))
[ "$BACKUP_BYTES" -gt "$MAX_BACKUP" ] && BACKUP_BYTES="$MAX_BACKUP"

mkdir -p "$CONFIG_DIR" "$DATA_DIR" "$HOME/logs" "$HOME/.termux/boot"
[ -f "$CONFIG_DIR/env" ] || cat > "$CONFIG_DIR/env" <<EOF
DRIVE_QUOTA_BYTES="\${DRIVE_QUOTA_BYTES:-$QUOTA_BYTES}"
DRIVE_BACKUP_THRESHOLD_BYTES="\${DRIVE_BACKUP_THRESHOLD_BYTES:-$BACKUP_BYTES}"
EOF
echo "Libre: $((AVAIL_BYTES / 1024 / 1024 / 1024)) GiB · Cuota NestStore: $((QUOTA_BYTES / 1024 / 1024 / 1024)) GiB · Aviso backup: $((BACKUP_BYTES / 1024 / 1024 / 1024)) GiB"

echo "== Configurando arranque automático (Termux:Boot) =="
cat > "$HOME/.termux/boot/start-neststore" <<EOF
#!/data/data/com.termux/files/usr/bin/sh
exec sh "$PROJECT_DIR/start-server.sh"
EOF
chmod +x "$HOME/.termux/boot/start-neststore" \
  "$PROJECT_DIR/run-termux.sh" "$PROJECT_DIR/start-server.sh" \
  "$PROJECT_DIR/install-clean.sh" "$PROJECT_DIR/server.py"

echo "== Arrancando el servidor =="
nohup sh "$PROJECT_DIR/start-server.sh" >/dev/null 2>&1 &

# Espera a que responda en local (máx. ~30 s).
# Health-check con Python, no curl: un curl roto por actualización parcial
# de librerías (libcurl/SSL) daba un falso negativo con el servidor en marcha.
i=0
until python3 -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8080/health', timeout=2)" >/dev/null 2>&1; do
  i=$((i + 1))
  if [ "$i" -ge 30 ]; then
    echo "ERROR: el servidor no respondió en 30 s. Revisa: tail -n 50 ~/logs/neststore.log"
    exit 1
  fi
  sleep 1
done

IP="$(ip -4 addr show wlan0 2>/dev/null | awk '/inet /{print $2}' | cut -d/ -f1 | head -n 1)"
[ -n "$IP" ] || IP="IP-DEL-MOVIL-SERVIDOR"
echo
echo "OK: PocketServer en marcha (NestStore por defecto)."
echo "Asistente web: http://$IP:8080/setup · URL: http://$IP:8080"
echo "Frase maestra: está en $DATA_DIR/token.txt (no la compartas; la app la pide una vez al emparejar)."
echo "Log: tail -f ~/logs/neststore.log"
echo "Pendiente manual en Android: batería sin restricciones + autoinicio de Termux y Termux:Boot (el ajuste varía por fabricante)."
