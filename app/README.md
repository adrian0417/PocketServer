# PocketServer / NestStore — cliente Android v1.46.0

## Fiabilidad/publicación bloque E (v1.46.0, versionCode 58; servidor 1.33.0)

Estado de fiabilidad muestra publicación local: sin remoto, licencia Apache-2.0 aplicada, firma con keystore externo y beta. Sin forzar copia externa.

## Experiencia bloque D (v1.45.0, versionCode 57; servidor 1.32.0)

- Nueva sección **Ajustes → Experiencia** (buscable: recuerdos,
  música, personas, documentos, nodos). Inicio → Música o
  Documentos abre directamente esta sección.
- **Recuerdos** con portada, fijar/desfijar, ocultar y
  «Mostrar ocultos» para recuperarlos; guardar como álbum
  inteligente. **Álbumes inteligentes** desde presets, renombrar,
  pausar/activar, excluir fotos, materializar a álbum normal y
  borrar solo la regla.
- **Personas** opt-in solo local, desactivado por defecto:
  activación con diálogo de consentimiento, marcado manual de
  fotos, sin reconocimiento ni plantillas, desactivar y borrado
  total en un toque. Sin detección facial automática.
- **Música real**: biblioteca por artista con carátulas
  incrustadas, buscador, playlists, cola editable
  (reproducir/subir/bajar/quitar), aleatorio/repetir, seek y
  servicio foreground `mediaPlayback` con MediaSession y
  notificación con controles (segundo plano, pantalla bloqueada,
  auriculares). Cola persistida en servidor y offline explícito
  verificado por SHA-256 en la caché privada.
- **Documentos**: biblioteca, visor de texto extraído, edición
  ligera de texto guardando versión nueva y marcadores con nota.
- **Mapa de nodos**: resumen simple, réplicas, espacio
  libre/total, salud, batería/temperatura/versión si el servidor
  los comparte con tu usuario.
- Requiere servidor 1.32.0 (`min_server_version` en el canal
  in-app). Permisos familiares respetados: sin servicio de
  música/documentos o sin acceso a un archivo, no aparece.

## Scrubber a casi toda la altura útil (v1.41.0, versionCode 53)

- Pista/asa lateral entre el chrome visible (o la cabecera pegajosa) y el borde inferior útil: al retirarse el chrome el recorrido crece hacia arriba sin desplazar la lista.
- Marcas de mes repartidas y de año; área táctil de 64 dp; burbuja sin solapar la cabecera pegajosa, y esta ya no duplica la cabecera de sección visible.
- Animaciones, salto por índice completo y FAB oculto mirando fotos intactos. Servidor 1.28.0 sin cambios.

## Scrubber completo + FAB animado (v1.40.0, versionCode 52)

- Cronología precarga `GET /api/timeline/index` (mismos filtros
  q/favorito/tipo que la timeline) al entrar y al cambiar
  búsqueda/filtros: el deslizador lateral recorre todo el rango
  hasta lo más antiguo con marcas de año, aunque esas secciones
  aún no estén cargadas (filas virtuales con placeholders).
- Burbuja mes/año animada en escala, opacidad y desplazamiento al
  tocar/arrastrar/soltar (con «cargando…» si la sección aún no
  llegó y respeto a movimiento reducido).
- El salto carga solo la página de la sección destino con su
  cursor (ventana cacheada, paginación posterior por timeline),
  conservando scroll, selección, densidad/lista y auto-hide del
  chrome. Sin índice (servidor viejo) cae a las secciones
  cargadas, como en v1.39.0.
- FAB «Subir» animado: se retira al bajar mirando fotos y durante
  el scrubbing, reaparece al subir, arriba o al asentar el chrome;
  solo alpha/translation/escala, con el padding inferior de
  siempre para no tapar la última fila.

## Experiencia + idiomas (v1.37.0, versionCode 49; servidor 1.26.0)

- Nueva pestaña **Inicio** por servicios: catálogo con estado,
  acciones rápidas y búsqueda global agrupada
  (archivos/servicios/notas/documentos/música); con servidor
  anterior o sin conexión degrada a acciones locales.
- **Español/English** completos en superficies principales:
  selector Sistema/Español/English persistente (Ajustes → Tema,
  accesibilidad y avisos), catálogo único con fallback español,
  recursos `values-es`/`values-en`, formatos locales de
  fecha/número/tamaño, plurales, notificaciones/widget/atajos/
  errores localizados y layouts para inglés largo/fuente grande
  (apilado, objetivos ≥48/56dp, TalkBack con nombre completo).
  English: see `README.en.md`.


App Kotlin nativa de subida automática y galería remota de
NestStore (servidor en un móvil antiguo reutilizado o Linux en LAN).
Paquete `es.redmidrive.app` (legacy, intacto), versionCode 49,
minSdk 29, target/compileSdk 35.

## Fiabilidad (v1.36.0, versionCode 48; servidor 1.25.0)

- Confirmar copia externa exige evidencia: la app envía tipo
  (descarga verificada/manual), SHA-256 y tamaño exactos del
  paquete y reconocimiento explícito; sin evidencia el servidor
  no confirma nada.
- Ajustes → Almacenamiento y copias → Fiabilidad: estado y
  recomendaciones, integridad muestra/completa, aplazar el
  recordatorio de la primera copia 14 días (sin forzarla), ensayo
  de restauración solo temporal, manifiesto de migración sin
  secretos y plan de expansión SD/USB en seco (no mueve datos).

## Hotfix descubrimiento (v1.33.0, versionCode 45; servidor 1.22.1)

- Causa del bloqueo tras el rebrand: el servidor 1.22.0 anunciaba
  `health.service="neststore"` y la APK instalada pre-rebrand solo
  aceptaba `redmi-drive`, así que no descubría el servidor ni podía
  autoactualizarse. El servidor 1.22.1 anuncia de forma permanente
  `service="redmi-drive"` (wire legacy) + `service_name="neststore"`.
- La app acepta cualquier nombre declarado reconocido (`service`,
  `service_name` o `legacy_service` ∈ {neststore, redmi-drive}),
  también en la respuesta broadcast UDP.
- Diagnóstico de descubrimiento detallado y persistido: servicio
  rechazado (con nombres declarados), identidad distinta, timeout
  /health, inalcanzable, HTTP y autenticación rechazada (401), cada
  uno con la URL probada y sin secretos.
