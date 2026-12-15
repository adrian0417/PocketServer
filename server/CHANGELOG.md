# Changelog

## Sin publicar

- Limpieza de catálogo: el bootstrap ya no crea el duplicado
  `notas-ejemplo` y un manifiesto antiguo exacto se ignora en el
  catálogo conservando manifiesto, datos y concesiones; fuera el
  índice legacy de Música/Documentos/Copias (funciones de NestStore,
  concesiones conservadas) y la opción relay `future_optional` de la
  respuesta de acceso remoto (sigue rechazándose con 409).
- Notas 1.2.0: editar/borrar (`PUT|PATCH|DELETE /notes/{id}`),
  `updated_at`, ids crecientes sin reutilizar, límites explícitos
  (413/409) sin truncado silencioso y compatibilidad con el
  `notes.json` lista y la API antigua GET/POST.

## 1.33.0 — 2026-12-13 (fase 4 bloque E: fiabilidad/publicación local)

- Estado de fiabilidad con publicación local guiada: licencia Apache-2.0 recomendada pendiente de decisión (no impuesta), sin remoto Git (nada subido), firma release preparada con keystore externo sin secretos en repo, beta hardware variado/no técnicos, checksums.
- Copia externa guiada en 5 pasos (ensayo temporal opcional), pasos de restauración un nodo/clúster y migración un nodo verificada sin secretos. Sin schema nuevo (v19), sin borrar datos.

## 1.32.0 — 2026-12-13 (fase 4 bloque D: experiencia)
- Schema v19: `smart_albums` + overrides, preferencias de
  recuerdos, `people`/`person_files` manuales, playlists/cola/
  historial de música, caché de tags `media_metadata` y
  marcadores de documentos. Migración idempotente, sin borrados.
- Recuerdos generados (un día como hoy, favoritos, mes pasado,
  hace un año, semana reciente, motion) con fijar/ocultar/mostrar
  y guardado como álbum inteligente. Álbumes inteligentes
  editables: reglas whitelist (fecha/carpeta/álbum/etiqueta/
  auto-label/tipo/motion/persona…), overrides include/exclude,
  pausa, materialización a álbum normal; escaneo acotado a 5000.
- Personas: opt-in solo local, desactivado por defecto,
  activación admin con consentimiento explícito, marcado manual
  (sin reconocimiento, sin embeddings/plantillas; payloads
  biométricos rechazados con 400), no se replica ni entra en
  backups, desactivar oculta y borrar es total e idempotente
  sin tocar fotos. Sin detección facial automática en esta
  entrega: marcado a mano.
- Música: tags sin dependencias (ID3/APIC, FLAC, OGG/Opus,
  MP4/M4A) cacheados por SHA-256, carátulas con permisos,
  playlists editables, cola persistente por usuario/dispositivo,
  historial y manifiesto offline; streaming con Range por la
  ruta familiar.
- Documentos: biblioteca, preview textual acotado
  (txt/RTF/OOXML/ODF/PDF simple, fallback OCR local), edición
  ligera solo texto ≤1 MiB con control optimista `base_sha256`
  (409 en conflicto) creando versión nueva, y marcadores.
- Mapa de nodos simple reutilizando el estado del clúster:
  espacio, réplicas y salud en lenguaje llano; a no-admin se le
  redactan IDs, URLs, rol, batería y temperatura.
- Permisos: API nueva bajo `/api/family/experience/*` (alias
  v1); cada archivo pasa por el permiso familiar, música exige
  servicio `musica` y documentos `documentos`.
- Clúster replica álbumes inteligentes/overrides, playlists y
  preferencias de recuerdos; personas, cola, historial,
  marcadores y tags derivados no se replican. Backups excluyen
  personas y estado personal de música/documentos.
- Tests `tests/test_block_d.py` e integración
  `tools/experience_integration_test.py` (2 procesos: réplica
  de smart album/playlist, personas no replicadas, 403/401).

## 1.31.0 — 2026-12-13 (fase 4 bloque C: familia y permisos)
- Usuarios/espacios/permisos (schema v18): Adrian admin sembrado
  idempotente con todo lo legacy asignado a su espacio personal;
  espacios personales/familiares, álbum compartido y permisos
  view/upload/edit/admin/none por carpeta/álbum/servicio/archivo/
  espacio (denegación explícita gana). Cuota lógica por usuario.
- Invitaciones QR de un solo uso (solo SHA-256, caducidad,
  revocables, rate-limit): aceptar crea token de dispositivo
  ligado al usuario, sin frase maestra. Revocación por
  dispositivo/usuario y deshabilitar usuario cortan el acceso ya;
  auditoría `family_*` sin secretos.
- Aplicación real: puerta central en dispatch — un miembro
  no-admin solo usa `/api/family/*`, su dispositivo, la
  actualización y servicios concedidos; las rutas legacy de
  biblioteca completa dan 403. Archivos ajenos: 404 sin filtrar.
- Clúster: usuarios/espacios/miembros/permisos y propiedad se
  replican (invitaciones y acceso remoto no); payloads idénticos
  convergen sin conflicto. Backups conservan propiedad y
  eliminan invitaciones/acceso remoto/dispositivos.
- Fuera de casa honesto: sin abrir el router no hay acceso
  externo sin VPN propia (Tailscale/WireGuard del usuario, modo
  y endpoint configurables, detección declarada sin inventar);
  relay público NO implementado ni prometido. Nunca exponer el
  HTTP a internet.
- Tests `tests/test_family.py` e integración
  `tools/family_integration_test.py` (2 procesos reales).

## 1.30.0 — 2026-12-13 (fase 4 bloque B: cómputo distribuido)
- Cola de trabajos del clúster (schema v17) replicada por
  anti-entropía sobre el sync HMAC del bloque A: miniaturas,
  duplicados (dHash+exactos), OCR (tesseract si está), objetos/
  etiquetas (comando externo `DRIVE_LABELS_CMD`; sin él no hay
  capacidad y el trabajo espera visible), integridad SHA-256 de
  la copia local y transcodificación ligera ffmpeg 720p
  (`GET /api/files/{id}/transcoded`, artefacto traído verificado
  del nodo que lo generó). Encolado idempotente por dedupe_key,
  auto-encolado de miniatura/duplicados tras subir imagen.
