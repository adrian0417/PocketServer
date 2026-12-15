# PocketServer Server (NestStore por defecto) 1.35.2

Experiencia (1.32.0, schema v19): recuerdos y álbumes
inteligentes editables con reglas y overrides, personas manuales
opt-in solo locales (desactivado por defecto, sin reconocimiento
ni plantillas, fuera de réplicas y backups), biblioteca musical
con tags/carátulas incrustadas, playlists, cola persistente y
manifiesto offline, documentos con preview textual acotado y
edición ligera de texto versionada, y mapa de nodos en lenguaje
simple. Todo bajo `/api/family/experience/*` respetando permisos
familiares (archivo ajeno = 404; música/documentos exigen su
servicio). Detalle en CHANGELOG 1.32.0.

Familia y permisos (1.31.0, schema v18): usuarios con espacios
personales/familiares, álbum compartido, permisos por
carpeta/álbum/servicio, invitaciones QR de un solo uso,
revocación por usuario/dispositivo, auditoría y cuotas. Adrian
sigue admin con sus datos intactos; un miembro solo accede a la
API acotada `/api/family/*` (legacy = 403). Fuera de casa: VPN
propia (Tailscale/WireGuard) sin abrir el router; sin relay.
Detalle en CHANGELOG 1.31.0.

Cómputo distribuido (1.30.0, schema v17): cola de trabajos del
clúster (miniaturas, duplicados, OCR con tesseract si está,
objetos con comando externo, integridad, transcodificación 720p)
con planificador por capacidad/batería/temperatura/Wi-Fi/horario,
lease+fencing+reintento y afinidad de datos; servicios bajo
demanda en cualquier nodo con migración verificada, standby y
failover. API en `/api/cluster/compute|jobs|services`. Detalle en
CHANGELOG 1.30.0.

Clúster doméstico (1.29.0, schema v16): varios nodos NestStore en
LAN como una sola biblioteca transparente; un nodo basta. Unión
escaneando con la app el QR imagen del nodo nuevo (código de un
solo uso), catálogo CRDT ligero con conflictos resolubles,
objetos SHA-256 con colocación ponderada y réplicas 1/2/3 con
reparación/rebalanceo/evacuación segura (sin borrar bytes),
lectura desde cualquier nodo y roles/salud/batería/temperatura
en `GET /api/cluster`. Detalle en CHANGELOG 1.29.0 y en la guía
de clúster de los entregables.

Índice timeline (1.28.0, sin cambio de schema):
`GET /api/timeline/index` (alias `/api/v1/timeline/index`,
autenticado, scope drive) devuelve el rango completo para el
scrubber en una agregación ligera:
`{ok,total,min_at,max_at,tz_offset_minutes,sections:[{year,month,
count,min_at,max_at,offset,cursor}]}` con secciones mes/año
descendentes (month 1-12), `offset` acumulado y `cursor` listo para
`GET /api/timeline?cursor=...` empezando exactamente en la sección
(cursor sintético sobre su `max_at`). Mismos filtros que la timeline
(`q`/`search`, `favorite`, `motion`, `type`, `folder_id`/`folder`,
`album_id`/`album`, `trashed`; solo vivos por defecto, ahora también
en `GET /api/timeline`), `limit`/`cursor` ignorados. Secciones en
UTC salvo `tz_offset_minutes` (offset fijo del cliente, sin DST).
ETag fuerte (SHA-256 del cuerpo) con `If-None-Match` -> 304 y
`Cache-Control: private, no-cache`.

Fotos en movimiento (1.27.0, schema v15): detección acotada del
MP4 embebido (XMP GCamera MotionPhoto/MicroVideo, Samsung SEF,
Oppo/realme) sin tocar el original; `is_motion`/`motion_offset`/
`motion_length`/`motion_duration_ms` en la API, backfill
idempotente al arrancar en segundo plano por SHA-256, detección
al completar subidas, `GET /api/files/{id}/motion` con Range
sobre el slice (`?download=1` adjunto), filtro `motion=1` y
término «motion»/«foto en movimiento» en lista/timeline/búsqueda,
columnas conservadas en backup y badge/reproducir en web.

Experiencia + idiomas (1.26.0, bloque 5): inicio por servicios y
búsqueda global agregada (`GET /api/experience/home`,
`/api/experience/search`, alias v1; archivos/servicios/notas/
documentos/música, solo lectura, notas sin arrancar el servicio),
catálogo ES/EN único (`GET /api/i18n`, `redmi_drive/i18n.py`) con
fallback español, `?lang=` > `Accept-Language`, formatos locales
de fecha/número/tamaño y plurales, errores con `error_localized`
aditivo, web con selector Sistema/Español/English persistente,
inicio por servicios, búsqueda global, contraste reforzado y
accesibilidad (skip-link, aria-live, foco visible, ≥48px, fuente
grande), página de invitado/compartido localizada. 401 sin
autenticar en experiencia/i18n. English: see `README.en.md`.


Fiabilidad (1.25.0, bloque 4, schema v14): copia externa guiada sin
forzar la primera y confirmación solo con evidencia
(SHA-256/tamaño/tipo), integridad periódica ligera
(objetos/BD/manifiestos, muestra rotativa), restauración ensayada
solo en temporal, salud batería/temperatura/almacenamiento con
alertas/recomendaciones, migración entre servidores verificada sin
secretos y expansión SD/USB como plan en seco (nunca mueve datos).
API `/api/reliability` (+v1) y web Fiabilidad; 401 sin autenticar.

Catálogo de servicios (1.24.0, bloque 3) e instalación guiada
(bloques 1-2) siguen abajo.

Identidad/migración de marca completa + instalación guiada para
cualquier móvil: constantes de marca centralizadas, textos
app/web/widget/notificaciones/docs NestStore, splash con degradado,
alias de compatibilidad permanentes (wire `redmi-drive`, mDNS
`_redmidrive._tcp`, QR `redmidrive://`, datos legacy reutilizados
sin mover) y asistentes servidor (`/setup`, `GET /api/v1/setup`,
`tools/setup_wizard.py`, `install.sh --wizard`) y cliente (primera
vez, deep-link `neststore://pair`, Ajustes → Asistente). El QR de
emparejamiento nunca lleva la frase maestra. Bootstrap idempotente
Termux/Linux sin asumir fabricante: detecta hardware, perfil,
almacenamiento, batería y red, con diagnóstico de compatibilidad y
recuperación. Datos, emparejamiento y `server_id` intactos.