- Última URL conocida: si la primera sonda agota el timeout o no
  responde, se reintenta una vez con timeout holgado (8 s) por si
  el servidor estaba despertando. Rechazos de servicio/identidad
  no se reintentan.
- Restos visibles renombrados a NestStore: archivo de actualización
  `neststore-update-v*.apk`, tema exportado `neststore-tema-*.csv`
  con cabecera `neststore-theme-tokens` (el parser sigue aceptando
  la legacy) y nombre sugerido de copia `neststore-backup-*.tar.gz`.
  Identificadores internos (paquete, WorkManager, formato de copia)
  intactos para no perder estado.

## Rebrand NestStore (v1.32.0, versionCode 44; servidor 1.22.0)

- Nombre e icono NestStore (casa/nido sobre degradado
  turquesa→violeta), mismo paquete y firma: actualización in-place
  conservando datos, emparejamiento y server_id.
- Discovery `_neststore._tcp` con alias legacy `_redmidrive._tcp`.


## Chrome overlay rehecho (v1.31.0, versionCode 43; servidor 1.21.0)

- Mecanismo nuevo, sin parches de umbrales: la lista ocupa todo el
  alto y cabecera/buscador/tabs/scaffolds/filtros son un overlay
  superior. Su único movimiento es `translationY` ligado al delta
  de scroll acumulado (bajar despeja, subir recupera, arriba del
  todo siempre visible), con estado único
  Visible/Ocultando/Oculto/Mostrando e histéresis al parar. Nunca
  se anima la altura ni se toca el layout, así las fotos no se
  desplazan bajo el dedo.
- Pulsación larga: la celda prohíbe el intercepto del padre y
  `GalleryListView` no intercepta ese toque; no hay scroll
  accidental hasta soltar y el chrome se congela tal cual estaba.
  La selección no fuerza los filtros: la barra de selección es
  overlay inferior estable sobre la navegación. Papelera y
  reintento también son overlays; la franja de subida flota abajo
  y se retira con la misma fracción oculta, sin cambiar alturas.
- Traza local opcional de gestos sin datos personales
  (`debug.redmidrive.gesture_trace=1` para logcat). Ajustes v1.30
  sin tocar. Pinza/densidades/FAB/insets intactos.
- Tests Android: 284 OK (secuencia de gestos, settle interrumpido,
  rotación, selección con filtros ocultos y traza).

## Corrección gesto/selección y Ajustes scaffold (v1.30.0, versionCode 42; servidor 1.21.0)

- Bug corregido: dejar pulsada una foto entraba en selección, pero
  el auto-hide del chrome (v1.29.0) no lo sabía; al mover el dedo
  hacia abajo sin soltar había scroll accidental, el chrome se
  retiraba animando su altura bajo el dedo y la barra de selección
  se bugeaba. Ahora una guarda de gesto pura
  (`GalleryGestureGuard`) cancela el scroll y el auto-hide de ese
  mismo toque hasta soltar, la selección activa bloquea el
  auto-hide (chrome y barra estables), el delta de scroll se
  estima con la altura real de fila (antes se fabricaban 48 dp por
  fila cruzada) y ocultar exige scroll deliberado (distancia +
  velocidad o distancia larga). Pinza/densidades intactas.
- Ajustes reorganizados en ocho scaffolds plegables con resumen de
  estado y buscador ligero: Conexión y servidor; Sincronización y
  subida; Galería y apariencia; Análisis local; Seguridad y
  dispositivos; Servicios; Almacenamiento y copias (zona de riesgo
  separada al final); Avanzado y diagnóstico. Una única superficie
  de scroll, estado plegado persistente exacto, chevron fijo y sin
  duplicar ni perder controles (C2/C3/filtros van a su sección).
- Tests Android: 283 OK (17 nuevos de gesto/selección/auto-hide y
  navegación/persistencia/layout de Ajustes).

## Bloque C2 (v1.26.0, versionCode 38; servidor 1.20.0)

- **Ajustes → Lugares (opt-in)**: apagado por defecto; al activarlo
  el Redmi extrae el GPS EXIF de las fotos ya subidas y guarda solo
  la zona redondeada (~111 m), clusters sin tiles online, sin
  permiso nuevo en este teléfono. No viaja en compartidos ni en
  copias; desactivar borra todas las ubicaciones.
- **Editor no destructivo** (detalle de imagen): recorte, rotación
  90°, brillo/contraste/saturación, antes/después y receta JSON;
  guarda como nueva versión o copia, original intacto.
- **Sincronización selectiva**: fijar carpetas/álbumes offline con
  cuota (250 MB–5 GB) y solo Wi-Fi, estado y excluidos por cuota;
  solo descarga sobre la caché verificada por SHA-256.
- **Invitados en tu Wi-Fi**: token temporal para una carpeta/álbum
  con ver/subir/editar, caducidad 7 días y revocación; sin router.
- **Importar tema CSV** con preview, validación de contraste AA y
  fallback seguro; restaurar de fábrica. **Accesibilidad**:
  contraste reforzado, objetivos ≥48 dp (56 con fuente grande),
  TalkBack en acciones nuevas. **Widget** de estado local, atajos
  dinámicos y **notificaciones inteligentes** solo accionables
  (umbrales + anti-spam, sin nube).

## Análisis local opt-in (v1.25.0, versionCode 37; servidor 1.19.0)

- **Ajustes → Análisis local (opt-in)**: apagado por defecto, un
  interruptor por tipo —similares (dHash perceptual), OCR de texto
  en imágenes y etiquetas de objetos/escenas— más «solo Wi-Fi» y
  «solo cargando» activados por defecto. «Analizar ahora» encola un
  WorkManager único con esas restricciones, progreso persistido en
  Ajustes, cancelación entre archivos y pase periódico de 12 h
  mientras siga opt-in. ML Kit on-device con modelo empaquetado
  (OCR latino + etiquetado): sin nube, sin descarga de modelos; el
  resultado pequeño viaja solo al Redmi por LAN y se indexa allí
  (FTS5) para buscar por texto/etiqueta con snippet en resultados.
- **Galería → Limpieza → Similares**: grupos de ráfagas/casi-
  duplicados con umbral conservador (≤6/64), exactos aparte y
  contados; reutiliza la comparación visual de v1.23.0 en modo
  similar (contenidos distintos, keeper recomendado por
  resolución) y papelera lógica `trash_similar` con confirmación
  conservando el keeper. Botón para calcular hashes en el Redmi
  desde miniaturas si tiene Pillow.
