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
| Voz | `examples/voz_service.py` | TTS por el altavoz del servidor + efectos sintetizados `[ding]`, `[applause]`, 🔔… |
| Asistente | `examples/asistente_service.py` | LLM local Qwen3-0.6B Q4_K_M con llama.cpp, bajo demanda |
| Sensores | `examples/sensores_service.py` | Batería/temperatura/almacenamiento si el SO los expone |

Música, Documentos y Copias ya no son servicios separados: son
funciones de NestStore (reproductor/visor y pantalla de copias), sin
duplicar un proceso índice/estado. Sus datos y concesiones
familiares legacy se conservan.

Base común: `examples/service_common.py` (auth Bearer por servicio,
nunca frase maestra ni BD).

Notas (API): `GET/POST /svc/notas/notes` y
`GET/PUT/PATCH/DELETE /svc/notas/notes/{id}`, con `created_at` y
`updated_at`. Límites explícitos sin truncado silencioso: 2000
caracteres por nota y 500 notas (superarlos devuelve 413/409). Los
ids no se reutilizan tras borrar.

Un manifiesto `notas-ejemplo` de instalaciones antiguas (copia del
ejemplo que el bootstrap ya no crea) se ignora en el catálogo
conservando su manifiesto, datos y concesiones en disco; el Notas
real es el del catálogo builtin.

Añadir un servicio: crea `<data-dir>/services/<id>/service.json`
con `id`, `command` (argv, sin shell; placeholders `{python}`,
`{root}`, `{data}`), `on_demand`, `idle_stop_seconds`,
`health_path` y permisos. Sin secretos en el manifiesto: se
rechazan. Límites honestos: sin root no hay namespaces/cgroups
duros en Android; presupuestos RAM/CPU orientativos (ver
`docs/instalacion.md`). Instala solo manifiestos de confianza.

## Voz y Asistente: dependencias en Termux

```sh
pkg install espeak pulseaudio llama-cpp
```

- Voz: eSpeak NG (GPL-3.0+) genera WAV y PulseAudio/OpenSL ES lo
  reproduce en el servidor. Efectos sintetizados en el propio
  código (CC0): `[ding]` 🔔, `[applause]` 👏, `[drum]` 🥁,
  `[fanfare]` 🎺, `[alarm]` ⏰, `[boom]` 💥, `[rain]` 🌧️,
  `[success]` ✅, `[error]` ❌, `[pause]` ⏸️.
- Asistente: Qwen3-0.6B Q4_K_M (Apache-2.0, 462 MiB, SHA-256
  verificado al descargar) con llama.cpp (MIT). Medido en Redmi
  10C (4 hilos, ctx 1024): 38,7 tok/s de prefill y 20,8 tok/s de
  generación. Una inferencia cada vez, salida ≤192 tokens y parada
  por inactividad; el modelo no va en el repo.