`GET /health` anuncia de forma permanente `service="redmi-drive"`
(wire legacy) y `service_name="neststore"`, con `brand`,
`legacy_service`, ambos tipos mDNS (`_neststore._tcp` +
`_redmidrive._tcp`) y `server_id` intactos.


Bloque C2 (1.20.0, schema v12): Lugares EXIF opt-in explícito
(apagado por defecto, precisión reducida a 3 decimales ~111 m,
clusters por rejilla sin tiles online, desactivar borra todo; la
ubicación NO viaja en compartidos ni en backups —scrub/restore la
eliminan—), recetas de editor no destructivo validadas (el render
es del cliente y guarda versión/copia), sincronización selectiva
solo-descarga (pins por dispositivo carpeta/álbum, cuota dura,
Wi-Fi, manifiesto con excluidos por cuota) e invitados LAN
(token `rg1` hasheado, un álbum/carpeta, ver/subir/editar,
caducidad ≤30 días, revocación y auditoría; tampoco viajan en
backups ni se abre el router).


Análisis derivado local + observabilidad/escala (1.19.0, bloque C1,
schema v11): duplicados perceptuales dHash64 con umbral conservador
(grupos similares entre contenidos distintos, exactos aparte,
comparación visual y papelera lógica con keeper), OCR/etiquetas
calculados en el teléfono (ML Kit on-device, opt-in Wi-Fi/cargando)
e indexados aquí con FTS5 (reserva LIKE si el SQLite no lo trae),
etiquetas automáticas sugeridas editables separadas de las
manuales, panel de salud en `/api/diagnostics` (p50/p95 por ruta,
throughput/errores, espacio/cuota/BD/WAL, batería si el sistema la
expone o null honesto, progreso de análisis) y bench sintético 50k
(`tools/bench_50k.py`, temporal, con presupuestos). Jobs idempotentes
por (sha256, tipo, versión): `/api/analysis/status|pending|results`,
`/api/cleanup/similar`, `/api/files/{id}/analysis|auto-labels`.
Nada sale de la LAN y nada se autoborra.

Plataforma general + runtime de servicios ligeros (1.18.0, bloques
A+B): núcleo portable con perfiles low/medium/high por
RAM/CPU/almacenamiento/batería, adaptadores Termux/Android/Linux sin
rutas fijas, config declarativa sin secretos, contrato API v1
(`/api/v1/*`, alias `/api/*`), bootstrap/instalador idempotente
(`install.sh`, `tools/bootstrap.py`), emparejamiento QR/frase sin
secretos en el QR, migración/importación dry-run
(`tools/migrate_import.py`) y supervisor de servicios sin root:
manifiesto declarativo, directorio/puerto loopback/logs propios,
arranque bajo demanda por API/proxy `/svc/{id}/...`, parada idle,
health, backoff, dependencias y token por servicio fuera del
manifiesto. Drive (NestStore) es el servicio residente; el catálogo
actual es Notas, Voz, Asistente y Sensores. Música, Documentos y
Copias son funciones de NestStore sin proceso/índice propio, con
datos y concesiones legacy conservados.
No es Docker: sin root no hay namespaces/cgroups duros en Android;
proot/podman opcionales y no usados. Sin cambios de schema.

Servidor ligero para cualquier móvil antiguo con Termux (o Linux). Solo biblioteca estándar de Python;
Pillow es opcional para miniaturas/previews WebP de imágenes. Los derivados
de vídeo/PDF los genera el cliente Android y los sube por API (sin ffmpeg
en el servidor). El original nunca se recomprime de forma destructiva.

## Arquitectura PocketServer

PocketServer es la plataforma; **NestStore** es su servicio
residente preinstalado por defecto (id legacy `drive`). El resto
de servicios es configurable por manifiesto.

```text
server.py                  # shim compatible con supervisor/Termux:Boot
redmi_drive/
  app.py                   # composición y arranque
  config.py                # entorno, rutas, token/server_id persistentes
  db.py                    # SQLite + migraciones idempotentes
  errors.py                # errores de dominio -> HTTP
  auth.py                  # Bearer (master/dispositivo), scopes, rate limit, redacción logs
  validation.py            # nombres, rutas, booleanos, cursor
  image_info.py            # sniffing + dimensiones JPEG/PNG/WebP (stdlib)
  taken_at.py              # fuente/prioridad taken_at + parsers EXIF/MP4/PDF/nombre
  discovery.py             # mDNS _redmidrive._tcp + broadcast UDP
  portable.py              # núcleo: perfiles/capacidades/contratos/bootstrap
  analysis.py              # dHash64/grupos similares/FTS/labels ES (puro)
  runtime.py               # supervisor servicios ligeros sin root
  storage.py               # objetos por SHA-256 + derivados WebP
  repositories/            # SQL por entidad (base reutilizable)
  services/                # reglas de negocio CRUD
  http/
    router.py              # router mínimo reutilizable
    handlers.py            # traducción HTTP <-> servicios
    serializers.py         # filas -> JSON
    web.py                 # UI web separada
tools/
  publish_update.py        # publica APK como actualización
  restore_backup.py        # verifica/restaura paquetes incrementales
  backfill_taken_at.py     # backfill taken_at desde originales (lotes/dry-run)
  media_integration_test.py # integración temporal vídeo/PDF/derivados/Range
  album_themes_integration_test.py # integración temporal álbumes tematizados
  sharing_integration_test.py # integración temporal compartir LAN
tests/
  test_server.py           # unitarios + integración CRUD/compatibilidad
  test_backups_restore.py  # API de backups + restauración multipaquete
  test_derivatives.py      # derivados del cliente + backup/restore
  test_prototype_compat.py # test histórico del prototipo adaptado
  test_security.py         # dispositivos/scopes/rate limit/cabeceras/backup sin secretos
  test_bulk_trash.py       # bulk trash/restore/purge, refcount, idempotencia, auth
  test_albums_timeline.py  # álbumes, timeline taken_at, bulk-actions, EXIF, backup
  test_timeline_index.py   # índice timeline completo: secciones/cursor/filtros/ETag
  test_taken_at_backfill.py # taken_source, reconcile, parsers, backfill
  test_live_hashes.py      # live-hashes: vivos/verificación/backup/cursor/auth
  test_sharing.py          # compartir temporal LAN: token/ZIP/límites/backup
  test_album_themes.py     # álbumes tematizados: tema/portada/orden/backup
```