- **Detalle → Análisis local**: texto OCR completo y etiquetas
  automáticas sugeridas con confianza, aceptables/rechazables
  (una rechazada no resucita); separadas de las etiquetas manuales.
- **Diagnóstico = panel de salud**: p95 por ruta, throughput,
  errores, espacio/cuota, tamaño BD/WAL, batería del Redmi si el
  sistema la expone (si no, se dice) y progreso de análisis.
- Lógica pura en `analysis/Analysis.kt`, worker en
  `analysis/AnalysisWorker.kt`, tests `AnalysisTest`. El build
  manual fusiona assets (modelos ML Kit) y librerías nativas de
  los AAR; el APK crece por los modelos on-device (medido en la
  nota de versión).

## Plataforma y servicios (v1.24.0, versionCode 36; servidor 1.18.0)

- **Ajustes → Plataforma y servicios**: perfil low/medium/high del
  servidor según su hardware, presupuestos orientativos RAM/batería,
  cuota configurada vs recomendada y catálogo de servicios ligeros
  sin root (Drive residente + ejemplo Notas bajo demanda), con
  arranque/parada del ejemplo. Lee `/api/v1/platform` y
  `/api/v1/services`; contra servidores anteriores muestra el aviso
  sin romper el resto de Ajustes.
- Lógica pura en `settings/PlatformServices.kt` (parseo/formato,
  sin secretos) y tests `PlatformServicesTest`.

## Comparación visual de duplicados (v1.23.0, versionCode 35; servidor 1.17.0 sin cambios)

- **Limpieza → grupo duplicado → «Comparar copias»**: miniaturas en la
  tarjeta y comparación a pantalla completa con preview grande de
  cada copia: lado a lado en ancho/horizontal (≥600 dp), apilada en
  vertical/estrecho/fuente grande y carrusel con referencia elegida
  primero si hay >2 copias. Solo duplicados exactos por SHA-256;
  no hay similitud visual/perceptual.
- Cada tarjeta: badges Conservar/A papelera/Recomendada/Referencia/
  Favorito, nombre, carpeta, álbumes, favorito, fecha original (o
  «no consta») y de subida, dimensiones/duración, tamaño, SHA-256
  abreviado y origen. Los álbumes se cargan del detalle de cada
  copia al abrir (sin cambio de servidor); hasta que llegan, la
  acción a papelera queda deshabilitada.
- **Recomendación explicada**: favorito > álbumes > carpeta
  principal (no Download/WhatsApp/…) > fecha original > más
  antigua, con los motivos de la recomendada. Adrian conserva una
  o varias copias; nunca se puede desmarcar la última conservada.
- **«Mover repetidas a papelera»** solo tras comparar y con
  confirmación exacta (nº, nombres con carpeta, tamaño lógico y
  qué se conserva): papelera lógica recuperable vía
  `trash_duplicates`, nunca purga ni automático. Se explica que el
  espacio físico liberable es 0 ahora y seguirá siendo 0 al purgar
  la papelera mientras quede una copia viva (mismo objeto SHA-256).
  Ya no hay envío directo a papelera desde la tarjeta del grupo.
- Lógica pura reutilizable en `cleanup/DuplicateCompare.kt`
  (recomendación/selección/layout/confirmación/metadatos) y UI en
  `cleanup/DuplicateCompareUi.kt` con tokens Aurora en todas las
  paletas claro/oscuro; tests `DuplicateCompareTest`.

## Selección/álbum y pipeline continuo (v1.22.0, versionCode 34; servidor 1.17.0)

- **Barra de selección 2 filas compactas**: contador 1 línea con peso +
  Cancelar compacto; scroll horizontal de acciones 1 línea minWidth 0
  (Seleccionar visibles/Favorito/Mover/Añadir a álbum/Etiquetar/Papelera).
  Cabeceras Carpetas/Álbumes con botón wrap (antes MATCH_PARENT
  comprimía el título/contador a 0 dp en 320 dp/fuente grande).
- **Seleccionar visibles por vista**: Inicio usa recientes+destacados
  deduplicados sin papelera (antes el adaptador vacío no seleccionaba
  nada); checks inmediatos notificando la lista compuesta.
- **Subir a este álbum** (solo cliente): botón en cabecera/álbum vacío,
  crear álbum lo abre, FAB contextual, selector carpeta física + álbum
  lógico. Cola manual StateDb v6 con identidad uri+carpeta+álbum+versión;
  tras upload/dedup y antes de DONE se añade al álbum (idempotente;
  404 = DONE con aviso, resto ERROR reintentable, sin fileId reintenta).
  «Añadir a álbum» queda para archivos ya en el Drive.
- **Cola histórica continua**: tandas encadenadas en el mismo Worker con
  presupuesto tiempo/bytes; sin fallos nunca backoff (continuación
  inmediata no expedita), retry solo con fallos. 2 archivos en paralelo
  (hash solapa red), chunk adaptativo 4→8 MiB, OkHttp compartido
  keep-alive + TCP_NODELAY, progreso MB/s/ETA agregado y diagnóstico de
  cuello medido en Ajustes → Diagnóstico y último resumen.

## Más Drive 3B (v1.20.0, versionCode 32; servidor 1.15.0)

- Caché offline opt-in de favoritos/recientes: límite
  100/250/500 MB o 1/2 GB, solo Wi-Fi, miniaturas/previews y
  originales ≤25 MiB, eviction LRU, verificación SHA-256, vista
  «Sin conexión» sin servidor y vaciado que no borra originales.
  No es copia de seguridad.
- Vista «Limpieza»: duplicados mismo SHA, archivos grandes y
  papelera antigua, previsualización exacta y solo papelera
  lógica/restaurar; nunca purga automática.
- Versiones: manual mismo nombre/carpeta o «Subir nueva versión»;
  la automática no crea versiones. Historial, descarga y restaurar
  sin perder la actual.
- Etiquetas/comentarios en archivo y álbum, filtro por etiqueta y
  etiquetado en selección múltiple.

## Más Drive (v1.19.0, versionCode 31; servidor 1.14.0)

- **Inicio** al abrir Galería: estado/subida, recientes, destacados,
  álbumes y carpetas recientes y compartidos activos; chips
  Inicio/Recientes/Cronología/Álbumes/Carpetas/Destacados/
  Compartidos/Actividad/Papelera sin tocar la navegación inferior.
- **Búsqueda avanzada** (botón Filtros): tipo, favoritos, carpeta,
  álbum, fecha original/subida y tamaño, con limpiar; buscar desde
  Inicio lleva a Recientes con los filtros aplicados.
