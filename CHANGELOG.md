# Changelog

## App 1.51.2 / Servidor 1.35.2 — 2026-12-14

- Catálogo limpio: NestStore, Notas, Voz, Asistente y Sensores.
  Música/Documentos/Copias dejan de ser servicios duplicados; son
  funciones de NestStore y se conservan datos/concesiones legacy.
- Voz: TTS eSpeak NG + PulseAudio por el altavoz del servidor,
  cola/parar/velocidad/tono, preset es-ES «tipo Loquendo» libre
  (no es Loquendo; Piper es_ES queda como opción instalable) y
  efectos sintetizados CC0 insertables como `[ding]` o 🔔.
  Volumen del servicio 0–100 persistente (ganancia propia, no
  cambia el volumen general del móvil), con silencio y prueba.
- Asistente: Qwen3-0.6B Q4_K_M local con llama.cpp, bajo demanda;
  medido en Redmi 10C a 20,8 tok/s de generación.

## Sin publicar — 2026-12-14

- Plataforma renombrada a **PocketServer**: título genérico de
  servidor móvil configurable; **NestStore queda como servicio
  residente preinstalado por defecto** y el resto del catálogo es
  instalable/configurable por manifiesto. Compatibilidad intacta:
  paquete Android, firma, discovery/QR legacy, datos y emparejamiento
  no cambian.

- Licencia **Apache-2.0** elegida por el autor: texto oficial en
  `LICENSE`, titular en `NOTICE`, terceros en
  `THIRD_PARTY_NOTICES.md`; estado de fiabilidad actualizado.

## App 1.50.0 / Servidor 1.34.0 — 2026-12-14

Pulido autorizado (bloques 1–3 + publicación local):

- English completo: diálogos traducidos al mostrar, errores del
  servidor localizados sin JSON crudo, web sin JSON como mensaje,
  /setup con escape HTML y QR de unión solo explícito.
- Estabilidad: galería refresh encolado/paginación por generación,
  índice de cronología reintentable con tope, sync single-flight.
- Histórico reconciliado por hash con el servidor (preview y
  subida); activar histórico solo tipos con pendientes reales.
- Flujos: Añadir a álbum usable, offline explícito protegido,
  búsqueda de Inicio tocable, servicios «Abrir» navega, Notas con
  pantalla dedicada listar/crear.
- Descubrimiento sin credencial en primera instalación; enlace
  neststore://pair externo con confirmación y sin pisar el pin.
- Release: árbol sucio o APK sin firmar ya fallan, no avisan.

## App 1.47.0 / Servidor 1.33.1 — 2026-12-14

- Selector destino subida custom: raíz/Todas, carpetas/subcarpetas, crear carpeta, álbum preseleccionado, reintento sin bloquear.
- Recuerdos en cuadrícula de miniaturas con detalle y guardar álbum inteligente.
- Inglés ampliado app/web/notificaciones/widget/diálogos; Fiabilidad localizable en Almacenamiento, copias y fiabilidad.

## App 1.46.0 / Servidor 1.33.0 — 2026-12-13

Fase 4 completa (bloques A–E): clúster doméstico con QR/réplicas/
reparación/evacuación, cómputo distribuido, familia/permisos,
experiencia y fiabilidad/publicación **local**. Copia externa
guiada sin forzar, ensayo de restauración temporal (un nodo y
clúster), migración un nodo verificada, beta con hardware variado
y guía para no técnicos (`docs/beta.md`), firma release preparada
con keystore externo sin secretos en el repo, checksums y CI.
Licencia **Apache-2.0 recomendada, pendiente de decisión** (no
impuesta) y **sin remoto Git**: no se ha subido nada.

## App 1.37.0 / Servidor 1.26.0 — 2026-12-13

Fase 3, bloque 6: publicación **local** preparada. Monorepo limpio
(`app/ server/ services/ shared/ docs/ scripts/`) actualizado a
NestStore, sin secretos/datos/builds/keystore, con README ES/EN,
privacidad/seguridad/contribución, CI tests/build, scripts
reproducibles de build/paquete con SHA-256 e instaladores
separados (APK/AAB firmable con keystore externo; servidor
Termux/Linux idempotente con `--check`/`--dry-run`, QR y health).
Licencia propuesta Apache-2.0 **por decidir** y **sin remoto**:
no se ha subido nada ni creado cuentas. Detalle de la versión en
`server/CHANGELOG.md` y `app/README.md`.

## App 1.27.0 / Servidor 1.21.0 — 2026-12-12

Cierre de la fase 2 y empaquetado en monorepo limpio
(`app/ server/ services/ shared/ docs/ scripts/`), sin secretos,
datos ni builds versionados; licencia por decidir.

- Servidor 1.21.0 (schema v13): copia cifrada RDBK1 y programada
  opcional, multi-dispositivo, web completa LAN, personas/caras
  desactivado a propósito. Detalle en `server/CHANGELOG.md`.
- App 1.27.0 (versionCode 39): cliente del bloque C3; firma
  release con keystore externo (sin firmar si no se configura).
- Instalador idempotente Termux/Linux con `--check`/`--dry-run`,
  supervisor, healthcheck y emparejamiento QR sin secreto.
- Scripts reproducibles de build/paquete con SHA-256 y CI de
  tests/build/escaneo.

Historial anterior: `server/CHANGELOG.md` y `app/README.md`.