- Planificador por capacidad (perfil/CPU/carga/paralelismo),
  batería (mínimos ligero/pesado, cargar), temperatura, Wi-Fi
  declarado (`DRIVE_NETWORK_TYPE`) y horario (ventana con cruce
  de medianoche); afinidad de datos con ventana de espera.
  Lease con heartbeat, fencing token en commit, reintento con
  backoff exponencial acotado y reencolado al caducar el lease.
- Servicios bajo demanda en cualquier nodo: colocación con
  afinidad de datos, migración con snapshot verificado por hash
  (sin token/logs/índice, máx 8 MiB), copia standby replicada
  tras mutar y failover automático si el nodo cae (proxy `/svc`
  enruta al nodo actual). Parar el origen no borra sus datos.
- API `/api/cluster/compute|jobs|services` (+v1): lectura/
  encolado scope drive; política y colocación admin; peer HMAC
  para artefactos y servicios. Web `/setup` muestra cola y
  capacidades. Backups sin tablas de cómputo.
- Tests `tests/test_compute.py` e integración
  `tools/compute_integration_test.py` (3 procesos reales).
- Límites: OCR/objetos solo donde la herramienta existe; sin
  consenso fuerte (fencing + idempotencia); LAN HTTP sin cifrar.

## 1.29.0 — 2026-12-13 (fase 4 bloque A: clúster doméstico)
- Identidad de clúster/nodo (schema v16): un nodo solo ya es un
  clúster de uno con funcionalidad completa. `/health`, mDNS y
  broadcast anuncian `cluster_id`/`node_id`/rol sin secretos.
- Unión por QR real: el nodo nuevo muestra imagen QR PNG/SVG
  (`GET /api/cluster/join-qr.png`, admin; codificador QR local sin
  dependencias en `redmi_drive/qr.py`) con código de un solo uso
  (10 min, en BD solo su SHA-256); la app lo escanea con la cámara
  y el nodo actual (admin) le entrega la clave del clúster
  nodo->nodo. La clave vive en `cluster-key.txt` (0600), nunca en
  BD/backups/API. Autenticación entre nodos HMAC-SHA256.
- Descubrimiento LAN de nodos, roles dinámicos
  (fundador/coordinador/miembro), salud, capacidad, batería y
  temperatura (Termux:API/sysfs; null honesto si no se expone).
- Catálogo replicado CRDT ligero (vector por entidad: archivos,
  carpetas, álbumes, relaciones, etiquetas, comentarios,
  versiones y dispositivos emparejados) con anti-entropía por
  digest, conflictos visibles/resolubles y ganador determinista.
  Ubicación EXIF, compartidos e invitados no se replican.
- Objetos SHA-256 con colocación rendezvous ponderada por espacio
  libre/fiabilidad/batería/temperatura; factor de réplica 1/2/3,
  reparación/rebalanceo acotados e idempotentes, evacuación
  segura y retirada solo con evacuación completa. Nunca se borran
  bytes al sobrar réplicas o retirar un nodo.
- Lectura transparente desde cualquier nodo (objeto traído del
  par verificado por SHA-256 si falta en local); la app sube al
  nodo menos cargado y lee del más rápido. Biblioteca única.
- API `/api/cluster*` (+ alias v1): estado/conflictos/sync/repair
  scope drive; ajustes/unión/evacuación admin; peer HMAC.
  Web `/setup` con estado y QR de unión. Backups sin tablas de
  clúster. Tests `tests/test_cluster.py` (3 nodos) e integración
  `tools/cluster_integration_test.py` (3 procesos reales).
- Límites: LAN HTTP sin cifrar (tráfico entre nodos en claro en
  casa), sin consenso fuerte (conflictos resolubles al reconectar).

## 1.28.0 — 2026-12-13 (índice timeline para scrubber completo)
- `GET /api/timeline/index` (+ alias `/api/v1/timeline/index`,
  autenticado scope drive): índice ligero del rango completo en una
  agregación SQL por mes/año descendente (month 1-12) sobre
  `COALESCE(taken_at,created_at)`, sin paginar: `{ok,total,min_at,
  max_at,tz_offset_minutes,sections:[{year,month,count,min_at,
  max_at,offset,cursor}]}`; vacío = total 0, min/max null,
  sections []. `offset` es el acumulado antes de la sección.
- Cursor de salto por sección compatible con `GET /api/timeline`:
  sintético sobre el `max_at` de la sección (id centinela mayor que
  cualquier id real), empieza exactamente en su primer elemento
  también en la primera sección y con empates de timeline_at.
- Mismos filtros que la timeline reutilizando
  `timeline_query_filters` (DRY): `q`/`search`, `favorite`,
  `motion`, `type` y, nuevos también en `GET /api/timeline` y
  archivos de álbum, `folder_id`/`folder`, `album_id`/`album` y
  `trashed` (defecto solo vivos como hasta ahora; true=solo
  papelera, all=ambos). `limit`/`cursor` se ignoran en el índice.
- Secciones en UTC salvo `tz_offset_minutes` (-720..840, offset
  fijo del cliente sin DST histórico; orden/count/offset/cursor
  exactos siempre). ETag fuerte SHA-256 del cuerpo +
  `If-None-Match` (débil/lista/`*`) -> 304 sin cuerpo, con
  `Cache-Control: private, no-cache` en vez del no-store general.
  Sin cambio de schema. Tests `tests/test_timeline_index.py`.

## 1.27.0 — 2026-12-13 (fotos en movimiento)
- Motion photos (schema v15): `files.is_motion` (NULL interno =
  sin revisar), `motion_offset`, `motion_length`,
  `motion_duration_ms`; índice parcial de motion y de pendientes.
  La API serializa `is_motion` bool + offset/longitud/duración.
- Detector acotado `redmi_drive/motion.py` (sin cargar el archivo
  entero): XMP GCamera MotionPhoto/MicroVideo y contenedor
  Item:*, variantes Samsung (SEF/MotionPhoto_Data) y
  Oppo/realme/OnePlus/vivo; offset/longitud validados contra
  `ftyp` MP4, recorrido de cajas que recorta trailers SEF y
  duración de `mvhd` solo si es fiable. Sin marcador o sin MP4
  validable no se marca motion.