- **Lista/cuadrícula y orden** nombre/fecha original/subida/tamaño
  asc/desc, persistentes; el álbum conserva su orden guardado y la
  selección múltiple sigue intacta en la lista virtualizada.
- **Actividad** paginada con categorías y **Compartidos** con estado
  y revocación (el enlace/QR solo se ve al crearlo).
- **Detalles ricos**: dimensiones, duración/códec si hay metadatos,
  SHA-256 abreviado y copiable, origen/carpeta, fechas y fuente,
  álbumes y ubicación EXIF solo opt-in explícito.

## Álbumes tematizados (v1.18.0, versionCode 30; servidor 1.13.0)

- **Crear/editar álbum** (lista, menú de tarjeta y cabecera): nombre,
  plantilla **Viaje/Familia/Trabajo/Minimal** (al crear sugiere acento
  y orden), descripción multilínea, **acento** con muestras Aurora
  claro/oscuro (Predeterminada/Océano/Bosque/Atardecer, sin color
  libre), **portada** automática o elegida entre los archivos del
  álbum (al crear es automática; se elige al editar) y **orden**
  cronológico/más reciente/nombre/manual (manual con subir/bajar
  sobre los archivos cargados; el resto conserva su orden).
- **Tarjetas y cabecera tematizadas** sin cambiar toda la app: franja
  y contenedor del acento en el modo/paleta actual, portada según
  plantilla (Viaje/Familia alta, Trabajo compacta, Minimal neutra),
  descripción y «plantilla · acento · orden». Estado vacío con guía
  para añadir archivos. Nombre/manual se muestran en orden guardado
  sin secciones de mes; cronológico/inverso agrupan por mes.
- Responsive (opciones apiladas en ancho estrecho/fuente grande),
  temas claro/oscuro y paletas, objetivos ≥48 dp y descripciones
  accesibles con estado. Selección múltiple, timeline, carpetas y
  compartir temporal (ZIP en el orden del álbum) sin cambios.
- El tema sobrevive a la recreación por cambio de apariencia
  (snapshot con plantilla/acento/portada/orden) y viaja en backups
  del servidor sin enlaces ni dispositivos.

## Compartir temporal en la Wi-Fi (v1.17.0, versionCode 29; servidor 1.12.0)

- **Desde dónde**: detalle de archivo («Compartir temporal (Wi-Fi)»),
  menú/cabecera de carpeta y menú/cabecera de álbum. Diálogo Aurora
  responsive con caducidad (15 min / 1 h / 24 h) y límite de
  descargas (sin límite / 1 / 3 / 5 / 10), y aviso de que cualquiera
  con el enlace en la LAN puede descargar hasta que caduque o se
  revoque, sin abrir puertos del router.
- **Enlace + QR**: al crear se muestra la URL copiable, botones
  Copiar/Compartir…/Revocar ahora y un QR generado localmente sin
  dependencias (`QrCode.kt`: modo byte, corrección M, versiones
  1–10, máscara por penalización; matriz verificada decodificando
  con zxing-cpp en desarrollo y fijada en `SharingTest`).
- **Solo LAN**: la URL se construye sobre la dirección descubierta y
  verificada del cliente emparejado; si no es IP privada de la Wi-Fi
  (Tailscale/CGNAT, pública, loopback o https) no se crea ni el
  enlace en el servidor. El token solo llega en la respuesta de
  creación y no se guarda en el teléfono.
- **Ajustes → Compartidos temporales**: lista con estado
  (activo/caducado/revocado/descargas agotadas/objetivo borrado),
  caducidad y descargas, y revocación inmediata de los activos.
- Carpeta/álbum se descargan como ZIP en streaming del servidor
  (límites 1000 archivos/2 GiB); un servidor anterior a 1.12.0 se
  informa sin degradar a otro mecanismo.

## Aurora Material con tokens CSV y paletas (v1.16.0, versionCode 28)

- **Fuente única**: `app/src/main/assets/theme-tokens.csv` (versión 1,
  columnas `token,style,palette,mode,value`). Define colores semánticos,
  radios, espaciado, tipografía y elevación del estilo **aurora** para
  las paletas **default/oceano/bosque/atardecer** en **light/dark**
  (comodín `*` permitido; precedencia exacta > paleta > modo > `*`).
- **Parser validador** (`ThemeTokens.kt`, puro y reutilizable para una
  futura importación): tokens conocidos, hex `#RRGGBB`/`#AARRGGBB`,
  rangos dp/sp seguros (toque ≥40 dp en CSV, 48 en Aurora), contraste
  WCAG AA 4.5:1 en 13 pares texto/fondo (el velo sobre foto se evalúa
  en el peor caso). Fila inválida = rechazada con diagnóstico
  (línea+motivo, visible en Ajustes) y fallback integrado; paleta que
  no supera AA se descarta entera a la predeterminada. Nunca lanza.
- **UI por tokens**: `UiKit.theme()` resuelve paleta guardada + modo;
  tarjetas radio 20 dp, controles 14 dp, navegación en píldora, chips y
  badges/favorito/reproductor sin colores literales. El estilo nativo
  por paleta (`values[-night]/themes.xml`, espejo del CSV) envuelve el
  contexto en `attachBaseContext`, así diálogos/switches/inputs del
  sistema siguen la paleta en claro y oscuro.
- **Ajustes → Apariencia**: Estilo (Aurora Material), Paleta
  (Predeterminada/Océano/Bosque/Atardecer con muestras claro/oscuro) y
  Modo (Sistema/Claro/Oscuro). Persistente con `commit()`, cambio
  inmediato con la recreación controlada existente: conserva pestaña,
  scroll, selección, filtros y subidas WorkManager.
- **Exportar tema CSV**: comparte el CSV efectivo de la paleta actual
  (mismo formato versionado, reimportable cuando exista importación;
  sin secretos). Todavía no se importa CSV arbitrario.
- Servidor sin cambios (1.11.0). Build manual incluye assets con
  `aapt2 link -A app/src/main/assets`.

## Liberar espacio en el realme con seguridad (v1.15.0, versionCode 27)

- **UI**: Sincronización → «Liberar espacio en este teléfono». Escaneo
  **manual** con progreso y cancelación; nunca automático ni silencioso.
