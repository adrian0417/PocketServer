# Contrato API v1 (resumen)

- Prefijo estable `/api/v1/*`; `/api/*` es alias del mismo contrato.
- Público: `GET /` (web LAN), `GET /setup` (asistente/QR sin
  secreto) y `GET /health` (`service` legacy, `service_name=
  neststore`, `server_id`, `version`, perfil). Todo lo demás exige
  `Authorization: Bearer …` (nunca token en query) y devuelve 401
  sin credencial. Frase maestra = scopes admin+drive; token de
  dispositivo = solo drive, revocable, hasheado en servidor.
- Emparejamiento: QR `neststore://pair?v=1&server_id=…&url=…`
  (alias legacy `redmidrive://pair`) **sin secreto**. El cliente
  verifica `/health`, fija `server_id` y pide la frase maestra una
  sola vez para crear su token.
- Descubrimiento LAN: mDNS `_neststore._tcp.local` + alias legacy
  `_redmidrive._tcp.local`, broadcast UDP 45847 y escaneo de
  subred como último recurso.
- Subidas reanudables por chunks con SHA-256 y deduplicación;
  objetos direccionados por hash; derivados (miniaturas/previews)
  generados en el cliente para vídeo/PDF.
- Servicios ligeros: catálogo `/api/v1/services`, proxy
  autenticado `/svc/{id}/...`; cada servicio escucha solo en
  loopback con token propio. Inicio/búsqueda global:
  `/api/v1/experience/home`, `/api/v1/experience/search`;
  idiomas: `/api/v1/i18n` (`?lang=` manda sobre `Accept-Language`).
- Compatibilidad: un cliente nuevo fija `server_id` tras `/health`
  antes de enviar credenciales; clientes antiguos siguen en
  `/api/*` y con los alias legacy.

Detalle completo: `server/README.md` y `app/README.md`.