- Backfill idempotente al arrancar en segundo plano (acotado por
  objetos/plazo, un escaneo por SHA-256): el catálogo legacy se
  revisa sin bloquear el arranque y lo revisado no se reescanea.
  Subidas nuevas detectan al completar; derivados/detalle hacen
  revisión perezosa si falta.
- `GET /api/files/{id}/motion` autenticado: MP4 embebido
  `video/mp4` con Range sobre el slice; `?download=1` adjunto
  `<nombre>-motion.mp4`. Filtro `motion=1|0` en lista, timeline,
  álbumes y búsqueda; buscar «motion»/«foto en movimiento»
  también devuelve las fotos en movimiento.
- Backup conserva el original entero y las columnas en el
  snapshot (manifest las declara; cambios de motion tras el
  último confirmado disparan paquete solo-metadatos). Web con
  badge Motion, reproducir y descargar vídeo.

## 1.26.0 — 2026-12-13 (fase 3 bloque 5: experiencia + idiomas)
- Inicio por servicios + búsqueda global agregada
  (archivos/servicios/notas/documentos/música) en
  `/api/experience/*` (+v1), solo lectura.
- ES/EN completo en superficies principales: catálogo único con
  fallback español, selector Sistema/Español/English en web,
  formatos/plurales locales, errores localizados aditivos,
  invitado/compartido localizado y accesibilidad web.

## 1.25.0 — 2026-12-13 (fase 3 bloque 4: fiabilidad)
- Copia externa guiada sin forzar la primera: pasos, recordatorio
  aplazable (snooze) y confirmación SOLO con evidencia (tipo +
  SHA-256 + tamaño exactos de la copia externa + reconocimiento
  explícito; sin evidencia 422 y nada se marca respaldado).
  Evidencia registrada sin rutas ni secretos.
- Integridad periódica ligera (schema v14): programación persistida,
  muestra rotativa oportunista acotada al consultar estado (se
  aplaza con batería baja/temperatura alta) y manual
  rápida/muestra/completa de objetos (existencia/tamaño/SHA-256),
  BD (quick/integrity_check + FK) y manifiestos de paquetes.
  Solo diagnóstico: nunca borra ni repara.
- Restauración ensayada: verifica en streaming cada
  objeto/derivado del paquete y extrae solo el catálogo a un
  temporal que se borra; simula el destino. Datos reales intactos.
- Salud batería/temperatura/RAM/carga/almacenamiento/cuota con
  null honesto, alertas y recomendaciones priorizadas.
- Migración entre servidores: manifiesto de exportación verificado
  sin secretos (digest + hashes + cadena de paquetes) y
  verificación de importación en seco; tools/migrate_import.py
  verifica origen/manifiesto y depura tablas secretas del catálogo
  copiado. Importación real solo sobre destino vacío.
- Expansión SD/USB: detección de volúmenes, cuota recomendada con
  reserva y plan de migración segura en seco. Nunca mueve datos ni
  cambia la cuota en caliente.
- API /api/reliability (+ alias v1): estado, ajustes, snooze,
  integridad, migración export/verify, expansión y plan;
  POST /api/backups/{id}/restore-rehearsal. 401 sin autenticar.
  Web con sección Fiabilidad.

## 1.24.0 — 2026-12-13 (fase 3 bloque 3: catálogo de servicios)
- Catálogo instalable declarativo con SHA-256 fijado por archivo
  (verificado al instalar/actualizar/arrancar): Drive residente,
  Notas, Música, Documentos, Sensores y Copias. Cada servicio con
  proceso/directorio/puerto loopback/token propios, permisos por
  servicio y por dispositivo, cuota de datos medida, logs por API,
  actualización y desinstalación segura sin borrar datos por
  defecto, on-demand/idle stop/health/dependencias/backoff.
- Música/Documentos/Copias reciben un snapshot de solo lectura del
  supervisor solo con el permiso concedido; nunca abren la BD.
  Sensores lee /proc y /sys con null honesto si no consta.
- API: install/uninstall/update/enable/disable/permissions/logs en
  /api/v1/services/{id}/... (401 sin autenticar, 403 dispositivo no
  autorizado). Web con catálogo y acciones. No es Docker.
- Migración: servicios con datos previos (Notas en uso) quedan
  instalados y activados sin tocar datos.

## 1.22.1 — 2026-12-13 (hotfix wire compat)
- `GET /health` y el payload broadcast UDP vuelven a anunciar
  `service="redmi-drive"` de forma permanente: las APK pre-rebrand
  solo aceptan ese valor y sin él no descubrían el servidor ni
  podían autoactualizarse (bloqueo circular tras 1.22.0). El nombre
  actual viaja en `service_name="neststore"` junto a
  `accepted_services=["neststore", "redmi-drive"]`; `brand`,
  `legacy_service`, ambos `service_type`/`legacy_service_type` y
  `server_id` intactos. mDNS sigue anunciando `_neststore._tcp` y
  el alias `_redmidrive._tcp`; el responder broadcast acepta
  peticiones con cualquiera de los dos nombres.
- Nombres visibles nuevos: actualización por defecto
  `neststore-v<version>.apk` y paquetes de copia
  `neststore-backup-*.tar.gz` (formato interno
  `redmi-drive-backup-v1` sin cambios, restauración compatible).

## 1.22.0 — 2026-12-13
- Rebrand a NestStore (marca, web, mDNS `_neststore._tcp` con alias
  legacy). Regresión corregida en 1.22.1: `health.service` pasó a
  `neststore` y las APK instaladas pre-rebrand dejaron de
  descubrir el servidor.

## 1.21.0 — 2026-12-12
- Bloque C3 cierre fase 2 (schema v13 idempotente): backup cifrado
  RDBK1 en streaming (PBKDF2-HMAC-SHA256 + keystream HMAC en
  contador + MAC por chunk, frase solo en la petición, nunca
  almacenada; verificación completa antes de publicar el .rdbk),
  programación opcional con recordatorios (creación oportunista al
  consultar estado; no es copia externa hasta descargar+confirmar),
  restauración guiada dry-run sin tocar datos reales y
  `tools/restore_backup.py` aceptando .rdbk + `--dry-run` sobre
  destino vacío. Rutas `/api/backups/{id}/encrypt`,
  `verify-encrypted`, `encrypted/download`, `restore-dry-run`,
  `/api/backups/schedule`.