## Compatibilidad

Se mantienen los endpoints usados por la APK v1.1.0 y la web:
`GET /health` (service/server_id/version/service_type), `GET /api/stats`,
subida reanudable `POST/PATCH/GET /api/uploads...`, `complete` idempotente,
deduplicación por SHA-256, listado/descarga/miniatura/preview y backups.
La versión anunciada en `/health` es la del servidor (`1.35.2`).

## Seguridad y dispositivos (1.7.0)

### Modelo de confianza
- **Frase maestra** (`token.txt`/`DRIVE_TOKEN`): scopes `admin`+`drive`.
  Durante la transición sigue válida en la API normal y en la web, y es
  la única credencial que puede emparejar/listar/renombrar/revocar
  dispositivos. Desactivar la frase maestra en la API normal es un paso
  futuro: solo cuando **todos** los clientes estén emparejados con token
  de dispositivo (y la web tenga su propio emparejamiento); en 1.7.0
  **no** se desactiva.
- **Token de dispositivo**: `rd1.<device_id>.<secreto>` con secreto
  urlsafe de 32 bytes de entropía, scope solo `drive`. Se muestra **una
  sola vez** al emparejar; en BD solo va el SHA-256 del token completo
  (nunca en claro en BD, logs ni backups). Revocar es inmediato (el
  siguiente uso da `401`) e idempotente, sin afectar a otros dispositivos.
- **Solo `Authorization: Bearer …`**: ya no se aceptan tokens en query
  (`?token=`) ni en `X-Drive-Token` (se filtran a logs/historial). La web
  guarda la credencial en `sessionStorage` y descarga miniaturas,
  originales y backups con `fetch` + `Authorization` + blob/objectURL.
  Comparación en tiempo constante (master y hash), lookup por
  `device_id`, `last_used_at` con throttle de 60 s.
- Solo `GET /` y `GET /health` son públicos; todo lo demás (incluidas
  rutas desconocidas) exige credencial con scope suficiente. Token de
  dispositivo en ruta admin → `403` con `code=insufficient_scope`.
- **Rate limit** en memoria por IP sobre fallos de autenticación:
  20 fallos/5 min en la API normal y 10/5 min en rutas admin/pair
  (configurable con `DRIVE_AUTH_MAX_FAILURES`, `DRIVE_ADMIN_MAX_FAILURES`,
  `DRIVE_AUTH_WINDOW_SECONDS`, `DRIVE_AUTH_BLOCK_BASE_SECONDS`,
  `DRIVE_AUTH_BLOCK_MAX_SECONDS`). Al superar el límite, `429` con
  `Retry-After`; el bloqueo escala duplicando (60 s, 120 s, …) con tope
  de 1 h y un éxito limpia los contadores. Reloj inyectable
  (`build_app(config, clock=…)`) para tests.
- **Auditoría mínima** en `audit_log` (emparejar/renombrar/revocar,
  fallos y bloqueos de auth): evento, `device_id`, IP y código de
  detalle; nunca tokens, hashes ni la frase maestra. Los logs HTTP
  redactan query sensible y cualquier token `rd1.…`/`Bearer …`.
- **Cabeceras en todas las respuestas** (éxito, error, HEAD, archivos y
  Range): `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`,
  `Referrer-Policy: no-referrer`, CSP (`frame-ancestors 'none'`; la web
  permite solo su script/estilo inline y blobs) y
  `Cache-Control: no-store` en API, `/` y `/health`.
- **HTTP en LAN no cifra**: Bearer y contenido viajan en claro por la red
  local. El modelo asume LAN doméstica de confianza; no exponer el
  puerto a internet sin un túnel/VPN (p. ej. Tailscale) o TLS delante.

### API de dispositivos
- `POST /api/devices/pair` (solo admin) `{name}` →
  `201 {device:{id,name,scopes,created_at,last_used_at,revoked_at},
  token, token_type:"Bearer"}`; el token solo aparece en esta respuesta.
- `GET /api/devices` (solo admin) → `{devices:[…]}` sin hash ni token.
- `GET /api/devices/me` (dispositivo o master) →
  `{device, auth_kind:"device"|"master"}`; con master `device=null`.
- `PATCH /api/devices/me` `{name}` renombra el propio dispositivo;
  `PATCH /api/devices/{id}` `{name}` solo admin.
- `POST /api/devices/me/revoke` revoca el propio (con master es un
  no-op explícito: `revoked=false`); `POST /api/devices/{id}/revoke`
  solo admin. Idempotente (`already_revoked`, conserva el primer
  `revoked_at`); inexistente → `404 device_not_found`.
- La web incluye gestión de dispositivos (listar/emparejar/renombrar/
  revocar) usable con la frase maestra; con token de dispositivo lo
  indica en vez de fallar.

### Backups y credenciales
El snapshot `catalog.sqlite3` de cada paquete se exporta **sin**
`devices` ni `audit_log` (drop + `VACUUM`), así un paquete filtrado no
contiene hashes de tokens. `tools/restore_backup.py` además elimina
esas tablas si un paquete antiguo/ajeno las trae, para no resucitar
dispositivos revocados: tras restaurar hay que **reemparejar** cada
dispositivo con la frase maestra (que tampoco va en el backup).

## CRUD