- **Contrato servidor**: `GET /api/files/live-hashes?cursor=&limit=`
  (autenticado, solo vivos) →
  `{items:[{sha256,size,favorite,taken_at,backup_confirmed,
  object_verified}], next_cursor}`. Se pagina por cursor (200/página)
  tras el descubrimiento/identidad ya existentes. Un 404 (servidor sin
  la ruta) se informa y no se ofrece ningún borrado: sin
  `object_verified` no hay borrado seguro. Sin fallback a paginar el
  listado.
- **Candidato**: solo si el SHA-256 exacto local aparece vivo en el
  Redmi, con el mismo tamaño y `object_verified=true`. El escaneo
  respeta permisos y filtros de subida actuales (carpetas/formatos/
  categorías) sin cambiar ajustes ni activar histórico; sin corte de
  fecha. El hash se reutiliza de la caché local
  (tipo+id+tamaño+mtime: registro `media_state` o tabla `hash_cache`
  nueva en StateDb v4) o se calcula en streaming solo si el tamaño
  puede coincidir con un objeto verificado.
- **Previsualización exacta**: nº/tamaño, desglose por carpeta, tipo y
  tramo de fecha, favoritos/recientes y con/sin copia externa.
  Toggles «Conservar favoritos» y «Conservar últimos 30 días» ON por
  defecto; desactivarlos no selecciona nada (hay que marcar grupo o
  archivo) y reactivarlos excluye lo protegido. Selección por carpeta
  o por archivo (diálogo con los 200 mayores del grupo), responsive y
  claro/oscuro con los tokens UiKit.
- **Aviso**: verificado en el Redmi ≠ backup externo. Si la selección
  incluye archivos sin copia externa confirmada, la previsualización
  y la confirmación dicen cuántos/cuánto y que quedará una sola copia,
  la del Redmi.
- **Revalidación previa**: antes de pedir nada a Android se releen los
  hashes vivos, se reescanea MediaStore y se recalcula el SHA-256 de
  cada seleccionado (la caché no decide). Lo cambiado/ausente/no vivo/
  no verificado/ahora protegido sale con su motivo y el resumen se
  recalcula y se vuelve a confirmar. Confirmación reforzada con
  resumen exacto + acuse de recibo; el borrado definitivo exige además
  escribir `BORRAR`.
- **Borrado solo con diálogo del sistema**: `MediaStore
  .createTrashRequest` (API 30+, método por defecto) o
  `createDeleteRequest` (API 30+, si Adrian lo elige o la papelera no
  se puede crear; nunca degradación silenciosa). En Android 10
  (API 29) solo escaneo/previsualización.
- **Resultado verificado**: tras el diálogo (OK, cancelación o fallo
  parcial) se comprueba la existencia archivo a archivo (fila ausente
  o `IS_TRASHED` = fuera; error = desconocido, nunca «liberado» por
  sospecha). La petición lanzada se persiste sin secretos para poder
  comprobarla aunque el proceso muera con el diálogo abierto. Lo
  liberado queda DONE con `freed_at_ms`: si se restaura de la papelera
  del sistema con el mismo id/tamaño/mtime, la sincronización no lo
  resube (y el servidor deduplicaría por SHA-256 en todo caso).
- **Informe**: liberados/siguen/desconocidos con tamaño estimado y
  aviso de que la papelera del sistema puede no liberar el espacio
  hasta vaciarla o que expire (~30 días).
- **Tests**: `FreeSpaceTest` (candidatos, protecciones, selección por
  grupo, desglose, revalidación, resultado parcial, confirmación,
  pendiente persistida), incluido en el build manual.

## Apariencia Sistema/Claro/Oscuro (v1.14.0, versionCode 26)

- **Ajustes → Apariencia → Tema**: Sistema (defecto, como hasta ahora),
  Claro u Oscuro forzados aunque Android diga lo contrario. Persistente
  con `commit()`; sin clave guardada se sigue el sistema.
- **Aplicación completa**: `MainActivity.attachBaseContext()` fuerza
  `Configuration.uiMode` antes de crear vistas, así tokens `UiKit`, tema
  nativo de diálogos/switches/inputs, barras del sistema, navegación,
  franja de progreso, galería/detalle, reproductor/PDF, sincronización,
  copias y filtros nacen con el tema elegido.
- **Cambio inmediato** con recreación controlada: se conservan pestaña,
  scroll, vista/búsqueda/selección/scroll de galería e interruptores sin
  guardar. No se reinician subidas WorkManager ni se alteran reglas.
- **Contraste**: nuevo token `primaryText` (en oscuro el azul de relleno
  como texto daba ~3:1; ahora 8.5:1) y tests AA ampliados.

## Reconciliación de fechas originales (v1.13.1, versionCode 25)

- **Sin resubir**: la app aporta al servidor la fecha local emparejada
  por SHA-256 (`POST /api/files/taken-at/reconcile`, lotes de 200,
  `{matched,updated,skipped,unknown}`); no sube archivos ni activa el
  histórico ni toca los filtros de subida.
- **Fuentes sin mezclar**: `MediaCatalog` etiqueta cada fecha como
  `mediastore` (DATE_TAKEN fiable) o `date_modified` (fallback
  DATE_MODIFIED). Audio/archivos solo entran con DATE_TAKEN fiable;
  su DATE_MODIFIED no se disfraza de captura.
- **Orden sin hash indiscriminado**: primero los DONE sin cambios con
  SHA guardado en `StateDb`, después SHA ya conocidos de otros
  registros, y solo en la pasada completa manual se calcula el SHA-256
  del resto detectado (reutilizando el hash de `ResumableUploader`,
  con progreso y cancelación por bloque). Los duplicados por SHA se
  quedan con la mejor fecha (MediaStore > modificación, luego la más
  antigua).
- **UI**: Sincronización → «Recuperar fechas originales» con progreso,
  botón de cancelar y resumen (actualizados / ya correctos / no
  encontrados). Tras actualizar la app corre una pasada ligera
  automática una vez por versionCode al conectar, solo con DONE+SHA y
  sin bloquear; si falla se reintenta en el próximo arranque.
- **Detalle**: línea «Fuente de la fecha» en español
  (EXIF/MediaStore/vídeo/PDF/nombre/modificación local/subida).


## Borrado masivo y chips sin fade (v1.10.0)

- **Chips de galería**: eliminado el *fading edge* de Android, que
  dibujaba un rectángulo semitransparente sobre el chip del borde
  (tapaba texto/borde de «Actualizar» en claro y oscuro). Sin fade ni
  edge-glow; el aviso de «hay más filtros» es un indicador `›` en una
  columna reservada **fuera** del área desplazable (visible solo si
  queda contenido a la derecha, invisible al final sin saltos de
  layout, ausente si todo cabe en cualquier tamaño) y pulsable para
  desplazar. El último chip conserva aire tras él al llegar al final.