- Multi-dispositivo: `device_profiles` (resumen de filtros +
  álbum/carpeta destino por dispositivo), origen `files.device_id`,
  overview admin con estado/actividad/subidas; revocación inmediata
  existente. Rutas `/api/devices/overview`, `/api/devices/me/profile`.
- Web completa LAN: buscar (OCR/etiquetas), timeline por meses,
  álbumes, compartir (listar/revocar), duplicados/similares (solo
  propuesta), temas Aurora/claro, servicios, invitados
  (listar/revocar + vista de invitado con token rg1), copia
  cifrada/programada y personas. Credencial solo en sessionStorage.
- Personas/caras: arquitectura opt-in desactivada y no disponible
  (409 al activar, borrado total idempotente, 0 plantillas): sin
  modelo de embeddings con calidad/licencia aceptables ni biometría
  de terceros. Rutas `/api/people/status|enable|data`.
- Scrub de backup ampliado: schedule/perfiles/personas fuera y
  referencia .rdbk/origen limpiados en el snapshot.

## 1.20.0 — 2026-12-12
- Bloque C2 (schema v12 idempotente): `location_settings` +
  `file_locations` (opt-in, 3 decimales, clusters, scan EXIF en el
  servidor por lotes, borrado total al desactivar; fuera de
  compartidos/backups), `edit_recipes` validadas, `sync_pins` por
  dispositivo con manifiesto/cuota y `guests` LAN hasheados con
  permisos view/upload/edit, expiración, revocación y auditoría.
  Rutas `/api/locations/*`, `/api/files/{id}/edit-recipe(s)`,
  `/api/sync/selective/*`, `/api/guests*`, `/api/guest/*`.

## 1.19.0 — 2026-12-12
- Bloque C1 análisis local (schema v11 idempotente):
  `analysis_results` claveado por (sha256, kind, algo_version) +
  `auto_labels` sugeridas editables + índice FTS5
  (`unicode61 remove_diacritics`, reserva LIKE declarada en
  diagnóstico si el SQLite no trae FTS5). Viaja en el snapshot de
  backup (derivados sin secretos); FTS reconstruible.
- Similares perceptuales: dHash64 (teléfono o backfill del Redmi
  desde miniaturas con Pillow), agrupación por cuartos con umbral
  conservador 6/64 (máx. 7), exactos colapsados y contados aparte,
  keeper por resolución/tamaño, `trash_similar` exige keeper vivo
  fuera de la selección; papelera lógica, nunca purga. Caché de
  grupos con huella de catálogo/análisis.
- OCR/etiquetas: jobs `pending` por cursor keyset, resultados en
  lote idempotentes con intentos de error acotados, búsqueda `q`
  también en texto OCR (snippet + matched_in) y etiquetas
  automáticas sugeridas/aceptadas (nunca rechazadas), detalle por
  archivo y aceptar/rechazar sin resucitar rechazadas.
- Observabilidad/escala: métricas p50/p95 (anillo 128/ruta),
  throughput y tasa de error; panel de salud (espacio/cuota/BD/WAL,
  batería termux-api/sysfs o null, progreso de análisis);
  índices v11 y consultas sin EXISTS correlacionado (bench 50k:
  búsqueda OCR 24 s -> 0,19 s, pending 47 s -> 0,25 s en VM).
  `tools/bench_50k.py` sintético temporal con presupuestos.

## 1.18.0 — 2026-12-12
- Bloque A plataforma general: `portable.py` (perfiles low/medium/
  high por RAM/CPU/espacio/batería, detección de capacidades y
  adaptador Termux/Android/Linux, cuota/concurrencia adaptativas,
  config declarativa `platform.json` sin secretos, contratos API
  v1, payload QR de emparejamiento sin secretos, diagnóstico de
  compatibilidad y plan de migración), `install.sh` +
  `tools/bootstrap.py` idempotentes y `tools/migrate_import.py`
  (dry-run por defecto, nunca sobrescribe ni copia secretos).
- Bloque B runtime ligero sin root: `runtime.py` supervisor con
  manifiesto declarativo validado (argv sin shell, sin secretos),
  aislamiento por directorio/puerto loopback/entorno/logs, arranque
  bajo demanda (API y proxy autenticado `/svc/{id}/...`), parada
  idle, health, restart con backoff, dependencias sin ciclos,
  límites orientativos de memoria/concurrencia y token por servicio
  0600 fuera de manifiesto/backups. Drive residente + ejemplo
  `notas` (`examples/notes_service.py`). Catálogo en web y APK.
- `/health` declara `api_version`/`profile`; concurrencia de
  peticiones acotada por perfil (503 `server_busy` tras cola de 5 s);
  SIGTERM para también los servicios hijos. Sin cambios de schema;
  clientes anteriores compatibles por los alias `/api/*`.

## 1.17.0 — 2026-12-12
- Pipeline de subida: derivados Pillow FUERA de `mutation_lock` con
  cola acotada de 1 worker (coalesce/descarta con contador, publicación
  atómica con revalidación bajo lock), `draft()` JPEG y WebP method=2;
  PUT de derivado del cliente valida/escribe fuera del lock.
- Hash SHA-256 incremental en cada PATCH aceptado: complete no
  rehashea; fallback a rehash de disco si el servidor reinició con la
  subida en curso. Locks por franja por subida, cuota con caché TTL 2 s.
- HTTP/1.1 keep-alive + TCP_NODELAY (toda respuesta con
  Content-Length salvo ZIP streaming que cierra), lectura chunked,
  métricas con bytes de petición y presupuestos de subida.
- `/api/diagnostics` añade `pipeline` (cola de derivados, hash
  incremental, caché de cuota, keep-alive) sin secretos/IP/query/ids.
  Sin cambios de schema ni de API: clientes viejos compatibles.