### Archivos
- `GET /api/files?folder_id=&folder=&q=&favorite=&trashed=&cursor=&limit=&offset=`
  - `trashed=false` por defecto, `true` papelera, `all` todo.
  - Cursor opaco `next_cursor`; `limit/offset` sigue funcionando.
- `GET /api/files/{id}`
- `PATCH /api/files/{id}` con `{name, folder_id|folder, favorite}`
- `DELETE /api/files/{id}` mueve a papelera
- `POST /api/files/{id}/restore`
- `DELETE /api/files/{id}/purge` solo desde papelera. El objeto físico y los
  derivados se borran únicamente si ningún otro registro (vivo o en papelera)
  referencia el mismo SHA/objeto/ruta. Los paquetes de backup no se tocan.
- `GET /api/files/{id}/download|thumbnail|preview`: sirve el derivado
  (del servidor o del cliente) con `Content-Type` según su extensión;
  imagen sin derivado sirve el original; no-imagen sin derivado → `404`.
- `PUT /api/files/{id}/derivatives/thumbnail|preview` (ver abajo).
- Cada archivo expone además `trashed_age_seconds` (antigüedad en
  papelera al serializar; `null` si está vivo), junto a `deleted_at`,
  `trashed` y `size`: la papelera (`GET /api/files?trashed=true`)
  puede mostrar antigüedad y bytes por archivo sin cálculo de reloj.

### Hashes vivos para liberar espacio (1.11.0)

`GET /api/files/live-hashes?cursor=&limit=` (scope `drive`: token de
dispositivo o frase maestra; sin credencial `401`, credencial sin
scope drive `403 code=insufficient_scope`) para que el cliente sepa
qué contenido local puede borrar porque el servidor lo conserva:

```json
{"hashes":[{"sha256":"64hex","size":123,"favorite":false,
             "taken_at":1700000000,"backup_confirmed":false,
             "object_verified":true}],
 "next_cursor":"opaco-o-null"}
```

- Una entrada por `sha256` con al menos una fila viva
  (`deleted_at IS NULL`); un hash solo en papelera no aparece y la
  papelera no contamina los agregados. Sin ids, nombres, carpetas ni
  rutas. Entre copias deduplicadas vivas: `favorite` = alguna copia
  favorita, `taken_at` = máximo no nulo (`null` si ninguna lo
  conoce), `size` = tamaño registrado.
- Orden `sha256` ASC; `next_cursor` opaco (devolver tal cual,
  URL-encoded; `null` = fin; cursor inválido → `400
  code=invalid_cursor`; `cursor=` vacío = primera página). `limit`
  por defecto 500, acotado a [1, 1000] (fuera de rango se recorta,
  no entero → `400`). Paginación estable sin duplicados; un hash
  nuevo que ordene detrás del cursor se verá en el siguiente escaneo
  completo, no en el actual.
- `object_verified=true` solo si el sha256 es canónico (64 hex
  minúsculas), todas las copias vivas coinciden en `size` y algún
  objeto referenciado por una copia viva existe como archivo regular
  con exactamente ese tamaño en disco (un `stat` por ruta distinta
  de la página; no se lee el contenido ni se recalcula el hash, ya
  comprobado al subir y al crear backups). Si el objeto falta, es un
  directorio o su tamaño difiere, la entrada va con
  `object_verified=false`: el cliente **solo** debe liberar espacio
  por entradas verificadas.
- `backup_confirmed=true` si el hash viajó en un backup confirmado:
  alguna fila con ese sha256 (viva o en papelera) está en
  `backup_items` de un backup con `confirmed_at` no nulo, o alguna
  copia viva lleva `backed_up_at` (marca que solo pone la
  confirmación; cubre la purga posterior de la fila incluida, cuyo
  enlace `backup_items` desaparece). Un paquete creado/descargado
  sin confirmar no cuenta.
- Es una foto del instante de la consulta (índices parcial
  `idx_files_live_sha256` y `idx_backup_items_file`, sin cambio de
  schema v5): antes de borrar en local conviene revalidar con un
  escaneo reciente.

### Papelera en bloque (1.8.0)
Scope `drive`, igual que trash/restore/purge individual: vale el token
de dispositivo emparejado o la frase maestra (un token drive ya puede
purgar archivo a archivo, así que exigir admin solo en bloque no
añadiría protección y rompería el flujo del móvil emparejado). La
confirmación en la UI es la barrera contra accidentes; cada operación
con afectados queda en `audit_log` (`bulk_trash_all`,
`bulk_restore_all`, `bulk_purge_trash`: dispositivo, IP y conteos, sin
secretos). **Retención manual**: no hay auto-purga ni ajuste para
activarla; la papelera solo se vacía con el endpoint de purga.

- `GET /api/trash` → `{trashed_files, logical_bytes,
  trash_only_physical_bytes, oldest_deleted_at, newest_deleted_at,
  oldest_age_seconds, generated_at, retention:{auto_purge:false,
  mode:"manual"}}`. `trash_only_physical_bytes` = bytes de objetos
  cuyo SHA solo está en papelera (SHA distinto cuenta una vez): lo que
  vaciar liberaría en objetos, sin derivados.
- `POST /api/files/bulk/trash` mueve **todos** los archivos vivos a la
  papelera (`deleted_at=ahora`; los ya en papelera conservan su
  `deleted_at` original). No borra nada físico.
- `POST /api/files/bulk/restore` restaura **toda** la papelera.
- `POST /api/files/bulk/purge` vacía la papelera: borra definitivamente
  todos los registros en papelera. Paso separado y explícito de
  `bulk/trash`. Objetos/derivados se borran del disco solo si ningún
  archivo **vivo** referencia el mismo SHA o la misma ruta en
  cualquier columna (`object_path`/`thumb_path`/`preview_path`), así
  las copias deduplicadas vivas conservan su objeto y los derivados
  compartidos sobreviven; cada ruta distinta se borra y cuenta una
  vez. Solo desaparecen los enlaces `backup_items` de los purgados y
  el `file_id` de sus subidas: paquetes de backup, carpetas y
  dispositivos nunca se tocan.