- **Borrar todo** (zona de riesgo en Galería y en Ajustes): envía todo
  el Drive a la papelera. Borrado **lógico y recuperable**, con
  recuento previo (nº de archivos/tamaño si el servidor lo declara),
  doble confirmación y aviso de que no afecta a los originales del
  teléfono ni a copias externas confirmadas; las carpetas se conservan
  y el alcance es todo el Drive, no la búsqueda/carpeta actual.
- **Papelera** (Galería → Papelera y Ajustes → Zona de riesgo):
  **Restaurar todo** y **Vaciar papelera** permanente, separados, con
  recuento/tamaño/antigüedad del más antiguo si hay datos. Vaciar pide
  confirmación reforzada (escribir `VACIAR`) y solo afecta a la
  papelera. **Sin auto-purga** ni ajuste de purga automática.
- Estados de carga (recuento cancelable, ejecución no cancelable),
  botones deshabilitados durante la operación, error accionable y
  refresco de galería/papelera/stats/recuento al terminar (también
  tras error). Controlador único `BulkActionsController` compartido
  por ambas pantallas; un solo flujo bulk en todo el proceso.
- **Contrato servidor 1.8.0** (rutas literales `bulk` antes que
  `{id}`, auth Bearer de dispositivo, scope drive, atómico e
  idempotente — sin afectados, 200 con `affected_files:0`; sin
  auto-purga, retención manual):
  - `GET /api/trash` → `{trashed_files, logical_bytes,
    trash_only_physical_bytes, oldest_deleted_at, newest_deleted_at,
    oldest_age_seconds, generated_at,
    retention:{auto_purge:false, mode:"manual"}}` (papelera).
  - `GET /api/stats` → vivos en `{files, logical_bytes}` y papelera
    en `{trashed_files, trashed_logical_bytes,
    trashed_only_physical_bytes, trashed_oldest_deleted_at,
    trashed_newest_deleted_at, trash_auto_purge:false}`. El recuento
    del diálogo combina `/api/trash` + `/api/stats`.
  - `POST /api/files/bulk/trash|restore|purge` con
    `{"confirm":true}`; cualquier scope/filtro → 400. Respuesta:
    `{action, affected_files, logical_bytes, live_files,
    live_logical_bytes, trashed_files, trashed_logical_bytes, …}`
    (purga añade `physical_bytes_freed`/`total_bytes_freed`).
  - Si `/api/trash` responde 404 (servidor anterior a 1.8.0), el
    recuento del diálogo se calcula paginando el listado existente
    (solo lectura, 200/página, tope 10 000). Si una mutación bulk
    responde 404 se informa de que el servidor aún no lo soporta y
    **no** se degrada a un bucle de borrados individuales.

## Fiabilidad: redescubrimiento y subida en segundo plano (v1.9.0)

- **Diagnóstico de descubrimiento** en Sincronización → Fiabilidad: hora,
  método que encontró el Redmi, URL, duración total y, por método
  (última URL/mDNS/broadcast/escaneo), candidatos, fallos, duración y
  resultado. Sin frase ni token. El descubrimiento está serializado en
  todo el proceso; broadcast ya no espera el timeout completo tras la
  primera respuesta válida.
- **Prueba de redescubrimiento** (Sincronización y Ajustes): ignora
  temporalmente la última URL sin borrarla, busca el mismo `server_id`
  fijado por mDNS → broadcast → escaneo y solo actualiza la URL si la
  identidad y la credencial verifican. Si falla, restaura la URL
  anterior y muestra qué métodos fallaron. La credencial solo viaja
  tras `/health` con identidad correcta.
- **Foto nueva en segundo plano**: watcher WorkManager con content URI
  trigger de MediaStore (fotos; vídeos solo si están activados) que
  encola una sincronización expedita con debounce de 20 s y
  restricciones de red no medida + batería no baja. Si Android agota
  la cuota expedita, degrada a trabajo normal. El periódico de 6 h
  sigue como red de seguridad y un receiver rearma todo tras
  reinicio/actualización. No se sube histórico ni se activan vídeos.
- **Diagnóstico de sincronización**: última automática vs manual con
  origen del trigger, último cambio MediaStore detectado, estado y
  próximo intento aproximado de WorkManager, restricciones que
  bloquean ahora (Wi-Fi/batería/permiso/emparejamiento/optimización) y
  botón a ajustes de batería para realme UI.

Prueba real guiada: 1) Sincronización → «Prueba de
redescubrimiento» en la Wi-Fi de casa; debe encontrar el mismo Redmi
sin usar la última URL. 2) Cierra la app, haz una foto en Wi-Fi,
espera unos minutos y mira Sincronización → Fiabilidad/Galería. Lo
esperable es minutos, no segundos garantizados: Android/realme UI
pueden agrupar o retrasar el trigger, sobre todo con batería baja,
ahorro activado o app restringida.

## Seguridad: dispositivos emparejados (v1.8.0, servidor 1.7.0)

La frase maestra ya no vive en el teléfono. Al abrir/sincronizar/galería,
tras descubrir el Redmi con identidad fijada y verificar la maestra, la app
empareja este dispositivo automáticamente (`POST /api/devices/pair`, nombre
derivado de fabricante/modelo, editable en Ajustes → Seguridad), guarda el
token cifrado con Android Keystore (junto a device_id/nombre/verificado),
lo verifica contra `/api/devices/me` y solo entonces borra la maestra
guardada. Si la red falla a mitad, quedan maestra y token pendiente para
verificar sin duplicar; si el token recibe 401 se descarta. La credencial
normal de galería/sync/copias/actualización/media es el token verificado
(o la maestra en transición, p. ej. servidor viejo). Si el token es
revocado remotamente y no hay maestra, el estado es «dispositivo
revocado/no emparejado» y se re-empareja desde Ajustes. Listar/revocar
otros dispositivos pide la maestra en un diálogo y no la guarda; revocar
este dispositivo usa su propio token con confirmación.

## Rediseño UX/UI (v1.7.0)

