# Changelog

## App 1.64.0 / Servidor 1.36.2 — 2026-12-15

- Tocar o arrastrar el scrubber cronológico también retira la
  interfaz: el chrome se oculta animado, sin snap ni hueco,
  dejando galería, carril y burbuja mes/año. Al soltar no
  reaparece de golpe; el scroll posterior lo mueve
  proporcionalmente (tipo YouTube) y arriba del todo vuelve
  visible, también animado. El recorrido del scrubber queda
  congelado mientras el dedo arrastra para que la sección no
  salte bajo el dedo, y crece al soltar.

## App 1.63.0 / Servidor 1.36.2 — 2026-12-15

- Pulsar la imagen en el detalle abre un visor a pantalla
  completa: foto entera sobre fondo negro, toque o atrás para
  cerrar, pellizco y doble toque para zoom con pan, swipe entre
  las fotos del contexto y mantener pulsado reproduce el
  movimiento en fotos en movimiento. Controles mínimos que se
  auto-ocultan.
- Detalle en English sin mezcla: tipo, dimensiones, actualizado,
  favorito, versión/historial, copia externa pendiente y fuente
  de la fecha se traducen como plantillas completas.
- Ajustes habla de PocketServer como plataforma (intro, URL del
  servidor, buscar, web, actualizaciones); NestStore queda para
  el servicio de fotos/archivos.
- El detalle reserva el alto de la franja de subida para que su
  última acción no quede bajo el overlay.

## App 1.62.0 / Servidor 1.36.2 — 2026-12-15

- Galería a sangre: miniaturas sin tarjeta ni cuadrado redondeado
  contenedor, esquinas rectas y badges/check sobre la imagen.
  Separación entre fotos reducida a un gutter fino de 3 dp en
  todas las densidades.
- El scrubber cronológico tiene carril propio de 40 dp a la
  derecha cuando es visible: pista, marcas y asa ya no invaden
  las fotos, las columnas se calculan sin ese ancho y solo el
  carril captura el toque. Sin scrubber, la galería recupera el
  ancho completo.

## App 1.61.0 / Servidor 1.36.2 — 2026-12-15

- Las zonas invisibles de drag-select llegan hasta los extremos
  de la pantalla: arriba hasta el borde superior bajo la status
  bar y abajo hasta el fondo, incluyendo el área sobre los tabs
  y la barra de selección oculta durante el arrastre.
- La aceleración se recalcula sobre la zona completa extendida:
  suave al entrar, máxima solo en el borde físico extremo, con
  parada al salir hacia el centro o soltar. Las opciones de
  selección siguen apareciendo solo al soltar.

## App 1.60.0 / Servidor 1.36.2 — 2026-12-15

- Drag-select con zonas invisibles arriba/abajo: sin overlays ni
  textos sobre las fotos. El auto-scroll acelera con la
  profundidad dentro de la zona y se detiene al salir o soltar.
- Las opciones de selección aparecen solo al soltar el dedo,
  justo sobre los tabs; durante el arrastre no tapan la galería.

## App 1.59.0 / Servidor 1.36.2 — 2026-12-15

- Chrome de NestStore tipo YouTube: traducción proporcional 1:1
  al delta exacto de scroll/inercia y estados parciales estables
  al soltar, sin snap de vuelta.
- Drag-select con zonas delimitadas arriba/abajo: mantener el
  dedo desplaza y sigue seleccionando en ambas direcciones con
  velocidad proporcional; fuera de la zona, sobre la barra de
  selección/tabs, no auto-desplaza.
- Cabecera compacta: ☰ sustituye a refrescar y abre el menú con
  Sincronización, Copias y Actualizar; fuera los botones grandes
  Sync/Backups de la galería.

## App 1.58.0 / Servidor 1.36.2 — 2026-12-15

- Scroll de selección estable y con control: sin hueco heredado
  al ocultar el chrome, scroll normal con un dedo en selección y
  auto-scroll por arrastre con curva cuadrática, rampa suave y
  tope bajo.
- Botones de selección sin truncar y fecha de sección localizada
  en English («December 2026»).

## App 1.57.0 / Servidor 1.36.2 — 2026-12-15

- Modo selección con la misma interfaz oculta que al bajar por
  las fotos: cabecera NestStore, Sync/Copias, buscador, chips,
  Explore, filtros y resúmenes fuera; galería despejada, barra
  de selección y tabs inferiores. Al salir se restaura el chrome
  previo sin saltos.
- Barra de selección compacta justo por encima de los tabs:
  Descargar, Mover, Borrar y Más opciones en ese orden. El resto
  (seleccionar visibles, favoritos, álbum, etiquetas, compartir
  y detalles) vive en Más opciones; cancelar sigue accesible.
- Descargar: un archivo baja el original por SAF; varios generan
  un ZIP en streaming al destino elegido, con nombres únicos
  seguros, progreso cancelable y SHA-256 verificado por archivo.
- Contador de selección sin mezcla en English («1 selected»).

## App 1.56.0 / Servidor 1.36.2 — 2026-12-15

- Barra inferior: el alto reserva márgenes y padding de la
  cápsula de servicios+NestStore e inset inferior; icono y
  etiqueta de Notes/NestStore ya no se recortan en vertical.
- Selección moderna por arrastre: pulsación larga y recorrer
  selecciona el rango; empezar en un elemento seleccionado lo
  deselecciona. Retroceder acorta el rango, auto-scroll suave en
  bordes, barra de selección estable y sin doble toggle al soltar.
  Funciona en Inicio, Cronología, Álbumes, Carpetas y Recientes,
  en cuadrícula/lista y con las densidades existentes.

## App 1.55.0 / Servidor 1.36.2 — 2026-12-15

- NestStore compacto: sincronización y copias dentro de su tab
  (sin tabs Sync/Backups separados), icono casa/nido en
  navegación y accesos Sync/Copias desde la cabecera de galería.
- Cápsula inferior con servicios encendidos y NestStore juntos
  tras Home; Settings fuera. Tab activo siempre entero visible,
  scroll horizontal si no caben, iconos a color sin tinte/recorte
  y Notas con icono propio página+líneas.
- Home: Servicios antes que Acciones rápidas.
- English sin mezcla en Sync (espacio liberable), Fiabilidad,
  logs visibles y web; datos de usuario y nombres intactos.

## App 1.52.0 / Servidor 1.36.0 — 2026-12-15

- App renombrada visiblemente a PocketServer (icono teléfono
  servidor); NestStore conserva casa/nido como servicio interno y
  Voz estrena icono altavoz+texto. Paquete, firma, discovery/QR
  legacy y datos intactos.
- Limpieza: notas-ejemplo, duplicados muertos, relay inexistente
  e índice legacy fuera, conservando datos y concesiones.
- Pulido: secciones que cargan solas, texto técnico fuera de la
  UI ES/EN, Notas con editar/borrar/fecha y límites explícitos.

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