## 1.16.0 — 2026-12-12
- Refactor guiado por métricas (bloque 4 roadmap), sin cambio de
  comportamiento: schema v10 solo índices covering idempotentes
  para agregados por SHA (stats/limpieza/home); `INDEXED BY` evita
  temp B-tree en GROUP BY sha256 (medido con 5.000 archivos
  sintéticos: stats 26,9→16,9 ms, limpieza 20,3→14,4 ms).
- Métricas locales en memoria por plantilla de ruta (conteo,
  errores, bytes, media/máx ms, presupuestos) en
  `GET /api/diagnostics` (scope drive); sin telemetría, IP, query
  ni tokens/ids. Se reinician al reiniciar el servidor.
- WAL fijado una vez en migración; por conexión pragmas baratos
  (synchronous NORMAL, cache 4 MiB, temp en RAM). Descargas en
  streaming con chunks de 256 KiB. Home/stats con una consulta
  menos cada uno (window count / CASE).

## 1.15.0 — 2026-12-12
- Más Drive 3B: schema v9 idempotente (versiones, etiquetas,
  comentarios, huella de metadatos de backup; backfill versión
  inicial sin escanear objetos) e índices.
- Versiones: subida manual mismo nombre/carpeta o explícita crea
  historial; automática/legacy no. Restaurar crea versión nueva sin
  perder la posterior; objetos deduplicados por SHA; backups y
  restore preservan versiones.
- Etiquetas/comentarios archivo/álbum con límites/sanitización,
  búsqueda/filtro por etiqueta, bulk etiquetar; actividad sin texto.
- Limpieza: duplicados mismo SHA, grandes y papelera antigua con
  agregados sin N+1; solo papelera lógica/restaurar con confirmación,
  nunca purga automática. Manifiesto offline favoritos/recientes.
- Backup solo-metadatos si cambian etiquetas/comentarios/álbumes/
  versiones sin archivos nuevos.

## 1.14.0 — 2026-12-12
- Más Drive: schema v8 (actividad estructurada + metadatos de
  detalle en `files` + índices de búsqueda/ordenación, migración
  idempotente sin escanear objetos).
- `GET /api/home`: recientes por subida, destacados, álbumes y
  carpetas recientes, enlaces activos, estado de subida y conteos,
  con consultas agregadas sin N+1.
- `GET /api/search`: texto en nombre/carpeta (LIKE escapado), tipo,
  favorito, carpeta, álbum (EXISTS, sin duplicados), rangos de fecha
  original/subida y tamaño, papelera opcional, orden
  nombre/fecha original/subida/tamaño asc/desc y cursor opaco ligado
  a orden/dirección/filtros.
- `GET /api/activity`: subidas, papelera/restauración/purga,
  álbumes, compartir/revocar/descarga, favoritos/mover/renombrar y
  carpetas; sin IP ni secretos, paginada por cursor, retención
  180 días / 5000 eventos, fuera de backups/restore.
- Detalles ricos: dimensiones (imagen Pillow/cabecera, MP4/MOV
  tkhd), duración/códec MP4/MOV (mvhd/stsd acotado) y códec audio,
  extraídos perezosamente y persistidos; ubicación EXIF solo con
  `?include_location=true`, sin persistir ni viajar en compartidos.
- Tests `tests/test_search_activity.py` +
  `tools/search_activity_integration_test.py`.

## 1.13.0 — 2026-12-12
- Álbumes tematizados: schema v7 (migración idempotente, defectos
  legacy minimal/default/auto/fecha descendente, saneado de valores
  ajenos, backfill de `album_files.position` por incorporación).
  `template` viaje/familia/trabajo/minimal con acento/orden
  sugeridos al crear, `description` ≤500, `accent` = paleta Aurora
  validada (default/oceano/bosque/atardecer, nunca color libre),
  portada automática/elegida (`chosen_cover_file_id` miembro vivo
  al fijarla, `400 invalid_cover` si no; fallback a la automática
  si deja de serlo sin perder la elección) y `sort_order`
  chronological/reverse_chronological/name/manual.
- CRUD compatible con clientes viejos (`POST {name}`, `PATCH
  {name}`); PATCH parcial de tema y `manual_order` (listados
  primero, resto conserva orden). Agregados en una consulta sin
  N+1; `GET /api/albums/{id}/files` respeta el orden guardado (o
  `?sort=`) con cursor opaco por orden. Compartir álbum genera el
  ZIP en el orden guardado.
- Backups/restore conservan plantilla/descripción/acento/portada/
  orden y posiciones (snapshot + manifest validado); enlaces y
  dispositivos siguen sin viajar. Auditoría `album_update` con
  nombres de campos, sin nombre ni descripción.
- Tests `tests/test_album_themes.py` (7: migración v6→v7,
  plantillas/validación, portada/fallback, órdenes/cursores,
  manual, backup/restore sin enlaces, ZIP compartido en orden) +
  `tools/album_themes_integration_test.py`.

## 1.12.0 — 2026-12-12
- Compartir temporal solo LAN (archivo/carpeta/álbum): schema v6
  `shares` (migración idempotente), token urlsafe de 32 bytes guardado
  solo como SHA-256, caducidad cerrada 900/3600/86400 s, límite de
  descargas opcional 1..100, revocación inmediata e idempotente.
  Gestión autenticada scope `drive`: `POST/GET /api/shares`,
  `POST /api/shares/{id}/revoke` (token solo en la respuesta de
  creación; lista con estado active/expired/revoked/exhausted/
  target_missing, sin token ni hash).
- Público con token: `GET /s/{token}` (página mínima sin JS: nombre,
  nº/tamaño, caducidad, botón) y `GET /s/{token}/download` (archivo
  con Range, o ZIP stored en streaming de carpeta recursiva/álbum,
  máx. 1000 archivos/2 GiB, nombres seguros sin traversal y
  deduplicados). Sin listado del resto del Drive. Cada GET de
  descarga cuenta (incl. Range); HEAD y ver la página no. Errores
  públicos genéricos `404 share_unavailable`; intentos con token
  inválido con rate limit por IP (30/5 min → 429 escalado),
  cabeceras de seguridad + `no-store`, auditoría sin token y logs
  con `/s/<redacted>`.
- Invalidación: enviar el archivo a la papelera (individual, bulk o
  todo) o borrar carpeta/álbum revoca sus enlaces en la misma
  transacción; restaurar no los resucita. Los enlaces no viajan en
  backups (snapshot sin `shares`, restore los elimina): ningún
  enlace activo resucita al restaurar.