Sistema visual propio en `UiKit` (tokens de color/espaciado/tipografía/
radios, componentes programáticos, sin dependencias nuevas): modo claro y
oscuro según el sistema, contraste AA verificado por tests, objetivos
táctiles ≥48 dp, iconos vectoriales propios y safe-area intacta.
Navegación inferior con icono+etiqueta y píldora de selección; galería con
buscador, chips de filtro, breadcrumb, celdas-tarjeta con distintivo de
tipo, estados con reintento, tirar para actualizar y botón flotante de
subida; detalle con metadatos en tarjeta y acciones agrupadas (destructivas
separadas); sincronización/copias/ajustes en tarjetas y secciones, con
pasos 1-2-3 y barra de umbral en Copias. Errores técnicos traducidos a
mensajes accionables (`UiLogic.friendlyError`); el detalle crudo queda en
el registro de fallos. Sin cambios de funcionalidad, datos ni servidor.

## Descubrimiento automático LAN (sin Tailscale en el realme)

La app no necesita que Adrian escriba la IP del Redmi ni instale Tailscale
en su teléfono principal. Al abrirse y antes de cada sincronización busca el
servidor en este orden:

1. Última URL conocida o URL manual de respaldo.
2. mDNS/NSD `_redmidrive._tcp` anunciado por el servidor Python (solo
   biblioteca estándar) en la Wi-Fi doméstica.
3. Broadcast UDP LAN al puerto 45847.
4. Escaneo de la /24 local como último recurso.

Para cada candidato, la app pide primero `GET /health` **sin** la frase de
paso, comprueba `service=redmi-drive` y, si ya hay un `server_id` fijado, que
coincida. Solo después llama a `/api/stats` con la frase. Tras el primer
éxito fija el `server_id` persistente del servidor y guarda la URL como
última conocida. Si aparece otro servidor con identidad distinta, no se le
envía la frase.

Fuera de casa no se encuentra el Redmi: las fotos quedan pendientes y se
suben al volver a la Wi-Fi doméstica. No hay que abrir puertos en el router.
HTTP plano solo se acepta hacia la LAN privada o nombres `.local`; las IPs
públicas y CGNAT/Tailscale se rechazan en el cliente.


## Galería remota (v1.2.0, sobre CRUD servidor 1.2.0)

Navegación **Galería / Sincronización / Copias / Ajustes**, con safe-area aplicado al
contenedor exterior (ninguna pantalla queda bajo la barra de estado o la
cámara, tampoco al hacer scroll).

- Grid de miniaturas autenticadas con `Authorization: Bearer …` (nunca token
  en URL), paginación por cursor al hacer scroll, actualizar, búsqueda,
  filtro de favoritos, carpetas y papelera; estados de carga/vacío/error.
- Caché de imágenes LRU en memoria + disco con límite de 32 MB, reciclaje de
  vistas y descarte de respuestas tardías al reciclar.
- Detalle con preview y metadatos: favorito, renombrar, mover a carpeta,
  compartir original (descarga a caché + FileProvider), papelera, restaurar
  y purga con confirmación. Carpetas: listar/crear/renombrar/borrar vacía.
- Arquitectura por capas reutilizables: modelos/DTO y filtro puro
  (`DriveModels`), cliente único (`DriveClient`), `GalleryRepository`
  (descubrimiento + identidad fijada + redescubrimiento ante fallo de red en
  lecturas), `ImageLoader`, `GalleryAdapter`, `GalleryScreen` y `UiKit`.
  Sin dependencias nuevas (GridView con reciclaje en vez de RecyclerView).

## Archivos de cualquier tipo y vídeos (v1.5.0)

- **Sincronización → «Subir archivo…»**: primero carpeta destino (raíz o
  carpeta existente del Redmi; si no responde, raíz y la cola espera) y
  después selector SAF `ACTION_OPEN_DOCUMENT` múltiple con cualquier MIME.
  Permiso URI persistente cuando el proveedor lo concede. Los archivos
  quedan en cola persistente SQLite (`manual_queue`, sobrevive a reinicios)
  con estado/progreso/error visibles en Sincronización y botón para quitar
  fallidos; se suben antes que MediaStore, máximo 20 por ejecución, solo
  Wi-Fi/batería no baja vía el mismo WorkManager. El original nunca se borra.
- **Vídeos automáticos opcionales**: interruptor en Ajustes, desactivado
  por defecto. Solo vídeos nuevos desde la activación (corte al activar;
  nunca el histórico), permiso granular `READ_MEDIA_VIDEO`, máximo 10 por
  ejecución. Estado local v2 con clave (tipo, media_id): fotos y vídeos no
  colisionan y la migración conserva el estado de fotos.
- **Motor común** `ResumableUploader`: MediaStore y SAF comparten SHA-256
  en streaming (tamaño real si el proveedor no lo declara), deduplicación,
  fragmentos de 4 MiB con stream secuencial (sin reabrir/saltar por
  fragmento en vídeos grandes), reanudación por offset del servidor y
  complete idempotente.
- **Galería**: no-imágenes con placeholder por tipo/extensión y tamaño
  (`FileType`: Vídeo MP4, PDF, Comprimido ZIP…); detalle con metadatos y
  las mismas acciones CRUD, más **«Guardar copia…»** (SAF CreateDocument,
  verificación tamaño+SHA-256, descarte si no coincide) y, para no-imágenes,
  **«Abrir con app externa»** (descarga verificada a caché + ACTION_VIEW).
  Compartir original también verifica el hash. (Desde v1.6.0 hay
  reproductor/visor internos y miniaturas de vídeo/PDF: ver arriba.)

## Multimedia: miniaturas, reproductor y visor PDF (v1.6.0)

- **Miniaturas generadas en el realme** durante la subida (manual SAF y
  automática MediaStore, también al detectar duplicado): vídeo con
  `MediaMetadataRetriever` (frame al 10 % de la duración acotado a
  1–30 s, fallbacks 1 s/primer frame/`loadThumbnail`, rotación de
  metadatos) y PDF con `PdfRenderer` (primera página). Salida JPEG
  calidad ~80: thumbnail ≤512 px/512 KiB y preview ≤1280 px/2 MiB, con
  reintento a menor calidad/tamaño si excede. Se suben con
  `PUT /api/files/{id}/derivatives/thumbnail|preview` (+ cabecera
  `X-Derivative-Sha256`) solo si faltan en el servidor; es best-effort:
  un fallo se registra y avisa, nunca marca la subida como fallida.
