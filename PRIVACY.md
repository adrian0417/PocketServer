# Privacidad / Privacy

PocketServer/NestStore no tiene nube, cuentas ni telemetría: no envía datos a
ningún tercero por diseño.

- **Datos**: fotos/archivos, catálogo SQLite, notas y copias viven
  en el directorio de datos del servidor que tú controlas
  (`--data-dir`) y en la caché local de la app. Nada sale de tu
  red local salvo que tú descargues una copia o compartas un
  enlace temporal en la LAN.
- **Credenciales**: la frase maestra vive solo en el servidor
  (`token.txt`, permisos 0600). Cada móvil cliente guarda un token
  de dispositivo revocable cifrado con Android Keystore; el
  servidor solo guarda su hash SHA-256. El QR de emparejamiento no
  contiene secretos.
- **Análisis local opt-in**: OCR/etiquetado (ML Kit on-device,
  modelo empaquetado) y reconocimiento de personas están apagados
  por defecto; si los activas, procesan en el móvil cliente, sin
  subir imágenes a ningún servicio.
- **Ubicación EXIF**: apagada por defecto; solo se muestra si la
  activas expresamente.
- **Logs**: el servidor registra actividad sin secretos (sin frase
  ni tokens) en su directorio de datos; revísalos y bórralos cuando
  quieras, son tuyos.
- **Compartidos/invitados LAN**: enlaces temporales con caducidad
  y límite, revocables; quien tenga el enlace en tu Wi-Fi puede
  ver ese contenido hasta que caduque o lo revoques.
- **Límite honesto**: el tráfico LAN va por HTTP sin cifrar
  (modelo de red doméstica de confianza). No expongas el puerto a
  internet sin VPN/TLS delante.

English summary: no cloud, no accounts, no telemetry. Data stays
on your server/phone; the master passphrase never leaves the
server; device tokens are revocable and hashed server-side;
on-device analysis and EXIF location are opt-in and off by
default; LAN traffic is plain HTTP, so do not expose it to the
internet without a VPN/TLS in front.