- Cuerpo: vacío o `{"confirm": true}`. Cualquier otra cosa (filtros
  tipo `folder`/`ids`/`older_than_days`, `confirm:false`) → `400`
  con `code=bulk_filters_not_supported` y sin efecto, para que un
  cliente que crea estar acotando la operación no la aplique a todo.
- Transaccionales (`BEGIN IMMEDIATE` + lock de mutación compartido con
  dedup/complete de subidas, PUT de derivados y generación de
  derivados del servidor: ninguna subida puede completar a mitad de la
  operación ni re-referenciar un objeto entre el commit de la purga y
  su borrado físico) e idempotentes: repetir devuelve `200` con
  `affected_files=0`. Un fallo al borrar un archivo físico deja un
  huérfano en disco y se reporta en `physical_delete_failures` (el
  registro ya no existe; reintentar es un no-op).
- Respuestas `200` con conteos y bytes lógicos:
  - trash: `{action:"trash_all", affected_files, logical_bytes,
    trashed_at, live_files, live_logical_bytes, trashed_files,
    trashed_logical_bytes, already_trashed_files}`
  - restore: `{action:"restore_all", affected_files, logical_bytes,
    restored_at, live_files, live_logical_bytes, trashed_files,
    trashed_logical_bytes, already_live_files}`
  - purge: `{action:"purge_trash", affected_files, logical_bytes,
    purged_at, live_files, live_logical_bytes, trashed_files,
    trashed_logical_bytes, objects_deleted, derivatives_deleted,
    objects_retained, derivatives_retained, physical_bytes_freed,
    derivative_bytes_freed, total_bytes_freed,
    physical_delete_failures, physical_files_missing}`.
    `logical_bytes` suma los tamaños de los registros afectados
    (dedup cuenta por registro); `physical_bytes_freed` /
    `derivative_bytes_freed` son bytes reales liberados en disco.
- `GET /api/stats` añade `trashed_logical_bytes`,
  `trashed_only_physical_bytes`, `trashed_oldest_deleted_at`,
  `trashed_newest_deleted_at` y `trash_auto_purge:false`.
- La web incluye tarjeta «Papelera» (resumen con conteos/bytes/
  antigüedad y los tres botones con confirmación; vaciar avisa de que
  es definitivo) reutilizando estos endpoints.

### Carpetas
- `GET /api/folders?parent_id=` (`root` para raíz), con conteos
- `POST /api/folders` con `{name,parent_id}`, `{name,parent_path}` o `{path}`
- `GET /api/folders/{id}`
- `PATCH /api/folders/{id}` renombrar/mover; previene ciclos y actualiza
  rutas denormalizadas de descendientes y `files.folder` legacy.
- `DELETE /api/folders/{id}` solo si está vacía; si tiene contenido, `409`.

### Álbumes, timeline y bulk-actions (1.10.0)
Schema v4 (migración idempotente): `albums`, `album_files` y
`taken_at` (epoch s de captura, `null` si se desconoce) en
`files`/`uploads`, con índice de timeline sobre
`COALESCE(taken_at, created_at)`. Cada archivo serializa `taken_at`,
`timeline_at=COALESCE(taken_at,created_at)` y
`taken_source` (fuente real desde 1.10.1, ver abajo); el detalle
`GET /api/files/{id}`
añade `albums:[{id,name}]`. Scope `drive`; mutaciones auditadas sin
secretos.

- `GET /api/timeline?limit&cursor&q&favorite&type=image|video|audio|document|other`
  → `{files,next_cursor}`: solo vivos, orden `timeline_at DESC, id
  DESC`, cursor estable sobre `(timeline_at,id)`. `document` = PDF,
  `text/*`, msword y OOXML; `other` = el resto. `q` busca en
  nombre/carpeta.
- `GET /api/albums` → `{albums:[{id,name,created_at,updated_at,
  file_count,total_size,cover_file_id,auto_cover_file_id,latest_at,
  template,description,accent,cover_mode,chosen_cover_file_id,
  cover_is_chosen,sort_order}]}` (conteo/tamaño/latest solo vivos,
  agregados en una consulta; orden `updated_at DESC, name`).
  `POST /api/albums {name,template?,description?,accent?,
  sort_order?}` → `201 {album}` (nombre no vacío ≤128, duplicado
  case-insensitive → `409 code=album_exists`; cliente viejo con
  solo `{name}` sigue funcionando con tema legacy).
  `GET/PATCH /api/albums/{id}` (PATCH parcial: nombre y/o tema y/o
  `manual_order`; `{name}` renombra como siempre); `DELETE` →
  `{deleted:true,id,files_kept}` borra solo álbum+relaciones,
  nunca archivos.
- Álbumes tematizados (1.13.0, schema v7): `template`
  `viaje|familia|trabajo|minimal` (sugiere acento/orden al crear:
  viaje→oceano+cronológico, familia→atardecer+inverso,
  trabajo→default+nombre, minimal→default+inverso; editar solo la
  plantilla no reescribe acento/orden), `description` multilínea
  ≤500 (`null` limpia), `accent` = paleta Aurora validada
  `default|oceano|bosque|atardecer` (nunca color libre: contraste
  AA ya verificado en claro/oscuro), `cover_mode`
  `auto|chosen` con `chosen_cover_file_id` que debe ser miembro
  vivo al fijarlo (`400 code=invalid_cover` si no; al crear no hay
  miembros, así que la elegida se fija editando). `cover_file_id`
  es la efectiva: si la elegida sale del álbum o va a papelera se
  cae a la automática (vivo reciente con thumb/preview) sin perder
  la elección. `sort_order`
  `chronological|reverse_chronological|name|manual` (posición en
  `album_files.position`, backfill por incorporación; añadir va al
  final; `manual_order:[ids]` en PATCH reordena listados primero y
  conserva el resto). Valores inválidos → `400` con código
  `invalid_album_*`; migración idempotente con defectos legacy y
  saneado de valores ajenos.