- **Backfill**: en el detalle de un vídeo/PDF sin miniatura, botón
  «Generar miniatura»: descarga el original a caché verificada
  (tamaño+SHA-256) solo si pesa ≤50 MiB, genera/sube derivados y borra
  la caché. Si pesa más, avisa de que se generará al resubir el archivo
  desde el teléfono (dedup, sin resubir el original). La galería usa la
  miniatura si `has_thumbnail` (también no-imagen) y el detalle la
  preview si `has_preview`; si no, placeholder por tipo.
- **Reproductor interno** («Reproducir» en vídeo/audio): streaming
  Range autenticado con `VideoView`/`MediaPlayer` de la plataforma, sin
  dependencia nueva (frente a Media3: menos peso/capas; a cambio, solo
  códecs/contenedores que Android soporta — algunos MKV/AVI/AC3 darán
  error claro y queda abrir externo/guardar copia). La frase viaja solo
  en la cabecera `Authorization`, nunca en la URL. Play/pausa, seek con
  barra y ±10 s, progreso/tiempo, pantalla completa (landscape +
  inmersivo, posición conservada al rotar), pausa al salir y liberación
  de recursos al cerrar.
- **Visor PDF interno** («Ver PDF»): descarga a caché verificada
  (tamaño+SHA-256) con límite 100 MiB, reutilizable por fileId+sha,
  `PdfRenderer` con anterior/siguiente y página n/total, render
  acotado a 2048 px. Si falla, ofrece abrir con app externa.

## Copias de seguridad externas (v1.4.0)

Cuarta pestaña **Copias**, sin rediseño del resto. Flujo en tres pasos,
nunca automático:

1. **Actualizar** lee `/api/stats` (sin backup externo, umbral, última
   copia confirmada, recomendado, espacio) y `GET /api/backups`.
   **Crear paquete incremental** llama a `POST /api/backups`; un 409 del
   servidor (sin pendientes o paquete ya listo) se muestra tal cual.
   Crear el paquete no confirma nada: sigue solo en el Redmi.
2. **Descargar** por paquete usa Storage Access Framework
   (`ACTION_CREATE_DOCUMENT`, `application/gzip`, nombre sugerido del
   servidor) y descarga en streaming con progreso calculando el SHA-256
   mientras escribe. Solo si tamaño y hash coinciden se registra la
   descarga como verificada en este teléfono (id/tamaño/hash/nombre del
   destino en `Settings`, sin secretos; sobrevive a cerrar la app). Si
   falla, se avisa de que el archivo destino no es válido y hay que
   borrarlo; no se marca verificado.
3. **Confirmar copia externa** solo tras copiar el paquete fuera del
   Redmi (disco/PC/nube): descargar al realme no basta y no hay que borrar
   originales. Con descarga verificada registrada basta un diálogo
   explícito; sin ella, la vía separada «Confirmar manualmente…» exige
   doble diálogo reforzado mostrando el SHA-256 completo. Nunca se
   confirma al crear ni al descargar.

Compatibilidad: el servidor actual no manda `status`/`package_available`
en los paquetes; el cliente deriva el estado de `confirmed_at`
(confirmado) o listo, y respeta esos campos si un servidor futuro los
manda. Capas: `BackupPackage`/`VerifiedBackupDownload` y lógica pura de
confirmación/verificación en `DriveModels`, operaciones en `DriveClient`
(streaming compartido con original/APK), `GalleryRepository`
(lecturas con redescubrimiento; crear/confirmar/descargar sin reintento
ciego) y `BackupScreen` (SAF, progreso, busy states, callbacks
protegidos). El id del paquete pendiente de destino SAF se persiste para
sobrevivir a rotación/muerte del proceso con el selector abierto.

## Autoactualización (v1.3.0, bootstrap)

Esta versión se instala **una vez encima** de la v1.2.0 (misma firma, conserva
frase/configuración). A partir de ahí, las nuevas versiones se publican en el
servidor del Redmi (`tools/publish_update.py` del servidor) y la app:

1. Comprueba al abrir y desde Ajustes → «Buscar actualización» si hay un
   `versionCode` mayor publicado (`GET /api/app-update`, autenticado y con la
   identidad del servidor ya verificada).
2. Muestra diálogo con versión, tamaño y notas.
3. Descarga la APK en streaming con progreso y verifica SHA-256, paquete,
   versionCode mayor y certificado firmante idéntico al instalado.
4. Abre el instalador del sistema vía FileProvider; si falta el permiso
   «instalar apps desconocidas», guía a los ajustes de Android.
   Nunca instala sin confirmación del usuario/Android.

## Resto de funcionalidad

- Frase de paso cifrada con Android Keystore (AES-GCM); viaja solo en
  `Authorization: Bearer …`, nunca en la URL ni en descubrimiento.
- MediaStore con permiso granular, estado SQLite local y, por defecto, solo
  fotos nuevas desde la activación (interruptor para incluir existentes).
- SHA-256 en streaming, subida reanudable por fragmentos de 4 MiB,
  deduplicación en servidor y `complete` idempotente.
- WorkManager periódico (6 h) y manual, únicos, con red no medida y batería
  no baja. Cada ejecución resuelve primero el servidor por descubrimiento.
- Nunca borra ni modifica los originales: subido al Redmi no significa
  respaldado hasta tener la segunda copia externa verificada.

## Actualizar desde v1.1.0

Instala la APK v1.2.0 encima de la anterior, sin desinstalar. Mismo paquete
y misma firma debug: Android conserva configuración, frase cifrada, estado
de fotos y WorkManager. Al abrirla buscará el Redmi automáticamente; también
hay botón «Buscar Redmi automáticamente».

## Compilar y probar

Proyecto Gradle estándar:

```bash
./gradlew assembleDebug testDebugUnitTest
```

En la VM de Muse el APK se ensambla con el script manual equivalente:

```bash
bash tools/build-apk-manual.sh       # incluye los tests unitarios
python3 tools/discovery_test.py      # identidad + mDNS + payload UDP
python3 tools/integration_test.py    # protocolo contra servidor temporal
python3 tools/gallery_integration_test.py  # CRUD galería contra servidor temporal
python3 tools/backup_integration_test.py   # copias + restauración temporal
python3 tools/files_integration_test.py    # PDF/ZIP/vídeo, dedup, Range, backup
python3 tools/reliability_integration_test.py # redescubrimiento + emparejamiento
```

## Limitaciones

- Solo imágenes; máximo 50 fotos por ejecución.
- Una frase compartida con la web; sin token por dispositivo.
- El descubrimiento exige estar en la misma LAN; algunos routers con
  aislamiento de clientes Wi-Fi pueden bloquear también el escaneo.
