# shared/

Contrato común app ↔ servidor. No hay código compartido ejecutable:
la app es Kotlin y el servidor Python (solo stdlib); lo que se
comparte es el contrato.

- `versions.json`: versiones y compatibilidad (verificado por
  `scripts/check-versions.py` contra las fuentes de verdad).
- `api-contract.md`: resumen del contrato HTTP v1 y del
  emparejamiento QR/frase.
- Los tokens de tema Aurora viven en
  `app/app/src/main/assets/theme-tokens.csv` (los consume la app;
  el servidor guarda solo el nombre de paleta).
- Catálogos i18n ES/EN: `server/redmi_drive/i18n.py` y
  `app/.../i18n/I18n.kt` + `values-es`/`values-en`, con fallback
  español clave a clave.
