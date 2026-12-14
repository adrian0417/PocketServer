# Seguridad / Security

## Modelo de amenaza

Red doméstica de confianza, sin abrir el router. El servidor
escucha en la LAN por HTTP sin cifrar en tránsito; los servicios
ligeros escuchan solo en loopback tras el proxy autenticado. No
expongas el puerto a internet sin VPN/TLS delante: ese escenario
está fuera del modelo soportado.

## Controles existentes

- Frase maestra = administración/emparejamiento; tokens por
  dispositivo revocables, hasheados SHA-256 en servidor, Bearer
  únicamente (nunca token en query), comparación en tiempo
  constante y rate limiting de autenticación por IP.
- QR de emparejamiento sin secreto; el cliente verifica `/health`
  y fija el `server_id` antes de enviar credenciales.
- Cabeceras de seguridad, auditoría sin secretos, copias que
  excluyen tokens/dispositivos, borrado lógico antes que purga y
  confirmación reforzada para acciones destructivas.
- Secretos fuera del repo: frase, tokens y keystore de firma
  viven fuera; `scripts/scan-secrets.sh` debe pasar antes de
  publicar. La firma Android usa keystore externo
  (`app/keystore.properties.example`).
- Servicios sin root: directorio/puerto/token propios, pero sin
  namespaces/cgroups duros; un servicio malicioso corre con el
  mismo usuario del SO. Instala solo manifiestos de confianza.

## Reportar una vulnerabilidad

Hasta que exista remoto público, reporta en privado al autor por
el canal que te haya dado el código; no publiques el detalle antes
de que haya corrección. Cuando haya remoto, este archivo indicará
el canal (p. ej. security advisories del forge). Incluye versión
de app/servidor, pasos de reproducción sin datos personales y el
impacto que observas. No incluyas tu frase maestra ni tokens.

English summary: trusted-LAN threat model, plain HTTP on the LAN,
revocable hashed device tokens, secret-free pairing QR, secrets
never in the repo. Report vulnerabilities privately to the author
until a public remote exists; never include your passphrase.
