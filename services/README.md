# services/

Servicios ligeros que PocketServer puede alojar junto a
NestStore (servicio por defecto), sin
root y sin Docker: cada uno con manifiesto declarativo, directorio
de datos/logs propio, puerto loopback, token por servicio fuera del
manifiesto, arranque bajo demanda y parada por inactividad.
NestStore es el servicio residente preinstalado; el resto se
instala/configura y arranca al consultarlo.

Catálogo builtin (código canónico en `server/examples/`, para no
duplicar lógica; el tarball del servidor los incluye ahí):

| Servicio | Entrada | Qué hace |
|---|---|---|
| Notas | `examples/notes_service.py` | Notas de texto propias |
| Música | `examples/musica_service.py` | Índice de audio + streaming vía Drive |
| Documentos | `examples/documentos_service.py` | Buscar/abrir documentos vía Drive |
| Sensores | `examples/sensores_service.py` | Batería/temperatura/almacenamiento si el SO los expone |
| Copias | `examples/copias_service.py` | Estado de copias, solo lectura |

Base común: `examples/service_common.py` (auth Bearer por servicio,
snapshot acotado de solo lectura; nunca frase maestra ni BD).

- `notas/service.json.example`: manifiesto editable de ejemplo.
  Al instalar, el bootstrap deja una copia en
  `<data-dir>/services/notas/service.json` (id `notas-ejemplo`).

Añadir un servicio: crea `<data-dir>/services/<id>/service.json`
con `id`, `command` (argv, sin shell; placeholders `{python}`,
`{root}`, `{data}`), `on_demand`, `idle_stop_seconds`,
`health_path` y permisos. Sin secretos en el manifiesto: se
rechazan. Límites honestos: sin root no hay namespaces/cgroups
duros en Android; presupuestos RAM/CPU orientativos (ver
`docs/instalacion.md`). Instala solo manifiestos de confianza.
