# Contribuir / Contributing

- App y servidor se versionan por separado (SemVer, ver
  `docs/publicacion.md`); actualiza `VERSION`,
  `shared/versions.json` y el changelog en el mismo cambio.
- Antes de proponer: `scripts/test.sh` en verde (y `--app` si
  tocas la app). Sin secretos, datos ni builds en el commit:
  `scripts/scan-secrets.sh` debe pasar. No incluyas IPs, nombres
  ni datos de tu instalación en código, tests o capturas.
- Migraciones de schema idempotentes y aditivas; API nueva bajo
  `/api/v1` sin romper clientes anteriores; identificadores legacy
  (`es.redmidrive.app`, `redmi_drive`, alias mDNS/QR) no se
  renombran sin plan de migración.
- Estructuras reutilizables y ligeras (DRY/KISS): nada de lógica
  duplicada entre app/web/servidor si puede vivir en un catálogo o
  servicio común. Textos nuevos en español e inglés (catálogos
  i18n), con fallback español.
- Licencia **Apache-2.0** (ver `LICENSE` y `NOTICE`): al enviar
  una contribución aceptas licenciarla bajo Apache-2.0, salvo que
  indiques expresamente lo contrario. No se pide CLA.
