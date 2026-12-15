# Instalación PocketServer

PocketServer es la plataforma; NestStore viene instalado por
defecto como servicio de archivos/fotos. El resto de servicios
se configura después desde el catálogo/manifiestos.

Dos piezas separadas: **servidor** (móvil antiguo con Termux o
Linux) y **app** (móvil nuevo). Misma Wi-Fi, sin abrir el router.

## 1. Servidor en móvil antiguo (Termux)

1. Instala Termux (y Termux:Boot para arranque al encender).
   Batería sin restricciones y autoinicio activado para Termux.
2. `pkg install python` (opcional `python-pillow` para miniaturas
   en servidor; sin él las genera el cliente).
3. Copia el tarball del servidor (`scripts/build-server.sh` o la
   release), descomprime y entra en `server/`. Verifica antes el
   SHA-256 publicado (`SHA256SUMS`).
4. Diagnóstico sin tocar nada:
   `./install.sh --data-dir ~/neststore-data --check`
   (alias `--dry-run`). Muestra adaptador, perfil low/medium/high
   y compatibilidad (Python ≥3.10, SQLite, espacio). Asistente
   guiado: `./install.sh --data-dir ~/neststore-data --wizard`
   (también web `/setup` una vez arrancado, con QR).
5. Instalación idempotente (repetirla no borra ni duplica):
   `./install.sh --data-dir ~/neststore-data`
   Crea datos/config, `platform.json` sin secretos, `server_id` y
   frase maestra solo si no existían. No crea ningún servicio de
   ejemplo: Notas es el servicio real del catálogo.
   La frase **no se imprime**: está en `~/neststore-data/token.txt`
   (0600) para leerla tú en ese móvil. Si existe un directorio
   legacy `~/redmi-drive-data`, se reutiliza tal cual.
6. Arranque supervisado (wake lock + relanzamiento, idempotente):
   `DRIVE_DATA_DIR=~/neststore-data sh start-server.sh`
   o en primer plano
   `./install.sh --data-dir ~/neststore-data --start`.
   Con Termux:Boot, deja un script en `~/.termux/boot/` que llame a
   `start-server.sh` (ver `install-clean.sh` como referencia de
   reinstalación limpia en Termux; no la uses sobre datos reales
   sin copia previa).
7. Healthcheck: `../scripts/healthcheck.py http://127.0.0.1:8080`
   y `curl -s http://127.0.0.1:8080/health`.

## 2. Servidor en Linux

Igual sin Termux: Python 3.10+, `./install.sh --data-dir
~/neststore-data --start`. Para servicio systemd de usuario,
`ExecStart` apuntando a `python3 server.py` con
`DRIVE_DATA_DIR`, `DRIVE_HOST=0.0.0.0`. No expongas el puerto a
internet sin VPN/TLS delante.

## 3. Datos y configuración

Todo cuelga de `--data-dir` (nada de rutas fijas):

```text
<data-dir>/catalog.sqlite3   catálogo SQLite
<data-dir>/objects/          objetos por SHA-256
<data-dir>/derivatives/      miniaturas/previews
<data-dir>/uploads/ backups/ updates/
<data-dir>/services/<id>/    datos/logs/manifiesto por servicio
<data-dir>/platform.json     config declarativa SIN secretos
<data-dir>/token.txt         frase maestra (0600, no compartir)
<data-dir>/server-id.txt     identidad fijada por los clientes
```

El entorno manda sobre `platform.json`: `DRIVE_HOST`, `DRIVE_PORT`,
`DRIVE_PROFILE=auto|low|medium|high`, `DRIVE_QUOTA_BYTES`,
`DRIVE_BACKUP_THRESHOLD_BYTES`, `DRIVE_SERVICES_ENABLED`.
Actualizar el servidor = sustituir el código y rearrancar: las
migraciones son idempotentes y los datos no se tocan. Haz copia del
data-dir antes de actualizar, como con cualquier servidor.

## 4. App y emparejamiento QR/frase

1. Instala la APK (release firmada con keystore externo, o debug
   para probar) en el móvil nuevo, misma Wi-Fi. Verifica su
   SHA-256 contra `SHA256SUMS` de la release.
2. La app descubre el servidor (última URL, mDNS
   `_neststore._tcp` + alias legacy, broadcast UDP, escaneo LAN).
   Alternativa QR: la web `/setup` del servidor muestra el QR/texto
   `neststore://pair?...` con URL, `server_id`, versión y perfil
   —**sin la frase**—; con credencial también
   `GET /api/v1/pairing`.
3. La app verifica `/health`, fija el `server_id` y pide la frase
   maestra una sola vez: crea un token de dispositivo revocable y
   la frase no queda guardada en el cliente.
4. Cada dispositivo se empareja con su token; revocar uno no
   afecta a los demás (web/app → Dispositivos, con frase maestra).

## 5. Límites

HTTP LAN sin cifrar (decisión para red doméstica); servicios sin
aislamiento duro sin root; el móvil servidor debe estar enchufado
o con batería sana; la primera copia externa hay que descargarla
fuera y confirmarla a mano; beta cerrada con hardware variado
pendiente antes de publicación abierta.
