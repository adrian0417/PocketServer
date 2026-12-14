# Guía rápida PocketServer (sin ser técnico)

[English below](#quick-guide-english)

PocketServer convierte un móvil antiguo en servidor de casa.
NestStore, su servicio de fotos/archivos instalado por defecto,
guarda tus fotos en tu Wi-Fi, sin cuentas ni suscripciones.
Nada sale de casa y no hay que abrir el router.

## Qué necesitas

- Un móvil antiguo enchufado, siempre en la Wi-Fi de casa
  (será el servidor).
- Tu móvil de diario con la app NestStore (el cliente).

## Puesta en marcha (una vez)

1. En el móvil servidor, instala el servidor siguiendo
   `docs/instalacion.md` (o pide a quien te lo montó que lo
   deje arrancado). Anota la **frase maestra** que elijas y
   guárdala como una contraseña: no la compartas.
2. En tu móvil, abre NestStore y pulsa **Buscar NestStore**:
   encuentra el servidor solo, en tu Wi-Fi, sin escribir
   direcciones.
3. Introduce la frase maestra para **emparejar** tu móvil.
   A partir de ahí tu móvil usa su propia credencial y la
   frase solo hace falta para emparejar móviles nuevos.
4. Acepta el permiso de fotos y deja la subida automática
   activada: las fotos nuevas suben solas al llegar a casa.

## Uso diario

- **Galería**: tus fotos del servidor; toca una para verla,
  compartirla o guardarla sin conexión.
- **Inicio**: buscador (toca un resultado para abrirlo) y
  servicios (Notas, Música, Documentos, Sensores, Copias…).
- **Álbumes**: selecciona fotos → Añadir a álbum.
- **Sin Wi-Fi de casa**: la app muestra lo guardado sin
  conexión; lo demás espera a volver a casa. Nada se pierde.
- **Actualizaciones**: la app se actualiza desde dentro
  (Ajustes → Actualizaciones); no instales APK de sitios
  desconocidos.

## Si algo falla

- «No se encontró NestStore»: comprueba que el móvil servidor
  está encendido, enchufado y en la misma Wi-Fi.
- «Frase maestra no válida»: revísala en Ajustes → Seguridad;
  distingue mayúsculas.
- Un enlace de emparejamiento te pedirá confirmación antes de
  fijar un servidor: si no lo esperabas, cancela.
- Haz una **copia externa** de vez en cuando (Copias →
  crear paquete y guardarlo fuera de casa): el servidor es un
  móvil viejo y puede fallar. La app te lo recuerda sin forzar.

## Quick guide (English)

PocketServer turns an old phone into your home server.
NestStore, its default photos/files service, keeps photos there,
on your Wi-Fi, with no accounts or subscriptions.
Nothing leaves home and you never open your router.

1. Keep the old server phone plugged in on your home Wi-Fi
   (install per `docs/instalacion.md`). Choose a **master
   passphrase** and keep it like a password.
2. On your everyday phone, open NestStore and tap **Find
   NestStore**: it locates the server on your Wi-Fi by itself.
3. Enter the master passphrase once to **pair** your phone;
   afterwards it uses its own credential.
4. Allow photo access and leave automatic upload on.

Daily use: Gallery for your photos, Home search (tap a result
to open it), services (Notes, Music, Documents, Sensors,
Backups), albums via select → Add to album. Away from home,
offline-saved items still open and uploads wait. Updates come
from inside the app. If the server is not found, check it is
on, plugged in and on the same Wi-Fi. Make an **external
backup** now and then: an old phone can fail.
