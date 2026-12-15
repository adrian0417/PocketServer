# PocketServer

[English](README.en.md) · **Estado: código publicado en GitHub
(adrian0417/PocketServer), licencia Apache-2.0 (ver `LICENSE`,
`NOTICE` y `docs/publicacion.md`).**

**PocketServer** es la plataforma genérica: convierte un móvil
antiguo reutilizado (o un Linux cualquiera) en servidor doméstico
configurable, sin root, sin abrir el router y sin cuentas de
terceros. **NestStore viene instalado por defecto** como servicio
residente de archivos/fotos (subida automática, galería, álbumes y
copias incrementales opcionalmente cifradas). El resto del catálogo
—Notas, Voz, Asistente, Sensores y servicios propios
por manifiesto— se instala, activa, desactiva y configura según
necesidad. Música, Documentos y Copias son funciones de NestStore,
no servicios separados. Incluye una web LAN complementaria (no
equivalente a la app: la gestión completa vive en el cliente
Android) y español/English en las superficies principales.

| Componente | Versión | Qué es |
|---|---|---|
| `app/` | 1.64.0 (versionCode 86) | Cliente Android Kotlin, minSdk 29 |
| `server/` | 1.36.2 (schema v19) | Servidor Python solo-stdlib (Pillow opcional), Termux/Linux |
| `services/` | — | Guía de servicios ligeros y manifiestos propios |
| `shared/` | API v1 | Contrato y versiones |
| `docs/` | — | Instalación, publicación, arquitectura |
| `scripts/` | — | Build, empaquetado, tests, escaneo |

Los identificadores internos legacy (`es.redmidrive.app`,
paquete Python `redmi_drive`, alias mDNS/QR) se conservan a
propósito: renombrarlos rompería emparejamientos, datos y
actualizaciones de instalaciones existentes.

## Arranque rápido

Servidor (Termux en el móvil antiguo o Linux):

```sh
cd server
./install.sh --data-dir ~/neststore-data --check   # diagnóstico, no toca nada
./install.sh --data-dir ~/neststore-data --dry-run # alias de --check
./install.sh --data-dir ~/neststore-data           # idempotente
./install.sh --data-dir ~/neststore-data --start   # escucha en la LAN :8080
```

Cliente: instala la APK en el móvil nuevo, abre la app en la misma
Wi-Fi (descubre el servidor por LAN o por QR de `/setup`) e
introduce la frase maestra una sola vez —está en
`<data-dir>/token.txt` del servidor, no se imprime en pantalla—;
queda un token de dispositivo revocable y la frase no se guarda en
el cliente.

Guía completa: [docs/instalacion.md](docs/instalacion.md).
Beta/fiabilidad y segundo nodo paso a paso:
[docs/beta.md](docs/beta.md). Fase 4 completa: clúster doméstico
(QR, réplicas, reparación/evacuación), cómputo distribuido,
familia/permisos, experiencia (recuerdos/música/documentos) y
fiabilidad/publicación local; un nodo basta para todo.

## Desarrollo

```sh
scripts/test.sh            # tests servidor + versiones + escaneo
scripts/test.sh --app      # + tests unitarios Android (Gradle)
scripts/build-app.sh --debug
scripts/build-app.sh --release   # APK; firmada solo con keystore externo
scripts/build-app.sh --aab       # AAB para tienda; idem
scripts/build-server.sh          # tarball reproducible + SHA-256
scripts/package-release.sh       # release en dist/ + SHA256SUMS
scripts/package-release.sh --with-app
```

## Seguridad, privacidad y límites (honestos)

- HTTP en LAN sin cifrar en tránsito: modelo de red doméstica de
  confianza. No exponer el puerto a internet sin VPN/TLS delante.
- Tokens de dispositivo revocables y hasheados en servidor; el QR
  de emparejamiento no contiene secretos. Ver `SECURITY.md`.
- Sin root no hay aislamiento tipo contenedor real para servicios:
  cada uno corre con su directorio/puerto loopback/token, pero
  comparte usuario del sistema operativo.
- La copia en el servidor no es copia externa hasta descargarla
  fuera y confirmarla; la primera copia externa sigue siendo
  responsabilidad del usuario.
- Sin telemetría ni nube: los datos viven en tu servidor y tu
  móvil. Ver `PRIVACY.md`.
- Licencia: **Apache-2.0** (ver `LICENSE` y `NOTICE`);
  componentes de terceros en `THIRD_PARTY_NOTICES.md`.