- Tests `tests/test_sharing.py` (11: hash, página/descarga/Range/
  HEAD, auth/validación, dispositivo, límite/caducidad, papelera,
  ZIP carpeta/álbum/traversal/límites, rate limit/redacción,
  backup/restore sin enlaces).

## 1.11.0 — 2026-12-12
- `GET /api/files/live-hashes?cursor=&limit=` (scope `drive`) para
  liberar espacio local con seguridad: una entrada por sha256 con
  alguna fila viva (`deleted_at IS NULL`; papelera excluida y sin
  contaminar agregados), orden sha256 ASC, cursor opaco
  `["live-hashes-v1",sha256]` en base64url (`null` = fin, inválido
  → `400 code=invalid_cursor`), limit por defecto 500 acotado a
  [1, 1000]. Respuesta `{hashes:[{sha256,size,favorite,taken_at,
  backup_confirmed,object_verified}],next_cursor}`, sin
  ids/nombres/carpetas/rutas. Entre copias deduplicadas vivas:
  favorite = alguna favorita, taken_at = máximo no nulo.
- `object_verified` solo con sha256 canónico, tamaños de copias
  coherentes y un objeto referenciado por una copia viva presente
  como archivo regular con el tamaño exacto en disco (un stat por
  ruta distinta de la página, sin leer contenido); objeto
  ausente/directorio/tamaño distinto → `false` y el cliente debe
  ignorar la entrada. `backup_confirmed` por hash vía
  `backup_items` → `backups.confirmed_at` (aunque la fila incluida
  sea otra copia o esté en papelera) o `backed_up_at` en una copia
  viva; paquete sin confirmar no cuenta.
- Sin cambio de schema (v5): índices idempotentes
  `idx_files_live_sha256` (parcial vivos) e `idx_backup_items_file`.
  Tests `tests/test_live_hashes.py` (9: vivo/papelera/ausente,
  objeto ausente/tamaño distinto/directorio/incoherente, backup
  confirmado sintético y flujo real crear→confirmar, paginación sin
  duplicados y límites 500/1000, auth 401/scope 403); suite 89.

## 1.10.1 — 2026-12-11
- Schema v5 (migración idempotente desde v4, sin escaneo al migrar):
  `taken_source` en `files`/`uploads`. Serializer con la fuente real
  (`exif|mediastore|container|pdf|date_modified|filename`), `capture`
  para `taken_at` legacy sin fuente y `upload` sin fecha, también en
  timeline/álbumes y en la subida. Prioridades exif/mediastore 100 >
  container/pdf 90 > date_modified 50 > filename 20 > upload/none 0
  (capture legacy protegido como 100): nunca se sobrescribe una
  fuente >=. Rango válido 1990..ahora+48h en subida, reconcile y
  backfill (antes <1970 en subida). Subidas nuevas con `taken_at`
  guardan `mediastore` (cliente viejo incluido); dedup sin declarar
  hereda fecha y fuente.
- `POST /api/files/taken-at/reconcile` (scope `drive`, máx 500 items
  `{sha256,taken_at,source:mediastore|date_modified}`) →
  `{matched,updated,skipped,unknown}` por item, aplicado a todas las
  filas del SHA (vivas y papelera), transaccional/idempotente,
  auditado con conteos; fecha fuera de rango = `skipped`, error
  estructural = `400` sin efecto.
- Backfill servicio + `tools/backfill_taken_at.py`
  (`--limit/--after-id/--batch-size/--dry-run/--data-dir`, informe
  JSON total/con fecha por fuente/sin fecha/rango/ejemplos/cursor):
  lotes reanudables agrupados por SHA-256 (un parseo por objeto y
  lote), idempotente, sin modificar originales y sin leer secretos.
  Extractores acotados en `redmi_drive/taken_at.py`: EXIF
  36867/36868/306 con offsets 36881/36882 vía Pillow (HEIC/WebP según
  build), MP4/MOV `mvhd`/`tkhd` UTC stdlib, PDF `CreationDate`/
  `xmp:CreateDate` cabeza+cola, y nombre conservador
  `IMG_/VID_/PXL_/Screenshot_/Screenshot-/MVIMG_`. EXIF sin offset y
  nombre en hora local del servidor. El EXIF oportunista de derivados
  reutiliza el extractor y ya mejora filename/date_modified.
- Manifest de backup con `taken_source` por archivo; restore lo
  valida si viene y los paquetes antiguos sin la clave restauran
  igual. Tests `tests/test_taken_at_backfill.py` (13); suite 80.

## 1.10.0 — 2026-12-11
- Schema v4 (migración idempotente desde v3): `albums(id,name,
  created_at,updated_at)` con nombre único case-insensitive,
  `album_files(album_id,file_id,added_at)` con PK compuesta y FKs, y
  `taken_at` en `files`/`uploads`. Índice de timeline sobre
  `COALESCE(taken_at,created_at) DESC, id DESC` (parcial vivos; si
  SQLite rechazara la expresión, índices por columna) e índice
  `album_files(file_id)`. Sin escaneo masivo al migrar.
