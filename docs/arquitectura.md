# Arquitectura PocketServer

PocketServer es la plataforma; **NestStore** es su servicio
residente preinstalado por defecto (id legacy `drive`). El resto
de servicios es configurable por manifiesto.

```text
app/       Cliente Android (Kotlin, Gradle estándar, minSdk 29)
  app/       módulo Android (es.redmidrive.app, legacy permanente)
  tools/     build manual sin daemon Gradle + integración
server/    Servidor Python stdlib (Termux/Linux)
  redmi_drive/  config/db/auth/discovery/portable/runtime/i18n,
                repositories/, services/, http/
  examples/  servicios builtin del catálogo (notas/música/
             documentos/sensores/copias + base común)
  tools/     bootstrap, setup wizard, restore, publish_update
services/  Catálogo/manifiestos de servicios ligeros (sin duplicar
           el código builtin, que vive en server/examples/)
shared/    Contrato API v1 y versiones
scripts/   build/test/package/healthcheck/escaneo
docs/      esta documentación
```

Principios: DRY/KISS, estructuras reutilizables, funcionalidad
antes que adorno, nada sale de la LAN, borrado lógico antes que
purga, y ningún secreto en el repo (frase, tokens y keystore viven
fuera; el QR no lleva secretos). El servidor Drive es el servicio
residente; el resto arranca al consultarlo y para por inactividad,
cada uno con datos/logs/puerto loopback/token propios. Sin root no
hay aislamiento tipo contenedor real: presupuestos RAM/CPU son
orientativos. Identificadores legacy se conservan como alias de
compatibilidad permanentes.
