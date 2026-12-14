# Guía beta y fiabilidad — PocketServer (NestStore v1.51.2 / servidor 1.35.2)

Para probar sin ser técnico y sin arriesgar fotos. Nada de esto
borra datos, abre el router, crea cuentas ni sube nada a internet.

## 1. Qué necesitas

- Un móvil antiguo como servidor (Android 10+ recomendado; vale
  también un Linux) enchufado y con Wi-Fi de casa.
- Tu móvil actual con la app NestStore, en la misma Wi-Fi.
- Opcional: un segundo móvil antiguo para probar el clúster, y un
  disco USB/PC para la copia externa cuando tú quieras.

Hardware variado a probar en beta (anota modelo/Android/RAM):
móvil servidor justo (2–4 GB RAM, 32–64 GB), móvil servidor
holgado, cliente Android reciente y cliente antiguo (Android 10),
Wi-Fi 2,4 GHz y 5 GHz, con y sin tarjeta SD. Si algo va lento o
falla, anota qué pantalla, qué pulsaste y el mensaje exacto;
no compartas tu frase maestra ni tokens con nadie.

## 2. Primera copia externa (guiada, sin forzar)

En la app: Ajustes → Almacenamiento y copias → Fiabilidad →
«Estado de fiabilidad». La copia externa es opcional y se puede
aplazar («Aplazar recordatorio 14 días»); hasta hacerla, lo no
respaldado vive solo en NestStore (el clúster no la sustituye).

1. Copias → crear paquete (en el servidor aún no es externa).
2. Descargarlo: la app verifica tamaño y SHA-256.
3. Copiarlo fuera (disco/PC/nube tuya) y comprobar que se abre allí.
4. Confirmar con la evidencia: sin SHA-256/tamaño exactos el
   servidor no confirma nada.
5. Opcional: «Ensayar restauración (temporal)» — verifica el
   paquete en una carpeta temporal, sin tocar tus datos.

Guarda **todos** los paquetes confirmados en orden: son
incrementales y la restauración los necesita todos.

## 3. Añadir un segundo nodo (prueba paso a paso)

1. Instala el servidor en el segundo móvil antiguo (guía de
   instalación) y déjalo enchufado en la misma Wi-Fi.
2. En la app, Ajustes → Clúster → añadir nodo: escanea el QR que
   muestra el servidor nuevo (o introduce su código).
3. Espera a que el mapa de nodos muestre 2 nodos sanos y el
   espacio total sumado. No tienes que mover fotos a mano.
4. Sube una foto de prueba y comprueba que se ve en la galería.
5. Apaga (o desconecta el Wi-Fi de) un nodo y comprueba que la
   biblioteca replicada se sigue viendo desde el otro.
6. Vuelve a encenderlo: la reparación/rebalanceo es automático.
7. Para quitarlo definitivamente, usa «evacuar/retirar» en la app
   y espera a que termine antes de apagarlo: sus objetos se
   copian a los demás nodos. Con un solo nodo todo sigue igual.

## 4. Restaurar / migrar a un solo nodo

- Ensayo: Fiabilidad → «Ensayar restauración (temporal)».
- Restauración real: servidor nuevo vacío +
  `python3 tools/restore_backup.py paquete1.tar.gz paquete2.tar.gz --dest ~/neststore-data`
  (primero con `--verify-only`). Luego arranca, comprueba la
  galería y re-empareja tus dispositivos con la frase maestra
  nueva. El servidor viejo no se borra en ningún paso automático.
- Migración verificada: Fiabilidad → «Manifiesto de migración
  (sin secretos)» y verificación en destino antes de cambiar.

## 5. Publicación (estado honesto)

- **Licencia: Apache-2.0** (ver `LICENSE`/`NOTICE`)
  (compatible con AndroidX/OkHttp, concesión de patentes), con
  MIT y AGPL-3.0 como alternativas. No está impuesta: hasta
  elegirla rigen los derechos por defecto y no es open source.
- **Remoto Git: ninguno.** No se ha subido nada ni creado cuentas.
- **Firma release: preparada** con keystore externo fuera del
  repositorio (variables `NESTSTORE_*`); sin keystore no hay
  APK/AAB publicable, y cambiar de firma impediría actualizar
  instalaciones firmadas con otra clave.
- Verifica siempre el `SHA256SUMS` de cada release local antes
  de instalar.

## 6. Límites

LAN en HTTP sin cifrar (red doméstica de confianza; fuera de casa,
tu VPN, nunca abrir el router a pelo). Personas es marcado manual
opt-in sin reconocimiento facial. La copia externa sigue siendo
responsabilidad tuya: NestStore la guía y la verifica, no la fuerza.