- `GET /api/albums/{id}/files?limit&cursor&q&favorite&type&sort=` →
  `{files,next_cursor,album,sort_order}` en el orden guardado del
  álbum (o el `sort` pedido); cursor opaco ligado a cada orden
  (cursor de otro orden → `400 code=invalid_cursor`).
  `POST /api/albums/{id}/files {file_ids}` →
  `{album_id,added,already_present,skipped,total}` y
  `POST /api/albums/{id}/files/remove` →
  `{album_id,removed,not_present,total}`: idempotentes y
  transaccionales, lista de strings ≤500 deduplicada (`total` = ids
  únicos); inexistentes/papelera = `skipped` al añadir.
- `POST /api/files/bulk-actions {action,file_ids,folder_id?,
  album_id?,confirm?}` con `favorite|unfavorite|move|trash|
  add_to_album` → `{action,affected,skipped,total}`: solo vivos
  (papelera/inexistentes = `skipped`, `affected` = vivos procesados),
  `trash` exige `confirm=true`, `move` con `folder_id` null/ausente =
  raíz (carpeta inexistente `404`), `add_to_album` con álbum
  inexistente `404`. Nunca purga; no confundir con
  `/api/files/bulk/trash|restore|purge` (todo el catálogo).
- Subida con `taken_at` opcional: se guarda en la subida y pasa al
  archivo al completar y en dedup inmediato (sin declarar, la copia
  deduplicada hereda fecha y fuente de la almacenada). Numérico fuera
  de rango (<1990 o futuro >ahora+48h) se ignora a `null`; tipo no
  numérico → `400`. Al procesar derivados de una imagen cuya fuente
  sea mejorable, si hay Pillow se intenta EXIF (ver 1.10.1) sin
  sobrescribir una fuente de igual o mayor prioridad.
- La purga (individual y `bulk/purge`) borra explícitamente las
  relaciones `album_files` de los purgados. El manifest de backup
  añade `albums:[{id,name,template,description,accent,cover_mode,
  chosen_cover_file_id,sort_order,file_ids}]` (vivos, en el orden
  del álbum; tema y posiciones también en el snapshot) y
  `taken_at`/`taken_source` por
  archivo; los álbumes viajan en el snapshot del catálogo (el scrub
  sigue eliminando `devices`/`audit_log`/`shares`) y restore los conserva
  (`albums_restored` en el informe); paquetes antiguos sin álbumes
  restauran igual.

### Fecha de captura original: fuente, reconcile y backfill (1.10.1)
Schema v5 (migración idempotente, sin escaneo al migrar):
`taken_source` en `files`/`uploads`. Cada archivo (también en
timeline/álbumes) serializa la fuente real: `exif`, `mediastore`,
`container`, `pdf`, `date_modified` o `filename`; un `taken_at`
legacy sin fuente serializa `capture` y sin fecha, `upload`.
Prioridades: exif/mediastore 100 > container/pdf 90 >
date_modified 50 > filename 20 > upload/none 0 (capture legacy se
protege como 100). Una fuente solo sustituye a otra de prioridad
estrictamente menor; nunca se sobrescribe una >=. Rango válido en
todas las vías: 1990-01-01 UTC .. ahora+48h. Las subidas nuevas con
`taken_at` guardan fuente `mediastore` (también cliente viejo).

- `POST /api/files/taken-at/reconcile` (scope `drive`) con
  `{"items":[{"sha256":"64hex","taken_at":epoch,
  "source":"mediastore"|"date_modified"}]}`, máximo 500 items →
  `{matched,updated,skipped,unknown}` por item
  (matched+unknown=items, updated+skipped=matched). Se aplica a todas
  las filas del SHA (vivas y papelera). Fecha fuera de rango =
  `skipped`; errores estructurales (SHA mal formado, `taken_at` no
  entero, source no admitida, >500) → `400` sin efecto.
  Transaccional, idempotente y auditado con conteos.
- Backfill local: `python3 tools/backfill_taken_at.py [--dry-run]
  [--limit N] [--after-id ID] [--batch-size N] [--data-dir DIR]`
  escanea el catálogo en orden de id con cursor reanudable
  (`next_after_id`), agrupando por SHA-256 para parsear cada objeto
  una vez por lote, e imprime un informe JSON (total, con/sin fecha,
  por fuente, rango, actualizados, ejemplos). Idempotente; los
  originales nunca se modifican. Fuentes del original: EXIF
  `DateTimeOriginal`/`CreateDate`/`DateTime` con
  `OffsetTimeOriginal`/`OffsetTimeDigitized` si viene (Pillow; HEIC/
  WebP según la build instalada), contenedor MP4/MOV `mvhd`/`tkhd`
  (UTC, parseo stdlib acotado), PDF `CreationDate`/`xmp:CreateDate`
  (escaneo acotado cabeza+cola) y nombre conservador
  `IMG_/VID_/PXL_/Screenshot_/Screenshot-/MVIMG_` con fecha/hora
  completas y variantes claras. EXIF sin offset y la fecha del nombre
  se interpretan en la hora local del servidor (zona de
  Android/Termux en el móvil servidor); con offset, contenedor y PDF con
  zona son instantes absolutos. No lee la frase maestra ni tokens.

### Subidas
- `POST /api/uploads`, `GET/PATCH /api/uploads/{id}`,
  `POST /api/uploads/{id}/complete`. Cualquier tipo de archivo (PDF, ZIP,
  vídeo, audio, binarios): destino por `folder` (ruta, se crea) o por
  `folder_id` (carpeta existente; `null`/`"root"` = raíz). Validación:
  nombre saneado (sin rutas ni caracteres de control), MIME bien formado
  normalizado sin parámetros (malformado → `400`; ausente se adivina por
  extensión), tamaño ≥ 0 y coherente con el SHA-256 si ya existe, y cuota:
  si los bytes físicos nuevos (objetos distintos + subidas activas)
  superan `quota_bytes` → `413` con `code=quota_exceeded`. Deduplicar
  contenido ya almacenado no consume cuota. Derivados WebP del servidor
  solo para imágenes; vídeo/PDF reciben derivados del cliente (abajo) y
  sin ellos `thumbnail|preview` → `404`.