- Serializer de archivo: `taken_at`, `timeline_at` y
  `taken_source="capture"|"upload"`; detalle con `albums:[{id,name}]`.
  `GET /api/timeline?limit&cursor&q&favorite&type=` solo vivos en
  orden timeline con cursor estable `(timeline_at,id)`; tipos
  image/video/audio/document (PDF, text/*, msword, OOXML)/other.
- Álbumes scope `drive` con auditoría sin secretos: CRUD con
  agregados de vivos (conteo/tamaño/latest/portada con derivado),
  duplicado `409 code=album_exists`, borrar conserva archivos
  (`files_kept`), archivos del álbum en orden timeline y
  añadir/quitar idempotente/transaccional con conteos
  (lista ≤500 deduplicada, papelera/inexistentes = `skipped`).
- `POST /api/files/bulk-actions` (`favorite|unfavorite|move|trash|
  add_to_album`): transaccional/idempotente, solo vivos, `trash`
  exige `confirm=true`, destino inexistente `404` sin efecto parcial,
  auditoría con conteos, nunca purga. `/api/files/bulk/*` intacto.
- Upload `taken_at` opcional (dedup inmediato y al completar; copia
  deduplicada sin declarar hereda el almacenado): numérico fuera de
  rango se ignora a `null`, no numérico `400`, cliente viejo igual.
  Backfill EXIF oportunista al procesar derivados con Pillow
  (`DateTimeOriginal`/`DateTime`, hora local, nunca sobrescribe).
- Purga individual y `bulk/purge` borran explícitamente las
  relaciones `album_files` (snapshot restaurado puede no traer FKs).
  Manifest de backup con `albums` (vivos) y `taken_at`; álbumes en el
  snapshot (scrub sigue solo devices/audit), restore los conserva con
  `albums_restored` en el informe y paquetes antiguos sin álbumes
  restauran igual. Tests `tests/test_albums_timeline.py` (12).

## 1.9.0 — 2026-12-11
- `GET /api/folders` y `GET /api/folders/{id}` añaden agregados
  recursivos compatibles: `recursive_file_count`, `recursive_size`,
  `recursive_trashed_count`, `nonempty_child_folder_count`,
  `latest_file_at` y `cover_file_id` (archivo vivo con miniatura más
  reciente del subárbol). Tres consultas en total y propagación
  hijo→padre en memoria, sin N+1. `recursive_file_count=0` marca
  carpeta sin vivos en sí ni en descendientes (la papelera no cuenta
  como contenido) para que el cliente la oculte sin borrarla.

## 1.8.0 — 2026-12-11
- Papelera en bloque, scope `drive` (token de dispositivo o frase
  maestra, igual que trash/restore/purge individual; sin exigir
  admin): `POST /api/files/bulk/trash` mueve todos los vivos a la
  papelera conservando el `deleted_at` de los ya en papelera,
  `POST /api/files/bulk/restore` restaura toda la papelera y
  `POST /api/files/bulk/purge` la vacía definitivamente como paso
  separado. Cuerpo vacío o `{"confirm": true}`; filtros →
  `400 code=bulk_filters_not_supported` sin efecto. Respuestas `200`
  con `affected_files`, bytes lógicos y estado resultante; la purga
  añade objetos/derivados borrados/retenidos y bytes físicos reales
  liberados. Carpetas, paquetes de backup y dispositivos nunca se
  tocan (solo enlaces `backup_items`/`uploads.file_id` de purgados).
- Transaccional e idempotente: `BEGIN IMMEDIATE` + lock de mutación
  compartido (`Storage.mutation_lock`) con dedup/complete de subidas
  (hash fuera del lock, revalidación dentro), PUT de derivados del
  cliente, generación de derivados del servidor y purga individual.
  La purga física respeta refcount por SHA y por ruta en cualquier
  columna (object/thumb/preview): copias deduplicadas vivas y
  derivados compartidos sobreviven, cada ruta se borra/cuenta una vez,
  y el unlink va tras el commit pero dentro del lock. Auditoría
  `bulk_trash_all`/`bulk_restore_all`/`bulk_purge_trash` en la misma
  transacción (dispositivo/IP/conteos, sin secretos).
- Retención manual: **sin auto-purga ni ajuste para activarla**.
  `GET /api/trash` resume papelera (conteo, bytes lógicos, bytes
  físicos solo-en-papelera por SHA distinto, `oldest/newest_deleted_at`,
  `oldest_age_seconds`, `retention:{auto_purge:false,mode:"manual"}`);
  `/api/stats` añade los mismos agregados de papelera y cada archivo
  expone `trashed_age_seconds`. Web con tarjeta «Papelera» (resumen +
  mover todo/restaurar todo/vaciar con confirmación).
- Tests `tests/test_bulk_trash.py`: conteos/bytes e idempotencia,
  antigüedad preservada, purga con dedup y ruta compartida
  cross-column, carpetas/backup/dispositivo intactos, auth 401 y
  token drive operando, payload con filtros rechazado, llamadas bulk
  concurrentes con total exacto y controles web. Suite completa 54
  tests + integración multimedia en verde. Sin cambios de schema.

## 1.7.0 — 2026-12-11
- Tokens por dispositivo `rd1.<device_id>.<secreto urlsafe 32 bytes>`:
  en BD solo el SHA-256 del token completo (tabla `devices`, schema v3,
  migración idempotente), token en claro solo en la respuesta de
  emparejamiento. Scopes: frase maestra `admin`+`drive` (sigue válida en
  API normal y web durante la transición; desactivarla queda para cuando
  todos los clientes estén emparejados), dispositivo solo `drive`.
- API: `POST /api/devices/pair` y `GET /api/devices` solo admin;
  `GET/PATCH /api/devices/me`, `POST /api/devices/me/revoke` para el
  propio dispositivo (master: `device=null`/no-op claro);
  `PATCH /api/devices/{id}` y `POST /api/devices/{id}/revoke` solo
  admin. Revocación inmediata e idempotente; dispositivo en ruta admin
  → `403 code=insufficient_scope`. Auditoría mínima `audit_log` sin
  secretos (pair/rename/revoke/fallos/bloqueos, con IP).
- Auth solo `Authorization: Bearer`: eliminados `?token=` y
  `X-Drive-Token`. Web con `sessionStorage`, descargas/miniaturas/backup
  vía fetch+Authorization+blob/objectURL y gestión de dispositivos con
  la frase maestra. Comparación constante, lookup por `device_id`,
  `last_used_at` con throttle.
- Rate limit en memoria por IP: 20 fallos/5 min API normal, 10/5 min
  admin/pair → `429` + `Retry-After` con bloqueo escalado y capado; el
  éxito limpia. Reloj inyectable para tests. Logs HTTP con redacción de
  query sensible/tokens; `500` genérico sin detalles internos.
- Cabeceras de seguridad en todas las respuestas (errores, HEAD,
  archivos, Range): nosniff, `X-Frame-Options: DENY`, `Referrer-Policy:
  no-referrer`, CSP con `frame-ancestors 'none'` y `Cache-Control:
  no-store` en API/`/`/health`. Solo `GET /` y `GET /health` públicos.
- Backup sin credenciales: el snapshot exportado elimina
  `devices`/`audit_log` (drop + VACUUM); `restore_backup.py` los elimina
  también si un paquete antiguo los trae, para no resucitar revocados
  (tras restaurar, reemparejar). HTTP en LAN sigue sin cifrar: no
  exponer a internet sin túnel/VPN/TLS.
- Tests `tests/test_security.py`: pair/use/revoke/401, master sigue,
  scope 403, hash sin claro en BD/auditoría, backup sin token/hash y
  restore que elimina devices, migración v3 repetida, rate limit 429
  con escalado, query/header token rechazados, cabeceras y web sin
  `?token=`.

## 1.6.0 — 2026-12-11
- Derivados suministrados por el cliente para vídeo/PDF (y backfill de
  imágenes): `PUT /api/files/{id}/derivatives/thumbnail|preview`
  autenticado, bytes crudos JPEG/WebP/PNG con `X-Derivative-Sha256`
  opcional. Límites thumbnail ≤512 KiB/1024px, preview ≤2 MiB/2048px
  (`413`); tipo/magic no válidos u original no admitido → `415`; hash
  distinto o imagen corrupta → `422`; inexistente/papelera → `404`;
  códigos `code` estables en todos los errores.
- Validación sin ffmpeg: parseo stdlib de cabeceras JPEG/PNG/WebP
  (`redmi_drive/image_info.py`) + decodificación Pillow si está
  instalado. Almacenamiento content-addressed atómico en
  `derivatives/client/{sha}-{kind}-{sha_derivado}.{ext}`, compartido por
  todas las filas vivas con el mismo SHA; el derivado reemplazado se
  borra solo si ninguna fila lo referencia. El worker de derivados del
  servidor ya no sobrescribe derivados del cliente.
- `GET thumbnail|preview` sirve el derivado del cliente para vídeo/PDF
  con `Content-Type` por extensión; sin derivado, no-imagen → `404` e
  imagen sigue sirviendo el original.
- Backup: los paquetes incluyen los derivados referenciados por sus
  archivos y todos los derivados del cliente de filas vivas (catch-up
  tras confirmar el original), listados en el manifiesto
  (`derivatives` + `thumbnail`/`preview` por archivo).
  `tools/restore_backup.py` los verifica por hash, los extrae a
  `derivatives/`/`derivatives/client/` y reescribe thumb/preview;
  paquetes antiguos sin derivados restauran como antes (anulados).
- Tests `tests/test_derivatives.py` e integración temporal
  `tools/media_integration_test.py` (vídeo/PDF, PUT/GET derivado, Range).

## 1.5.0 — 2026-12-11
- Archivos genéricos de primera clase: validación de MIME (normalizado,
  malformado → 400), nombre saneado y tamaño coherente con el SHA-256
  conocido; cuota física enforced al crear subida (`413 quota_exceeded`,
  deduplicar no consume cuota, reanudar no se revalida).
- `thumbnail|preview` de archivos no imagen → 404 (antes servía el
  original); derivados solo para imágenes, como ya hacía el storage.
- Descargas con `Range` de un intervalo (206/Content-Range/Accept-Ranges,
  416 si inválido), misma autenticación; útil para vídeo.
- Compatibilidad APK anterior intacta (mismos endpoints y campos).

## 1.4.0 — 2026-12-11
- Backups con estado explícito: `status` (`ready`/`missing`/`confirmed`),
  `confirmed` y `package_available` en list/get/create/confirm, sin quitar
  campos existentes.
- Crear backup sin pendientes → `409 no_unbacked_files`; si ya hay un
  paquete ready íntegro que cubre los pendientes → `409
  backup_already_ready` con el backup existente (la web lo reutiliza).
  Archivos nuevos tras un ready generan paquete superconjunto; un ready
  ausente/corrupto se puede regenerar.
- Descarga de backup con cabeceras `X-Backup-Id/SHA256/Size` y
  `409 backup_package_missing` si el paquete ya no está.
- Confirmación idempotente con validación previa de integridad: paquete
  ausente → `409`, tamaño/hash distintos → `422 backup_package_corrupt`,
  sin marcar archivos en ningún caso de error.
- Herramienta reutilizable `tools/restore_backup.py` (stdlib): verifica y
  restaura cadenas de paquetes incrementales en orden a un directorio de
  datos, con extracción tar segura, reescritura de rutas del catálogo,
  limpieza de subidas incompletas y `--verify-only/--force/
  --allow-incomplete/--copy-packages`. No restaura frase ni server_id.
- Tests de API de backups y de restauración multipaquete en
  `tests/test_backups_restore.py`.

## 1.3.0 — 2026-12-11
- Autoactualización de la APK desde el servidor: servicio
  `AppUpdateService`, manifiesto validado en `DATA_DIR/updates/`,
  `GET /api/app-update` y `GET /api/app-update/download` autenticados,
  sin rutas arbitrarias y con validación de tamaño/SHA-256 al servir.
- Herramienta reutilizable `tools/publish_update.py` para publicar APKs
  (lee badging con aapt2 o acepta metadatos explícitos en Termux),
  con escritura atómica de paquete y manifiesto.
- Compatibilidad CRUD/health/discovery de la 1.2.0 intacta.

## 1.2.0 — 2026-12-11
- Refactor del monolito `server.py` en paquete `redmi_drive` por capas:
  config, db/migraciones, errores, auth, validación, discovery, storage,
  repositorios, servicios y HTTP (router/handlers/serializers/web).
- Carpetas como entidad real con árbol, unicidad viva y prevención de ciclos;
  migración idempotente desde rutas legacy `files.folder`.
- CRUD completo de archivos: metadatos, PATCH nombre/carpeta/favorito,
  búsqueda/filtros, cursor + offset, papelera/restaurar/purgar con refcount
  de objeto y derivados.
- CRUD de carpetas, cancelación/limpieza de subidas huérfanas y
  listado/detalle de backups.
- Compatibilidad APK v1.1.0 y web: mismos endpoints de health/stats/subida,
  deduplicación, complete idempotente, mDNS/broadcast.
- Tests unitarios e integración HTTP; test histórico del prototipo adaptado.

## 1.1.0 — 2026-12-11
- Identidad persistente en `/health`, mDNS `_redmidrive._tcp` y broadcast UDP.