- Descargas de archivo/backup/APK aceptan un único `Range: bytes=a-b`
  (también `a-` y `-n`): respuesta `206` con `Content-Range` y
  `Accept-Ranges: bytes`; rango inválido/fuera → `416`. La autenticación
  es la misma que sin Range.
- `DELETE /api/uploads/{id}` cancela y limpia el temporal (no si completó)
- `POST /api/maintenance/uploads/cleanup` con `{max_age_seconds}` elimina solo
  subidas incompletas antiguas; nunca subidas recientes/activas.

### Derivados del cliente (vídeo/PDF/imagen)
El cliente genera la miniatura/preview (frame de vídeo, primera página de
PDF, backfill de imagen) y la sube; el servidor no usa ffmpeg ni render
de PDF:
- `PUT /api/files/{id}/derivatives/thumbnail` y `.../preview`,
  autenticado igual que el resto (`401` sin frase). Cuerpo: bytes crudos
  de imagen con `Content-Type: image/jpeg|image/webp|image/png` y
  cabecera opcional `X-Derivative-Sha256`.
- Solo para originales `video/*`, `application/pdf` o `image/*`
  (backfill); otro tipo → `415 derivative_not_allowed_for_type`.
  Archivo inexistente o en papelera → `404`.
- Límites: thumbnail ≤ 512 KiB y ≤ 1024 px por lado; preview ≤ 2 MiB y
  ≤ 2048 px. Exceso → `413` (`derivative_too_large` /
  `derivative_dimensions_too_large`). Tipo no soportado o magic bytes
  que no coinciden con el `Content-Type` → `415`
  (`unsupported_derivative_type` / `derivative_type_mismatch`). Hash
  declarado distinto → `422 derivative_hash_mismatch`; imagen corrupta
  o no parseable → `422 derivative_corrupt`.
- Validación de dimensiones con parseo stdlib de cabeceras
  JPEG/PNG/WebP (`image_info.py`); si Pillow está instalado se decodifica
  además para detectar corrupción más allá de la cabecera.
- Almacenamiento content-addressed en
  `derivatives/client/{sha256_original}-{kind}-{sha256_derivado}.{ext}`
  con escritura atómica; se actualizan `thumb_path`/`preview_path` de
  todas las filas vivas con el mismo SHA (comparten derivado), se limpia
  `derivative_error` y el derivado anterior se borra solo si ninguna
  fila lo referencia. Respuesta `200 {"file": {...}}` con
  `has_thumbnail`/`has_preview` actualizados.

### Autoactualización de la APK
- `GET /api/app-update` (autenticado): manifiesto publicado o `404`
  con `code=no_update`.
- `GET /api/app-update/download` (autenticado): APK en streaming con
  `Content-Type: application/vnd.android.package-archive`.
- El paquete vive en `DATA_DIR/updates/` (o `DRIVE_UPDATES_DIR`), fuera del
  catálogo de fotos. Solo se sirve el archivo referenciado por
  `manifest.json` con nombre seguro; tamaño y SHA-256 se validan al servir
  (con caché por mtime) y la APK verifica además paquete, versionCode mayor
  y certificado firmante idéntico antes de instalar.
- Publicar una versión:
  ```bash
  python3 tools/publish_update.py app.apk --data-dir ~/redmi-drive-data \
      --notes "Novedades" --min-server-version 1.3.0
  ```
  Con `aapt2` lee package/versionCode/versionName; sin él (Termux) pásalos
  con `--package/--version-code/--version-name`. La publicación copia el APK
  y escribe el manifiesto atómicamente.

### Backups y estado
- `GET /api/backups`, `POST /api/backups`, `GET /api/backups/{id}`
- `GET /api/backups/{id}/download`, `POST /api/backups/{id}/confirm`
- `GET /health`, `GET /api/stats`

Semántica incremental: cada paquete contiene solo los objetos de archivos
aún no confirmados como copiados fuera. **Hay que conservar todos los
paquetes confirmados, en orden**: restaurar exige la cadena completa
(el catálogo sale del último paquete y los objetos se acumulan).
Crear un paquete solo marca `backup_ready_at`; `backed_up_at` se marca al
confirmar, tras revalidar tamaño y SHA-256 del paquete en el servidor.
El paquete incluye además los derivados referenciados por los archivos
del paquete y todos los derivados del cliente (`derivatives/client/`)
referenciados por filas vivas —así un derivado añadido tras confirmar
su original entra en el siguiente paquete—, listados en el manifiesto
bajo `derivatives` con SHA-256/tamaño (y `thumbnail`/`preview` por
archivo). Los derivados WebP del servidor de imágenes ya respaldadas no
se repiten: al restaurar quedan anulados y la API sirve el original.

Cada backup expone además `status` (`ready` = sin confirmar y paquete en
disco, `missing` = sin confirmar y paquete ausente, `confirmed`),
`confirmed` y `package_available`. Un paquete confirmado puede borrarse
del servidor tras la copia externa: queda `status=confirmed` con
`package_available=false`.

Errores con `code` estable:
- `POST /api/backups` sin archivos pendientes → `409 no_unbacked_files`
  (no se crea un paquete vacío).
- `POST /api/backups` si ya hay un paquete `ready` íntegro que cubre
  exactamente los pendientes → `409 backup_already_ready` con el backup
  existente en `backup` (descargar/confirmar ese). Si llegaron archivos
  nuevos, se crea un paquete nuevo con todos los no confirmados
  (superconjunto). Un paquete ready ausente/corrupto no bloquea: se puede
  regenerar.
- Descarga sin paquete → `409 backup_package_missing`. La descarga OK
  lleva cabeceras `X-Backup-Id`, `X-Backup-SHA256` y `X-Backup-Size`.
- Confirmar es idempotente (`already_confirmed=true`, mismo
  `confirmed_at`). Si el paquete falta → `409 backup_package_missing`;
  si tamaño/hash no coinciden → `422 backup_package_corrupt`; en ambos
  casos no se marca ningún archivo.

#### Restauración
```bash
# Verificar sin escribir (integridad + cadena completa):
python3 tools/restore_backup.py pkg1.tar.gz pkg2.tar.gz --verify-only
# Restaurar a un directorio de datos nuevo, paquetes en orden:
python3 tools/restore_backup.py pkg1.tar.gz pkg2.tar.gz --dest ~/redmi-drive-data
```
La herramienta (solo stdlib, no necesita el servidor) verifica manifiesto,
SHA-256 de objetos y catálogo antes de escribir; rechaza traversal,
symlinks y entradas inesperadas; recrea
`objects/ derivatives/ uploads/ backups/ updates/ catalog.sqlite3`;
reescribe `object_path`, apunta thumb/preview a los derivados
restaurados (`derivatives/` o `derivatives/client/`, verificados por
hash) o los anula si no van en los paquetes —paquetes antiguos sin
`derivatives` restauran igual—, apunta `backups.package_path` a
destino, elimina subidas
incompletas y registra los paquetes aportados como confirmados. Si faltan
objetos de paquetes anteriores falla salvo `--allow-incomplete`. No
sobrescribe un destino no vacío salvo `--force`; `--copy-packages` copia
también los `.tar.gz` a `backups/`. La frase de paso y el `server_id` no
van en el backup: se crean al arrancar el servidor sobre el directorio
restaurado (o se conservan si se restaura con `--force` sobre ellos).
Tampoco van los dispositivos ni la auditoría, y si un paquete los trae
se eliminan al restaurar (ver «Backups y credenciales»): hay que
reemparejar cada dispositivo tras la restauración.

## Compartir temporal LAN (1.12.0)

Enlace de solo descarga para un archivo, carpeta (recursiva) o álbum,
válido solo en la red local: no abrir puertos del router ni exponerlo
a Internet. Cualquiera con el enlace dentro de la LAN puede descargar
hasta que caduque o se revoque.

- Gestión (scope `drive`, token de dispositivo o frase maestra):
  `POST /api/shares {target_type: file|folder|album, target_id,
  expires_in_seconds: 900|3600|86400, max_downloads: 1..100|null}` →
  `201 {share:{…, token, path:"/s/<token>", download_path}}`. El token
  (urlsafe, 32 bytes de entropía) solo aparece en esta respuesta; en
  BD va su SHA-256. Carpeta/álbum vacío → `400 share_empty`; ZIP por
  encima de 1000 archivos o 2 GiB → `413 share_too_large`.
- `GET /api/shares` lista los 50 recientes con estado
  (`active|expired|revoked|exhausted|target_missing`), conteos y
  caducidad, sin token ni hash. `POST /api/shares/{id}/revoke`
  revoca al instante (idempotente).
- Público con token: `GET /s/{token}` página mínima sin JavaScript
  (nombre, nº/tamaño, caducidad y botón; nunca lista el resto) y
  `GET /s/{token}/download`: archivo original con `Range`, o ZIP
  *stored* en streaming (sin compresión ni cargar en RAM) con nombres
  seguros sin traversal y duplicados renombrados `a (2).txt`. Cada
  GET de descarga cuenta contra el límite (también los Range);
  `HEAD` y ver la página no cuentan. Un Range inválido da `416` sin
  contar.
- Token inválido/caducado/revocado/agotado u objetivo borrado →
  `404 share_unavailable` genérico, sin distinguir el motivo.
  Intentos con token inválido: rate limit por IP (30/5 min, bloqueo
  escalado 60 s→1 h, `429` + `Retry-After`), separado del de auth.
  Cabeceras de seguridad y `Cache-Control: no-store` en `/s/…`;
  auditoría `share_create/share_download/share_revoke` sin token y
  logs HTTP con `/s/<redacted>`.
- Enviar el archivo a la papelera o borrar la carpeta/álbum revoca
  sus enlaces en la misma transacción; restaurar no los resucita.
  Mover archivos dentro/fuera de la carpeta o álbum cambia el ZIP
  (contenido vivo en el momento de descargar).
- Backups: los enlaces **no** viajan en el paquete (el snapshot
  elimina `shares` y `restore_backup.py` también si un paquete ajeno
  los trae): tras restaurar hay que crear enlaces nuevos. Ningún
  enlace activo resucita.
- Configuración opcional: `DRIVE_SHARE_MAX_FAILURES`,
  `DRIVE_SHARE_MAX_ZIP_FILES`, `DRIVE_SHARE_MAX_ZIP_BYTES`.


## Migración

Al arrancar, `db.migrate()` es idempotente:
- crea `folders` (id,parent_id,name,path,created_at,updated_at,deleted_at)
  con unicidad viva por padre/nombre y por ruta;
- añade `files.folder_id`, `files.favorite`, `files.updated_at` y
  `uploads.folder_id`;
- crea el árbol de carpetas desde `files.folder`/`uploads.folder` legacy y
  rellena `folder_id` sin borrar la columna legacy;
- crea `devices` (id,name,token_hash único,scopes,created_at,
  last_used_at,revoked_at) y `audit_log` (schema v3);
- crea `shares` (schema v6, 1.12.0): enlaces temporales con solo el
  SHA-256 del token, objetivo, caducidad, límite y revocación;
- crea índices y registra `schema_migrations` versiones 2 a 6.

No se toca `token.txt` ni `server-id.txt`.

## Ejecutar / probar

```bash
python3 server.py
python3 -m unittest discover -s tests -v
python3 tools/media_integration_test.py
python3 tests/test_prototype_compat.py
```

En Termux se sigue usando `run-termux.sh` + `start-server.sh` como antes.

## Rollback

Antes de desplegar se guardan copia del código anterior y snapshot de
`catalog.sqlite3`. Para volver: detener supervisor, restaurar código anterior
y, solo si la migración hubiera dañado el catálogo, restaurar el snapshot;
datos/objetos/frase/server_id no se mueven. Las versiones anteriores
ignoran las columnas y tablas nuevas (incluidas `devices`/`audit_log`),
así que normalmente basta restaurar el código; eso sí, una web antigua
que use `?token=` dejará de autenticar contra un servidor 1.7.0, y los
tokens de dispositivo no funcionarán contra un servidor anterior.
