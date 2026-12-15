"""Web UI kept separate from HTTP routing/services.

Security notes: the credential (master passphrase or device token)
lives only in sessionStorage (gone when the tab closes) and travels
only in the Authorization header. Thumbnails/downloads are fetched
with that header and shown via blob objectURLs, so no token ever
appears in a URL, browser history or server log. Device management
(pair/list/rename/revoke) needs the master passphrase; with a device
token the section explains that instead of failing obscurely.
"""

INDEX_HTML = r"""<!doctype html>
<html lang="es">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>NestStore</title>
<style>
:root{color-scheme:dark light;font-family:system-ui,sans-serif;
--bg:#101418;--card:#1a2129;--border:#2b3542;--text:#eef2f5;
--muted:#9fb0c0;--accent:#2f81f7;--item:#151b23}
body[data-theme="oceano"]{--bg:#07131c;--card:#0d2233;--accent:#1f9dcc;--border:#17425c;--item:#0a1a28}
body[data-theme="bosque"]{--bg:#0c1710;--card:#14241a;--accent:#3fae62;--border:#24402e;--item:#101d14}
body[data-theme="atardecer"]{--bg:#1c110c;--card:#2a1a12;--accent:#e07840;--border:#4a2c1c;--item:#221410}
body[data-theme="claro"]{color-scheme:light;--bg:#f4f6f8;--card:#ffffff;
--border:#d4dce3;--text:#17202a;--muted:#52616e;--item:#eef2f5}
body{margin:0;background:var(--bg);color:var(--text)}
main{max-width:1100px;margin:auto;padding:20px}
header{display:flex;justify-content:space-between;gap:16px;align-items:center;flex-wrap:wrap}
.card{background:var(--card);border:1px solid var(--border);border-radius:16px;padding:16px;margin:16px 0}
button,input,select{font:inherit;min-height:48px;border-radius:10px;padding:10px 14px}
button{background:var(--accent);color:white;border:0;cursor:pointer}
button.danger{background:#b62324}button.secondary{background:#394656}
input{background:#0d1117;color:inherit;border:1px solid #394656}
.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(170px,1fr));gap:14px}
.item{background:var(--item);border-radius:14px;overflow:hidden;border:1px solid var(--border)}
.item img{width:100%;height:150px;object-fit:cover;display:block;background:#222}
.meta{padding:10px;font-size:.9rem;overflow-wrap:anywhere}
.muted{color:var(--muted)}progress{width:100%;height:18px}
.badge{display:inline-block;background:var(--accent);color:#fff;
border-radius:999px;padding:2px 10px;font-size:.8rem;font-weight:600}
#motionPlayer video{width:100%;max-height:70vh;background:#000;
border-radius:14px}
.row{display:flex;gap:10px;flex-wrap:wrap;align-items:center}
.device{display:flex;gap:10px;flex-wrap:wrap;align-items:center;padding:8px 0;border-top:1px solid #2b3542}
code{overflow-wrap:anywhere}#pairToken{width:min(640px,100%)}
:focus-visible{outline:3px solid var(--accent);outline-offset:2px}
@media (prefers-reduced-motion:reduce){*{transition:none!important}}
body[data-contrast="high"]{--bg:#000;--card:#000;--border:#fff;
--text:#fff;--muted:#e8e8e8;--accent:#66aaff;--item:#111}
body[data-contrast="high"] button.secondary{background:#222;
border:2px solid #fff}
.skip{position:absolute;left:-9999px}.skip:focus{left:12px;top:12px;
background:var(--accent);color:#fff;padding:12px;z-index:9}
.svc{display:flex;gap:10px;flex-wrap:wrap;align-items:center;
padding:10px 0;border-top:1px solid var(--border);overflow-wrap:anywhere}
.svc b{overflow-wrap:anywhere}h2,button{overflow-wrap:anywhere}
@media (max-width:520px){main{padding:12px}button,input,select{max-width:100%}}
</style>
</head>
<body><a class="skip" href="#experience" data-i18n="nav.home">Inicio</a><main>
<header><div><h1>NestStore</h1><div class="muted" data-i18n="web.subtitle">Servidor doméstico · frase maestra o token de dispositivo</div></div>
<div class="row"><input id="token" type="password" autocomplete="off"
 placeholder="Frase maestra o token rd1.…"><button id="saveToken" data-i18n="action.save">Guardar</button>
<button id="clearToken" class="secondary" data-i18n="action.forget">Olvidar</button>
<label><span data-i18n="language.title">Idioma</span>
<select id="langSel" aria-label="Language / Idioma">
<option value="system" data-i18n="language.system">Sistema</option>
<option value="es">Español</option><option value="en">English</option>
</select></label>
<button id="contrastBtn" class="secondary" aria-pressed="false"
 data-i18n="a11y.high_contrast">Contraste reforzado</button>
</div></header>

<section class="card" id="experience" aria-labelledby="expTitle">
<h2 id="expTitle" data-i18n="home.title">Inicio por servicios</h2>
<div class="muted" data-i18n="home.subtitle">Tus servicios domésticos, en este móvil servidor</div>
<h3 data-i18n="home.quick_actions">Acciones rápidas</h3>
<div class="row" id="quickActions" role="group" aria-label="Quick actions"></div>
<h3 data-i18n="home.services">Servicios</h3>
<div id="expServices" aria-live="polite"><span data-i18n="web.loading">Cargando…</span></div>
<h3 data-i18n="search.global">Búsqueda global</h3>
<div class="muted" data-i18n="search.hint">Archivos, servicios, notas, documentos y música</div>
<div class="row"><label><span data-i18n="action.search">Buscar</span>
<input id="globalQ" type="search" data-i18n-placeholder="search.placeholder"
 placeholder="Buscar en todo NestStore…"></label>
<button id="doGlobalSearch" data-i18n="action.search">Buscar</button></div>
<div id="globalResults" class="muted" aria-live="polite"></div>
<div class="muted"><span data-i18n="a11y.title">Accesibilidad</span>:
<span data-i18n="a11y.help">TalkBack en acciones, fuente grande respetada y contraste reforzado opcional.</span></div>
</section>

<section class="card"><h2 data-i18n="web.state">Estado</h2><div id="stats">Cargando…</div>
<progress id="quota" max="1" value="0"></progress>
<div class="row"><button id="refresh" data-i18n="action.refresh">Actualizar</button>
<button id="makeBackup">Preparar paquete de backup</button></div>
<div id="backup"></div></section>

<section class="card"><h2 data-i18n="web.trash">Papelera</h2>
<div id="trashSummary" class="muted">Cargando…</div>
<div class="muted">Sin borrado automático: la papelera solo se vacía con
el botón de vaciar. Mover todo a la papelera no borra nada físico y se
puede deshacer restaurando todo; vaciar sí borra definitivamente los
objetos que ningún archivo vivo referencia. Las carpetas, los backups
y los dispositivos no se tocan.</div>
<div class="row"><button id="trashAll" class="secondary">Mover todo a la papelera</button>
<button id="restoreAll" class="secondary">Restaurar todo</button>
<button id="purgeTrash" class="danger">Vaciar papelera</button></div>
<div id="trashResult"></div></section>

<section class="card"><h2 data-i18n="web.devices">Dispositivos</h2>
<div class="muted">Emparejar, listar, renombrar y revocar dispositivos requiere
la frase maestra. El token de un dispositivo se muestra una sola vez al
emparejarlo; guárdalo en ese dispositivo.</div>
<div class="row"><input id="deviceName" placeholder="Nombre del dispositivo">
<button id="pairDevice">Emparejar dispositivo</button>
<button id="loadDevices" class="secondary">Listar</button></div>
<div id="pairResult"></div><div id="devices"></div></section>

<section class="card"><h2 data-i18n="web.platform_services">Plataforma y servicios</h2>
<div class="muted">Perfil según RAM/CPU/espacio/batería y catálogo de
servicios ligeros sin root: cada uno en su directorio y puerto de
loopback, arranque bajo demanda y parada por inactividad. Acceso solo
por este proxy autenticado en la LAN; sin abrir el router.</div>
<div id="platform" class="muted">Cargando…</div>
<div id="services"></div>
<div class="row"><button id="loadServices" class="secondary">Actualizar catálogo</button></div></section>

<section class="card"><h2 data-i18n="web.upload">Subir archivos</h2>
<input id="folder" placeholder="Carpeta opcional">
<input id="files" type="file" multiple>
<button id="uploadFiles">Subir por fragmentos</button>
<div id="uploadStatus"></div></section>


<section class="card"><h2 data-i18n="web.search">Buscar</h2>
<div class="row"><label>Texto <input id="searchQ" type="search"
 placeholder="nombre, OCR, etiqueta…"></label>
<button id="doSearch" data-i18n="action.search">Buscar</button>
<label>Tema <select id="themeSel" aria-label="Tema visual">
<option value="">Predeterminada</option><option value="oceano">Océano</option>
<option value="bosque">Bosque</option><option value="atardecer">Atardecer</option>
<option value="claro">Claro</option></select></label></div>
<div id="searchResults" class="muted">Busca en nombre, texto OCR y etiquetas.</div></section>

<section class="card"><h2 data-i18n="web.timeline">Cronología</h2>
<div class="row"><button id="loadTimeline" class="secondary">Cargar timeline</button></div>
<div id="timeline" class="muted">Por fecha de captura (o de subida si no hay).</div></section>

<section class="card"><h2 data-i18n="web.albums">Álbumes</h2>
<div class="row"><button id="loadAlbums" class="secondary">Cargar álbumes</button></div>
<div id="albums" class="muted"></div></section>

<section class="card"><h2 data-i18n="web.sharing">Compartir (LAN temporal)</h2>
<div class="muted">Enlaces con caducidad y revocación; solo red local,
sin abrir el router. El token se muestra una vez.</div>
<div class="row"><button id="loadShares" class="secondary">Ver enlaces</button></div>
<div id="shares" class="muted"></div></section>

<section class="card"><h2 data-i18n="web.duplicates">Duplicados y similares</h2>
<div class="muted">Solo propuesta: nada se borra desde aquí; la
papelera lógica exige confirmación en la app tras comparar.</div>
<div class="row"><button id="loadDupes" class="secondary">Revisar</button></div>
<div id="dupes" class="muted"></div></section>

<section class="card"><h2 data-i18n="web.encrypted_backup">Copia cifrada y programada</h2>
<div class="muted">La frase de backup no se almacena: sin ella el
paquete .rdbk es irrecuperable. Programar crea el paquete en el
El servidor; no es copia externa hasta descargarlo fuera y confirmar.</div>
<div id="schedule" class="muted">Cargando…</div>
<div class="row"><label><input type="checkbox" id="schedEnabled"> Programar</label>
<label>Cada <input id="schedDays" type="number" min="1" max="90" value="7" size="3"> días</label>
<button id="saveSchedule" class="secondary">Guardar programación</button>
<button id="loadSchedule" class="secondary">Estado</button></div>
<div class="row"><input id="backupPass" type="password" autocomplete="new-password"
 placeholder="Frase de backup (mín. 12, no se guarda)">
<button id="encryptReady">Cifrar paquete listo</button>
<button id="dryRun" class="secondary">Restauración guiada (dry-run)</button></div>
<div id="backupC3" class="muted"></div></section>

<section class="card"><h2 data-i18n="web.reliability">Fiabilidad</h2>
<div class="muted">Copia externa guiada sin forzar la primera (confirmar
exige evidencia: SHA-256/tamaño de la copia ya fuera), integridad
periódica de objetos/BD/manifiestos, ensayo de restauración solo en
temporal, salud del móvil servidor, migración verificada sin secretos
y expansión SD/USB como plan (nada se mueve solo).</div>
<div id="reliability" class="muted">Cargando…</div>
<div class="row"><button id="loadReliability" class="secondary">Estado de fiabilidad</button>
<button id="runIntegrity" class="secondary">Integridad (muestra)</button>
<button id="runIntegrityFull" class="secondary">Integridad completa</button>
<button id="snoozeExternal" class="secondary">Aplazar recordatorio 14 días</button></div>
<div class="row"><button id="rehearseRestore" class="secondary">Ensayar restauración del paquete listo</button>
<button id="migrationExport" class="secondary">Manifiesto de migración</button>
<button id="expansionPlan" class="secondary">Plan de expansión SD/USB</button></div>
<div id="reliabilityResult" class="muted"></div></section>

<section class="card"><h2 data-i18n="web.guests">Invitados LAN</h2>
<div class="muted">Token acotado a una carpeta o álbum, con caducidad
y revocación. Un invitado puede ver su alcance pegando su token rg1
abajo; no accede al resto de la API.</div>
<div class="row"><button id="loadGuests" class="secondary">Ver invitados</button></div>
<div id="guests" class="muted"></div>
<div class="row"><input id="guestToken" type="password" autocomplete="off"
 placeholder="Token de invitado rg1.…">
<button id="guestView" class="secondary">Ver como invitado</button></div>
<div id="guestFiles" class="muted" aria-live="polite"></div></section>

<section class="card"><h2 data-i18n="web.people">Personas</h2>
<div id="people" class="muted">Cargando…</div>
<div class="row"><button id="peopleErase" class="secondary">Borrar datos de personas</button></div></section>

<section><h2 data-i18n="web.gallery">Galería y archivos</h2>
<div id="motionPlayer" aria-live="polite"></div>
<div id="grid" class="grid"></div></section>
</main>
<script>
const $=id=>document.getElementById(id);
// sessionStorage only: the credential dies with the tab. Purge any
// token an older version of this page left in localStorage.
try{localStorage.removeItem('driveToken')}catch(e){}
$('token').value=sessionStorage.getItem('driveToken')||'';
function token(){return $('token').value.trim()}
function saveToken(){sessionStorage.setItem('driveToken',token());loadAll();loadDevices();loadServices()}
function clearToken(){sessionStorage.removeItem('driveToken');$('token').value='';loadAll()}
async function api(path,options={}){
  options.headers={...(options.headers||{}),'Authorization':'Bearer '+token(),'Accept-Language':locale()};
  const r=await fetch(path,options);
  if(!r.ok){let msg='HTTP '+r.status;
    try{const j=await r.json();
      msg=j.error_localized||j.error||msg;
      if(typeof msg!=='string'||msg.length>300)msg='HTTP '+r.status;
    }catch(_){/* cuerpo no JSON: nunca volcarlo */}
    const e=new Error(msg);e.status=r.status;throw e}
  return r;
}
function fmt(n){const u=['B','KB','MB','GB','TB'];let i=0;
  while(n>=1024&&i<u.length-1){n/=1024;i++}return n.toLocaleString(locale()==='en'?'en-GB':'es-ES',{minimumFractionDigits:i?1:0,maximumFractionDigits:i?1:0})+' '+u[i]}
function escapeHtml(s){return String(s).replace(/[&<>"']/g,
  c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]))}
function fmtDate(ts){return ts?new Date(ts*1000).toLocaleString(locale()==='en'?'en-GB':'es-ES'):'—'}

// -- Idiomas ES/EN (1.26.0): selector Sistema/Español/English
// persistente; fallback español; formatos Intl por locale.
const I18N={"es":{"app.name":"NestStore","nav.home":"Inicio","nav.gallery":"Galería","nav.sync":"Sincronización","nav.backups":"Copias","nav.settings":"Ajustes","nav.search":"Buscar","home.title":"Inicio por servicios","home.subtitle":"Tus servicios domésticos, en este móvil servidor","home.quick_actions":"Acciones rápidas","home.services":"Servicios","home.recent":"Recientes","home.no_services":"Sin servicios disponibles todavía.","search.global":"Búsqueda global","search.hint":"Archivos, servicios, notas, documentos y música","search.placeholder":"Buscar en todo NestStore…","search.results":"Resultados","search.none":"Sin resultados.","search.group.files":"Archivos","search.group.services":"Servicios","search.group.notes":"Notas","search.group.documents":"Documentos","search.group.music":"Música","action.search":"Buscar","action.upload":"Subir ahora","action.backups":"Copias","action.settings":"Ajustes","action.notes":"Notas","action.gallery":"Galería","action.refresh":"Actualizar","action.save":"Guardar","action.forget":"Olvidar","action.download":"Descargar","action.cancel":"Cancelar","action.open":"Abrir","service.drive":"NestStore","service.drive.desc":"Archivos, galería, subidas y copias.","service.notas":"Notas","service.notas.desc":"Notas de texto bajo demanda.","service.voz":"Voz","service.voz.desc":"Lee texto por el altavoz del servidor, con efectos.","service.asistente":"Asistente","service.asistente.desc":"LLM ligero local, sin nube.","service.sensores":"Sensores","service.sensores.desc":"Batería, temperatura, RAM y disco.","service.state.running":"en marcha","service.state.stopped":"parado (arranca al consultar)","service.state.available":"disponible para instalar","service.state.resident":"residente","service.state.disabled":"desactivado","language.title":"Idioma","language.system":"Sistema","language.es":"Español","language.en":"English","language.help":"Sistema sigue el idioma del dispositivo; Español/English lo fijan en app, web, notificaciones y widget.","a11y.title":"Accesibilidad","a11y.help":"TalkBack en acciones, fuente grande respetada y contraste reforzado opcional.","a11y.high_contrast":"Contraste reforzado","a11y.large_font":"Fuente grande","web.subtitle":"Servidor doméstico · frase maestra o token de dispositivo","web.state":"Estado","web.trash":"Papelera","web.devices":"Dispositivos","web.platform_services":"Plataforma y servicios","web.upload":"Subir archivos","web.search":"Buscar","web.timeline":"Cronología","web.albums":"Álbumes","web.sharing":"Compartir (LAN temporal)","web.duplicates":"Duplicados y similares","web.encrypted_backup":"Copia cifrada y programada","web.reliability":"Fiabilidad","web.guests":"Invitados LAN","web.people":"Personas","web.gallery":"Galería y archivos","web.loading":"Cargando…","web.guest":"Invitado","web.guest_help":"Acceso temporal limitado a una carpeta o álbum, solo en esta Wi-Fi.","share.file":"Archivo compartido temporalmente","share.folder":"Carpeta compartida temporalmente (ZIP)","share.album":"Álbum compartido temporalmente (ZIP)","share.other":"Compartido temporalmente","share.lan_only":"solo en esta Wi-Fi","share.expires":"El enlace caduca el {date} (en {remaining}).","share.downloads_left":"Descargas restantes: {count}.","share.note":"Cualquiera con este enlace dentro de la red local puede descargar hasta que caduque o se revoque. No se muestra el resto del Drive.","share.unavailable":"Enlace no válido o caducado","share.unavailable_help":"Este enlace ha caducado, se ha revocado o ya no existe.","error.unauthorized":"Credencial no válida o ausente.","error.forbidden":"La credencial no tiene el alcance necesario.","error.not_found":"No encontrado.","error.invalid":"Petición no válida.","error.conflict":"Conflicto con el estado actual.","error.rate_limited":"Demasiados intentos; espera un poco.","error.server_busy":"Servidor saturado; reintenta en unos segundos.","error.internal":"Error interno.","error.service_not_found":"Servicio no encontrado.","error.invalid_query":"Búsqueda no válida.","files.one":"{count} archivo","files.other":"{count} archivos","results.one":"{count} resultado","results.other":"{count} resultados","services.one":"{count} servicio","services.other":"{count} servicios","notes.one":"{count} nota","notes.other":"{count} notas","hours.one":"1 h","hours.other":"unas {count} h","minutes.one":"1 min","minutes.other":"unos {count} min"},"en":{"app.name":"NestStore","nav.home":"Home","nav.gallery":"Gallery","nav.sync":"Sync","nav.backups":"Backups","nav.settings":"Settings","nav.search":"Search","home.title":"Home by services","home.subtitle":"Your home services, on this server phone","home.quick_actions":"Quick actions","home.services":"Services","home.recent":"Recent","home.no_services":"No services available yet.","search.global":"Global search","search.hint":"Files, services, notes, documents and music","search.placeholder":"Search everything in NestStore…","search.results":"Results","search.none":"No results.","search.group.files":"Files","search.group.services":"Services","search.group.notes":"Notes","search.group.documents":"Documents","search.group.music":"Music","action.search":"Search","action.upload":"Upload now","action.backups":"Backups","action.settings":"Settings","action.notes":"Notes","action.gallery":"Gallery","action.refresh":"Refresh","action.save":"Save","action.forget":"Forget","action.download":"Download","action.cancel":"Cancel","action.open":"Open","service.drive":"NestStore","service.drive.desc":"Files, gallery, uploads and backups.","service.notas":"Notes","service.notas.desc":"On-demand text notes.","service.voz":"Voice","service.voz.desc":"Reads text on the server speaker, with effects.","service.asistente":"Assistant","service.asistente.desc":"Lightweight local LLM, no cloud.","service.sensores":"Sensors","service.sensores.desc":"Battery, temperature, RAM and disk.","service.state.running":"running","service.state.stopped":"stopped (starts on demand)","service.state.available":"available to install","service.state.resident":"resident","service.state.disabled":"disabled","language.title":"Language","language.system":"System","language.es":"Español","language.en":"English","language.help":"System follows the device language; Español/English pin it in the app, web, notifications and widget.","a11y.title":"Accessibility","a11y.help":"TalkBack on actions, large fonts respected and optional high contrast.","a11y.high_contrast":"High contrast","a11y.large_font":"Large font","web.subtitle":"Home server · master passphrase or device token","web.state":"Status","web.trash":"Trash","web.devices":"Devices","web.platform_services":"Platform and services","web.upload":"Upload files","web.search":"Search","web.timeline":"Timeline","web.albums":"Albums","web.sharing":"Sharing (temporary LAN)","web.duplicates":"Duplicates and similar","web.encrypted_backup":"Encrypted and scheduled backup","web.reliability":"Reliability","web.guests":"LAN guests","web.people":"People","web.gallery":"Gallery and files","web.loading":"Loading…","web.guest":"Guest","web.guest_help":"Temporary access limited to one folder or album, on this Wi-Fi only.","share.file":"Temporarily shared file","share.folder":"Temporarily shared folder (ZIP)","share.album":"Temporarily shared album (ZIP)","share.other":"Temporarily shared","share.lan_only":"on this Wi-Fi only","share.expires":"This link expires on {date} (in {remaining}).","share.downloads_left":"Downloads left: {count}.","share.note":"Anyone with this link on the local network can download until it expires or is revoked. The rest of the Drive is not shown.","share.unavailable":"Link unavailable","share.unavailable_help":"This link has expired, was revoked or no longer exists.","error.unauthorized":"Missing or invalid credential.","error.forbidden":"The credential lacks the required scope.","error.not_found":"Not found.","error.invalid":"Invalid request.","error.conflict":"Conflict with the current state.","error.rate_limited":"Too many attempts; wait a moment.","error.server_busy":"Server busy; retry in a few seconds.","error.internal":"Internal error.","error.service_not_found":"Service not found.","error.invalid_query":"Invalid search.","files.one":"{count} file","files.other":"{count} files","results.one":"{count} result","results.other":"{count} results","services.one":"{count} service","services.other":"{count} services","notes.one":"{count} note","notes.other":"{count} notes","hours.one":"1 h","hours.other":"about {count} h","minutes.one":"1 min","minutes.other":"about {count} min"}};
function prefGet(k){const m=document.cookie.match(new RegExp('(?:^|; )'+k+'=([^;]*)'));return m?decodeURIComponent(m[1]):''}
function prefSet(k,v){document.cookie=k+'='+encodeURIComponent(v)+';max-age=31536000;path=/;SameSite=Lax'}
function langPref(){return prefGet('neststoreLang')||'system'}
function locale(){const p=langPref();
  if(p==='es'||p==='en')return p;
  return (navigator.language||'es').toLowerCase().startsWith('en')?'en':'es'}
function t(k){return (I18N[locale()]&&I18N[locale()][k])||I18N.es[k]||k}

// -- Capa ES->EN para texto hardcodeado (v1.47): diccionario
// inyectado desde redmi_drive.i18n.WEB_ES_EN (fuente única).
// applyI18n/applySetupLang llaman a translateDom: nodos de texto
// y atributos sin data-i18n, conservando el original español en
// __es para volver a ES sin recargar. Un MutationObserver cubre
// el contenido dinámico (listas, estados) insertado después.
// Nombres de archivo con extensión y <code> no se tocan.
const UI_ES_EN=/*__UI_DICT__*/{};
const UI_PATTERNS=[
 [/^([\d.,]+) archivos en papelera$/,'$1 files in trash'],
 [/^([\d.,]+) (archivos|archivo|descargas|días|objetos|nodo\(s\)|usuario\(s\)|espacio\(s\)|dispositivo\(s\) activo\(s\)|dispositivo\(s\))$/,
  (m,u)=>m[1]+' '+({archivos:'files',archivo:'file',
   descargas:'downloads','días':'days',objetos:'objects',
   'nodo(s)':'node(s)','usuario(s)':'user(s)',
   'espacio(s)':'space(s)','dispositivo(s)':'device(s)',
   'dispositivo(s) activo(s)':'active device(s)'}[u])],
 [/^(.+) lógicos$/,'$1 logical'],
 [/^(.+) físicos solo en papelera$/,'$1 physical, trash only'],
 [/^(.+) físicos liberados \((.*)$/,'$1 physical freed ($2'],
 [/^(.+) físicos$/,'$1 physical'],
 [/^el más antiguo desde (.+)$/,'oldest since $1'],
 [/^(.+) sin backup externo$/,'$1 without external backup'],
 [/^libre en disco (.+)$/,'free on disk $1'],
 [/^creado (.+)$/,'created $1'],
 [/^último uso (.+)$/,'last used $1'],
 [/^revocado (.+)$/,'revoked $1'],
 [/^caduca (.+)$/,'expires $1'],
 [/^Servidor (.+)$/,'Server $1'],
 [/^adaptador (.+)$/,'adapter $1'],
 [/^perfil (.+)$/,'profile $1'],
 [/^concurrencia (.+)$/,'concurrency $1'],
 [/^cuota (.+) \(recomendada (.+)\)$/,'quota $1 (recommended $2)'],
 [/^cuota (.+)$/,'quota $1'],
 [/^permisos: (.+)$/,'permissions: $1'],
 [/^datos (.+)$/,'data $1'],
 [/^Programado cada (\d+) días$/,'Scheduled every $1 days'],
 [/^próximo (.+)$/,'next $1'],
 [/^sin copia externa: (.+)$/,'without external backup: $1'],
 [/^paquete listo desde hace (\d+) días: descárgalo fuera y confirma$/,
  'ready package for $1 days: download it elsewhere and confirm'],
 [/^paquete listo desde hace (\d+) días$/,'ready package for $1 days'],
 [/^última confirmada (.+)$/,'last confirmed $1'],
 [/^sin respaldar (.+)$/,'unbacked $1'],
 [/^recordatorio aplazado hasta (.+)$/,'reminder snoozed until $1'],
 [/^próxima (.+)$/,'next $1'],
 [/^batería (.+)$/,'battery $1'],
 [/^temperatura (.+)$/,'temperature $1'],
 [/^libre (.+)$/,'free $1'],
 [/^Cargando vídeo de (.+)…$/,'Loading video from $1…'],
 [/^Preparando (.+)$/,'Preparing $1'],
 [/^Error subiendo (.+): (.+)$/,'Error uploading $1: $2'],
 [/^(.+): ya existía, deduplicado$/,'$1: already existed, deduplicated'],
 [/^(.+): almacenado$/,'$1: stored'],
 [/^Sin resultados para «(.+)»\.$/,'No results for «$1».'],
 [/^Grupos exactos: (\d+)$/,'Exact groups: $1'],
 [/^grupos similares: (\d+)\. Compara y decide en la app; aquí no se borra nada\.$/,
  'similar groups: $1. Compare and decide in the app; nothing is deleted here.'],
 [/^Versión (.+)$/,'Version $1'],
 [/^compatible: sí$/,'compatible: yes'],
 [/^compatible: revisa avisos$/,'compatible: check warnings'],
 [/^Clúster no disponible: (.+)$/,'Cluster unavailable: $1'],
 [/^Familia no disponible: (.+)$/,'Family unavailable: $1'],
 [/^acceso remoto: (.+)$/,'remote access: $1'],
 [/^Error: (.+)$/,m=>'Error: '+trUi(m[1])],
 [/^No se confirmó: (.+)$/,m=>'Not confirmed: '+trUi(m[1])],
 [/^¿Desinstalar (.+)\? Sus datos se conservan\.$/,
  'Uninstall $1? Its data is kept.'],
 [/^Confirma solo si el paquete ya está copiado FUERA de NestStore \(disco\/PC\/nube\), se lee allí y su SHA-256 es (.+)$/,
  'Confirm only if the package is already copied OUTSIDE NestStore (disk/PC/cloud), is readable there and its SHA-256 is $1'],
 [/^¿Mover TODOS los archivos vivos a la papelera\? No se borra nada físico y puedes restaurarlos todos después\.$/,
  'Move ALL live files to the trash? Nothing physical is deleted and you can restore them all afterwards.'],
 [/^Se purgarán (\d+) archivos \((.+) lógicos\)\.$/,
  '$1 files will be purged ($2 logical).'],
 [/^Los objetos que ningún archivo vivo referencia se borrarán del disco y no se podrán recuperar\. Carpetas, backups y dispositivos no se tocan\.$/,
  'Objects that no live file references will be deleted from disk and cannot be recovered. Folders, backups and devices are not touched.'],
 [/^Última copia externa confirmada: (.+)$/,
  m=>'Last confirmed external backup: '+trUi(m[1])],
 [/^Sin backup externo: (.+) \(aviso a partir de (.+)\)$/,
  'Without external backup: $1 (warning from $2)'],
 [/^Sin backup externo: (.+)$/,'Without external backup: $1'],
 [/^(warning|critical|info): (.+)$/,
  m=>m[1]+': '+trUi(m[2])],
 [/^Batería al ([\d.,]+)% sin cargar$/,'Battery at $1% not charging'],
 [/^Temperatura (.+) °C$/,'Temperature $1 °C'],
 [/^Migración sin secretos: (.+)$/,'Secret-free migration: $1'],
 [/^(\d+) paquetes en cadena$/,'$1 packages in the chain'],
 [/^4\. Arranca con DRIVE_DATA_DIR=<volumen>\/neststore-data y DRIVE_QUOTA_BYTES=(\d+)\.$/,
  '4. Start with DRIVE_DATA_DIR=<volume>/neststore-data and DRIVE_QUOTA_BYTES=$1.'],
 [/^([\d.,]+) (fotos|vídeos|carpetas|álbumes|paquetes|copias|enlaces|invitados|grupos|resultados|pendientes|fallidos|horas|minutos)$/,
  (m,u)=>m[1]+' '+({fotos:'photos','vídeos':'videos',
   carpetas:'folders','álbumes':'albums',paquetes:'packages',
   copias:'backups',enlaces:'links',invitados:'guests',
   grupos:'groups',resultados:'results',
   pendientes:'pending',fallidos:'failed',horas:'hours',
   minutos:'minutes'}[u])]
];
const UI_FRAGMENTS=[
 ['Personas:','People:'],['fotos marcadas:','tagged photos:'],
 ['plantillas:','templates:'],['cargando','charging'],
 ['sin backup externo','without external backup'],
 ['en papelera','in trash'],['respaldado','backed up']];
function trUi(s){
  if(locale()!=='en'||!s||!s.trim())return s;
  const lead=s.match(/^\s*/)[0],trail=s.match(/\s*$/)[0];
  const core=s.trim();
  if(/^[^\s\/\\]+\.[A-Za-z0-9]{2,5}$/.test(core))return s;
  const flat=core.replace(/\s+/g,' ');
  if(UI_ES_EN[flat])return lead+UI_ES_EN[flat]+trail;
  if(flat.endsWith(':')&&UI_ES_EN[flat.slice(0,-1)])
    return lead+UI_ES_EN[flat.slice(0,-1)]+':'+trail;
  // Segmentos antes que patrones: un patrón greedy no debe
  // cruzar el separador y dejar el resto sin traducir.
  if(core.includes(' · ')){
    const parts=core.split(' · ').map(p=>trUi(p));
    if(parts.join(' · ')!==core)
      return lead+parts.join(' · ')+trail;}
  for(const [re,repl] of UI_PATTERNS){
    const m=core.match(re);if(!m)continue;
    return lead+(typeof repl==='function'?repl(m,m[2])
      :core.replace(re,repl))+trail;}
  let out=core;
  for(const [es,en] of UI_FRAGMENTS)
    out=out.replace(new RegExp('(?<![\\p{L}])'+
      es.replace(/[.*+?^${}()|[\]\\]/g,'\\$&')+
      '(?![\\p{L}])','gu'),en);
  // Sin traducción parcial: si queda español UI, original.
  if(out!==core&&/(?<![\p{L}])(archivo|archivos|carpeta|foto|fotos|copia|copias|servidor|teléfono|ajustes|galería|subida|descargar|borrar|guardar|cancelar|crear|nombre|tamaño|fecha|estado|usuario|dispositivo|enlace|papelera|álbum|nota|notas|música|documentos|servicio|externa|paquete|nunca|última|activado|pendiente|conexión|pulsa|puede|todavía|seguridad|todos|cada|fuera|dentro|antes|después|también|este|esta|una|los|las|del|con|para|por|sin|desde|hasta|cuando|donde|hay|está|tiene|falta)(?![\p{L}])/iu.test(out))
    return s;
  return lead+out+trail;
}
function confirmUi(msg){return confirm(trUi(msg))}
let i18nApplying=false,i18nTimer=null;
function translateDom(root){
  if(!root||i18nApplying)return;
  i18nApplying=true;
  try{
    const en=locale()==='en';
    const walker=document.createTreeWalker(root,
      NodeFilter.SHOW_TEXT,{acceptNode(n){
        const p=n.parentElement;
        if(!p||p.closest('script,style,code,[data-i18n]'))
          return NodeFilter.FILTER_REJECT;
        return n.nodeValue.trim()?NodeFilter.FILTER_ACCEPT
          :NodeFilter.FILTER_REJECT;}});
    const nodes=[];
    while(walker.nextNode())nodes.push(walker.currentNode);
    nodes.forEach(n=>{
      if(n.__es===undefined)n.__es=n.nodeValue;
      n.nodeValue=en?trUi(n.__es):n.__es;});
    root.querySelectorAll&&root.querySelectorAll(
      '[placeholder],[title],[aria-label]').forEach(el=>{
      if(el.hasAttribute('data-i18n-placeholder'))return;
      ['placeholder','title','aria-label'].forEach(a=>{
        if(!el.hasAttribute(a))return;
        const k='__es_'+a;
        if(el[k]===undefined)el[k]=el.getAttribute(a);
        el.setAttribute(a,en?trUi(el[k]):el[k]);});});
  }finally{i18nApplying=false;}
}
new MutationObserver(muts=>{
  if(i18nApplying)return;
  muts.forEach(m=>{
    if(m.type==='characterData'&&m.target.__es!==undefined&&
       m.target.nodeValue!==trUi(m.target.__es)&&
       m.target.nodeValue!==m.target.__es)
      m.target.__es=m.target.nodeValue;});
  clearTimeout(i18nTimer);
  i18nTimer=setTimeout(()=>translateDom(document.body),30);
}).observe(document.body,{childList:true,subtree:true,
  characterData:true});

function applyI18n(){document.documentElement.lang=locale();
  document.querySelectorAll('[data-i18n]').forEach(el=>{
    el.textContent=t(el.dataset.i18n)});
  document.querySelectorAll('[data-i18n-placeholder]').forEach(el=>{
    el.placeholder=t(el.dataset.i18nPlaceholder)});
  const sel=$('langSel');if(sel)sel.value=langPref();
  const hi=prefGet('neststoreContrast')==='high';
  document.body.dataset.contrast=hi?'high':'';
  const cb=$('contrastBtn');if(cb)cb.setAttribute('aria-pressed',String(hi));
  translateDom(document.body);}
async function loadExperience(){try{
  const d=await (await api('/api/experience/home?lang='+locale())).json();
  $('quickActions').innerHTML=(d.quick_actions||[]).map(a=>
    '<button class="secondary" data-quick="'+escapeHtml(a.target)+'">'+
    escapeHtml(a.label)+'</button>').join('');
  $('expServices').innerHTML='<div class="muted">'+
    escapeHtml(d.services_summary||'')+' · '+
    escapeHtml(d.files_summary||'')+'</div>'+
    (d.services||[]).map(sv=>'<div class="svc"><b>'+
      escapeHtml(sv.name)+'</b><span>'+escapeHtml(sv.description)+
      '</span><span class="muted">'+escapeHtml(sv.state_label)+
      (sv.update_available?' · ↑':'')+'</span></div>').join('');
 }catch(e){$('expServices').textContent=t('web.loading')}}
async function doGlobalSearch(){const q=$('globalQ').value.trim();
  $('globalResults').textContent=t('web.loading');try{
  const d=await (await api('/api/experience/search?lang='+locale()+
    '&q='+encodeURIComponent(q))).json();
  if(!d.groups||!d.groups.length){
    $('globalResults').textContent=d.empty_label||t('search.none');return}
  $('globalResults').innerHTML='<div>'+escapeHtml(d.total_label)+'</div>'+
   d.groups.map(g=>'<h4>'+escapeHtml(g.label)+' ('+g.count+')</h4>'+
    g.items.map(it=>'<div class="svc"><b>'+escapeHtml(
      it.name||it.text||it.id||'')+'</b><span class="muted">'+
      escapeHtml(it.size_label||it.state_label||it.folder||'')+
      '</span>'+(it.snippet?'<span>'+escapeHtml(it.snippet)+
      '</span>':'')+'</div>').join('')).join('');
 }catch(e){$('globalResults').textContent='Error: '+e.message}}
document.addEventListener('click',e=>{
  const q=e.target.dataset&&e.target.dataset.quick;if(!q)return;
  if(q==='search'){$('globalQ').focus();return}
  const map={sync:'uploadFiles',gallery:'grid',backups:'makeBackup',
    settings:'langSel'};
  const el=$(map[q]||'experience');
  if(el)el.scrollIntoView({behavior:'smooth',block:'start'});});


// Authenticated binary fetch -> blob objectURL. No credential in URLs.
let objectUrls=[];
function revokeObjectUrls(){objectUrls.forEach(u=>URL.revokeObjectURL(u));objectUrls=[]}
async function fetchObjectUrl(path){
  const blob=await (await api(path)).blob();
  const url=URL.createObjectURL(blob);objectUrls.push(url);return url;
}
async function download(path,filename){
  const url=await fetchObjectUrl(path);
  const a=document.createElement('a');a.href=url;a.download=filename||'';
  document.body.appendChild(a);a.click();a.remove();
}
// -- Fotos en movimiento (1.27.0): badge + reproducir el MP4
// embebido. Como el resto de binarios, se pide con Authorization
// y se reproduce desde blob: ningún token en la URL.
function motionBadge(f){return f.is_motion
  ?' <span class="badge" title="Foto en movimiento">\u25b6 Motion'+
   (f.motion_duration_ms?' '+(f.motion_duration_ms/1000).toFixed(1)+' s':'')+
   '</span>':''}
function motionButtons(f){return f.is_motion
  ?'<button data-motion="'+f.id+'" data-name="'+escapeHtml(f.name)+
   '">Reproducir motion</button> '+
   '<button class="secondary" data-motion-download="'+f.id+
   '" data-name="'+escapeHtml(f.name)+'">Descargar vídeo</button> ':''}
let motionUrl=null;
async function playMotion(id,name){
  const box=$('motionPlayer');
  box.innerHTML='<p class="muted">Cargando vídeo de '+
    escapeHtml(name)+'…</p>';
  try{
    const url=await fetchObjectUrl('/api/files/'+id+'/motion');
    if(motionUrl)URL.revokeObjectURL(motionUrl);
    motionUrl=url;
    box.innerHTML='<div class="card"><strong>'+escapeHtml(name)+
      '</strong> <span class="badge">\u25b6 Motion</span><br>'+
      '<video controls autoplay loop playsinline src="'+url+
      '"></video><br><button class="secondary" id="closeMotion">'+
      'Cerrar vídeo</button></div>';
    box.scrollIntoView({behavior:'smooth',block:'start'});
    $('closeMotion').addEventListener('click',()=>{
      box.innerHTML='';if(motionUrl){URL.revokeObjectURL(motionUrl);
      motionUrl=null}});
  }catch(e){box.innerHTML='<p>Error: '+escapeHtml(e.message)+'</p>'}
}
async function loadThumbnails(){
  const imgs=[...document.querySelectorAll('img[data-thumb]')];
  for(let i=0;i<imgs.length;i+=6){
    await Promise.all(imgs.slice(i,i+6).map(async img=>{
      try{img.src=await fetchObjectUrl('/api/files/'+img.dataset.thumb+'/thumbnail')}
      catch(e){img.remove()}
    }));
  }
}

// -- Trash / bulk (mismo scope drive que el CRUD individual) -------------
let trashState=null;
async function loadTrash(){
  try{
    trashState=await (await api('/api/trash')).json();
    const t=trashState;
    $('trashSummary').textContent=t.trashed_files
      ?t.trashed_files+' archivos en papelera · '+fmt(t.logical_bytes)+
        ' lógicos · '+fmt(t.trash_only_physical_bytes)+
        ' físicos solo en papelera · el más antiguo desde '+
        fmtDate(t.oldest_deleted_at)
      :'Papelera vacía.';
  }catch(e){$('trashSummary').textContent='Error: '+e.message}
}
async function bulkTrash(action,confirmMsg,doneMsg){
  if(!confirmUi(confirmMsg))return;
  try{
    const r=await (await api('/api/files/bulk/'+action,{method:'POST',
      headers:{'Content-Type':'application/json'},
      body:JSON.stringify({confirm:true})})).json();
    $('trashResult').textContent=doneMsg+': '+r.affected_files+
      ' archivos · '+fmt(r.logical_bytes)+' lógicos'+
      (action==='purge'
        ?' · '+fmt(r.total_bytes_freed)+' físicos liberados ('+
          r.objects_deleted+' objetos, '+r.derivatives_deleted+
          ' derivados; retenidos por archivos vivos: '+
          r.objects_retained+' objetos, '+r.derivatives_retained+
          ' derivados)':'');
    loadAll();
  }catch(e){$('trashResult').textContent='Error: '+e.message}
}

async function loadAll(){
  loadTrash();
  try{
    const s=await (await api('/api/stats')).json();
    $('stats').innerHTML=s.files+' archivos · '+fmt(s.physical_bytes)+
      ' físicos · '+fmt(s.unbacked_bytes)+' sin backup externo · libre en disco '+
      fmt(s.disk_free_bytes)+(s.trashed_files?' · '+s.trashed_files+' en papelera':'')+
      (s.backup_recommended?' · <strong>Backup recomendado</strong>':'');
    $('quota').value=Math.min(1,s.quota_used_ratio);
    const files=(await (await api('/api/files?limit=200')).json()).files;
    revokeObjectUrls();
    $('grid').innerHTML=files.map(f=>
      '<article class="item">'+
      ((f.mime.startsWith('image/')||f.has_thumbnail)
        ?'<img loading="lazy" alt="" data-thumb="'+f.id+'">':'')+
      '<div class="meta"><strong>'+escapeHtml(f.name)+'</strong>'+
      motionBadge(f)+'<br>'+
      '<span class="muted">'+fmt(f.size)+' · '+escapeHtml(f.status)+
      (f.backed_up_at?' · respaldado':'')+'</span><br>'+
      motionButtons(f)+
      '<button data-download="'+f.id+'" data-name="'+escapeHtml(f.name)+
      '">Descargar original</button></div></article>').join('');
    loadThumbnails();
  }catch(e){$('stats').textContent='Error: '+e.message}
}

// -- Devices (master passphrase only) ------------------------------------
async function loadDevices(){
  try{
    const data=await (await api('/api/devices')).json();
    $('devices').innerHTML=data.devices.length?data.devices.map(d=>
      '<div class="device"><input data-rename="'+d.id+'" value="'+
      escapeHtml(d.name)+'"><span class="muted">'+
      escapeHtml(d.scopes.join(', '))+' · creado '+fmtDate(d.created_at)+
      ' · último uso '+fmtDate(d.last_used_at)+
      (d.revoked_at?' · <strong>revocado '+fmtDate(d.revoked_at)+'</strong>':'')+
      '</span><button data-rename-btn="'+d.id+'">Renombrar</button>'+
      (d.revoked_at?'':'<button class="danger" data-revoke="'+d.id+
      '">Revocar</button>')+'</div>').join('')
      :'<div class="muted">Sin dispositivos emparejados.</div>';
  }catch(e){
    $('devices').textContent=e.status===403
      ?'La gestión de dispositivos requiere la frase maestra (estás usando un token de dispositivo).'
      :'Error: '+e.message;
  }
}
async function pairDevice(){
  const name=$('deviceName').value.trim();
  if(!name){$('pairResult').textContent='Escribe un nombre para el dispositivo.';return}
  try{
    const data=await (await api('/api/devices/pair',{method:'POST',
      headers:{'Content-Type':'application/json'},
      body:JSON.stringify({name})})).json();
    $('pairResult').innerHTML='<p><strong>Token de «'+
      escapeHtml(data.device.name)+'» (se muestra una sola vez):</strong></p>'+
      '<div class="row"><input id="pairToken" readonly value="'+
      escapeHtml(data.token)+'"><button id="copyPairToken">Copiar</button></div>'+
      '<div class="muted">Introdúcelo en ese dispositivo; no se puede recuperar, '+
      'solo revocar y emparejar de nuevo.</div>';
    $('deviceName').value='';loadDevices();
  }catch(e){
    $('pairResult').textContent=e.status===403
      ?'Emparejar requiere la frase maestra.':'Error: '+e.message;
  }
}
document.addEventListener('click',async e=>{
  const t=e.target;
  if(t.id==='copyPairToken'){
    const input=$('pairToken');input.select();
    try{await navigator.clipboard.writeText(input.value)}catch(err){document.execCommand('copy')}
    return;
  }
  if(t.dataset.motion){playMotion(t.dataset.motion,t.dataset.name);return}
  if(t.dataset.motionDownload){download('/api/files/'+
    t.dataset.motionDownload+'/motion?download=1',
    (t.dataset.name||'motion').replace(/\.[^.]*$/,'')+'-motion.mp4');return}
  if(t.dataset.download){download('/api/files/'+t.dataset.download+'/download',t.dataset.name);return}
  if(t.dataset.backupDownload){download('/api/backups/'+t.dataset.backupDownload+'/download',t.dataset.name);return}
  if(t.dataset.confirmBackup){
    if(!lastBackup||lastBackup.id!==t.dataset.confirmBackup){
      $('backup').textContent='Vuelve a preparar/mostrar el paquete para confirmar con su evidencia.';return}
    if(!confirmUi('Confirma solo si el paquete ya está copiado FUERA de NestStore (disco/PC/nube), se lee allí y su SHA-256 es '+lastBackup.sha256))return;
    try{await api('/api/backups/'+t.dataset.confirmBackup+'/confirm',{method:'POST',
      headers:{'Content-Type':'application/json'},
      body:JSON.stringify({evidence:{type:'manual_external',
        sha256:lastBackup.sha256,size:lastBackup.size,
        external_copy_ack:true,destination_label:'web'}})});
      $('backup').textContent='Backup externo confirmado con evidencia.';loadAll();loadReliability();
    }catch(err){$('backup').textContent='No se confirmó: '+err.message}
    return}
  if(t.dataset.renameBtn){
    const input=document.querySelector('input[data-rename="'+t.dataset.renameBtn+'"]');
    try{await api('/api/devices/'+t.dataset.renameBtn,{method:'PATCH',
      headers:{'Content-Type':'application/json'},
      body:JSON.stringify({name:input.value})});loadDevices()}
    catch(err){$('devices').textContent='Error: '+err.message}
    return;
  }
  if(t.dataset.revoke){
    if(!confirmUi('¿Revocar este dispositivo? Su token dejará de funcionar al instante.'))return;
    try{await api('/api/devices/'+t.dataset.revoke+'/revoke',{method:'POST'});loadDevices()}
    catch(err){$('devices').textContent='Error: '+err.message}
  }
});

// -- Uploads --------------------------------------------------------------
async function sha256(file){
  if(!window.isSecureContext||!crypto?.subtle)return '';
  const b=await crypto.subtle.digest('SHA-256',await file.arrayBuffer());
  return [...new Uint8Array(b)].map(x=>x.toString(16).padStart(2,'0')).join('');
}
async function uploadFiles(){
  for(const file of [...$('files').files]){
    try{
      $('uploadStatus').textContent='Preparando '+file.name;
      const hash=await sha256(file);
      const init=await (await api('/api/uploads',{method:'POST',
        headers:{'Content-Type':'application/json'},
        body:JSON.stringify({name:file.name,folder:$('folder').value,
          mime:file.type||'application/octet-stream',size:file.size,sha256:hash})})).json();
      if(init.deduplicated){$('uploadStatus').textContent=file.name+': ya existía, deduplicado';continue}
      let offset=init.offset;const chunk=1024*1024;
      while(offset<file.size){
        const part=file.slice(offset,Math.min(file.size,offset+chunk));
        const r=await (await api('/api/uploads/'+init.upload_id,{method:'PATCH',
          headers:{'Upload-Offset':String(offset),'Content-Type':'application/octet-stream'},
          body:part})).json();
        offset=r.offset;
        $('uploadStatus').textContent=file.name+': '+fmt(offset)+' / '+fmt(file.size);
      }
      await api('/api/uploads/'+init.upload_id+'/complete',{method:'POST'});
      $('uploadStatus').textContent=file.name+': almacenado';
    }catch(e){$('uploadStatus').textContent='Error subiendo '+file.name+': '+e.message}
  }
  loadAll();
}

// -- Backups ---------------------------------------------------------------
let lastBackup=null;
function showBackup(p,label){lastBackup=p;
  $('backup').innerHTML=label+': <button data-backup-download="'+p.id+
    '" data-name="'+escapeHtml(p.filename)+'">'+escapeHtml(p.filename)+
    '</button> ('+fmt(p.size)+', '+p.file_count+' archivos)<br>SHA-256: <code>'+
    escapeHtml(p.sha256)+'</code><br><button data-confirm-backup="'+p.id+
    '">Confirmar que ya está copiado fuera</button>';
}
async function makeBackup(){
  const r=await fetch('/api/backups',{method:'POST',
    headers:{'Authorization':'Bearer '+token()}});
  const b=await r.json().catch(()=>({}));
  if(r.status===409&&b.code==='backup_already_ready'&&b.backup){
    showBackup(b.backup,'Ya hay un paquete listo sin confirmar');return}
  if(r.status===409&&b.code==='no_unbacked_files'){
    $('backup').textContent='No hay archivos sin backup externo.';return}
  if(!r.ok){$('backup').textContent='Error: '+(b.error||r.status);return}
  showBackup(b,'Paquete listo');loadAll();
}

$('saveToken').addEventListener('click',saveToken);
$('clearToken').addEventListener('click',clearToken);
$('refresh').addEventListener('click',()=>{loadAll();loadDevices()});
$('makeBackup').addEventListener('click',makeBackup);
$('uploadFiles').addEventListener('click',uploadFiles);
$('pairDevice').addEventListener('click',pairDevice);
$('loadDevices').addEventListener('click',loadDevices);
$('trashAll').addEventListener('click',()=>bulkTrash('trash',
  '¿Mover TODOS los archivos vivos a la papelera? No se borra nada '+
  'físico y puedes restaurarlos todos después.','Movidos a la papelera'));
$('restoreAll').addEventListener('click',()=>bulkTrash('restore',
  '¿Restaurar todos los archivos de la papelera?','Restaurados'));
$('purgeTrash').addEventListener('click',()=>bulkTrash('purge',
  '¿Vaciar la papelera DEFINITIVAMENTE?'+
  (trashState?' Se purgarán '+trashState.trashed_files+' archivos ('+
    fmt(trashState.logical_bytes)+' lógicos).':'')+
  ' Los objetos que ningún archivo vivo referencia se borrarán del '+
  'disco y no se podrán recuperar. Carpetas, backups y dispositivos '+
  'no se tocan.','Papelera vaciada'));
async function loadServices(){
  try{
    const p=await (await api('/api/v1/platform')).json();
    $('platform').textContent='Servidor '+p.server_version+' · adaptador '+
      p.adapter+' · perfil '+p.profile.name+' ('+p.profile_source+') · '+
      'concurrencia '+p.profile.max_concurrent_requests+' · cuota '+
      fmt(p.configured_quota_bytes)+' (recomendada '+
      fmt(p.recommended_quota_bytes)+') · API '+p.contracts.api_version;
    const c=await (await api('/api/v1/services')).json();
    $('services').innerHTML='<h3>Catálogo de servicios</h3>'+
      c.services.map(sv=>{
      const btn=(action,label,cls)=>'<button data-svc-action="'+action+
        '" data-svc-id="'+sv.id+'"'+(cls?' class="secondary"':'')+'>'+
        label+'</button>';
      let actions='';
      if(sv.id!=='drive'){
        if(!sv.installed)actions+=btn('install','Instalar');
        else{
          if(sv.enabled&&sv.status!=='running')actions+=btn('start','Arrancar');
          if(sv.status==='running')actions+=btn('stop','Parar',1);
          actions+=btn(sv.enabled?'disable':'enable',
            sv.enabled?'Desactivar':'Activar',1);
          if(sv.update_available)actions+=btn('update','Actualizar');
          actions+=btn('uninstall','Desinstalar (conserva datos)',1);
        }
      }
      const state=sv.id==='drive'?'residente':(!sv.installed?'disponible':
        (!sv.enabled?'instalado · desactivado':'instalado · '+sv.status));
      return '<div class="device"><strong>'+escapeHtml(sv.name)+
      '</strong> <span>'+escapeHtml(state)+(sv.healthy?' · sano':'')+
      '</span> <span class="muted">v'+escapeHtml(sv.available_version||'')+
      ' · '+escapeHtml(sv.category||'')+' · permisos: '+
      escapeHtml((sv.permissions||[]).join(', '))+' · cuota '+
      (sv.quota_mb||0)+' MiB · datos '+fmt(sv.data_bytes||0)+
      (sv.hash_verified?' · hash verificado':' · HASH NO VERIFICADO')+
      '</span><div class="muted">'+escapeHtml(sv.description||'')+
      '</div>'+actions+'</div>'}).join('')+
      '<div class="muted">'+escapeHtml(c.isolation)+' '+
      escapeHtml(c.catalog_note||'')+'</div>';
  }catch(e){$('platform').textContent='Sin acceso al catálogo: guarda una credencial válida.'}
}
document.addEventListener('click',async e=>{
  const action=e.target.dataset?.svcAction, id=e.target.dataset?.svcId;
  if(!action||!id)return;
  if(action==='uninstall'&&!confirmUi(
    '¿Desinstalar '+id+'? Sus datos se conservan.'))return;
  try{await api('/api/v1/services/'+id+'/'+action,{method:'POST',
    headers:{'Content-Type':'application/json'},body:'{}'})}
  catch(err){$('platform').textContent='Error: '+err.message}
  loadServices();
});
$('loadServices').addEventListener('click',loadServices);

// -- Fiabilidad (1.25.0) ---------------------------------------------------
let reliabilityState=null;
async function loadReliability(){
  try{
    const r=await (await api('/api/reliability')).json();
    reliabilityState=r;
    const ext=r.external_copy, integ=r.integrity, h=r.health;
    const last=integ.last_run;
    $('reliability').innerHTML=
      '<strong>Copia externa:</strong> '+(ext.first_copy_pending
        ?'primera copia aún pendiente (sin forzar; aplazable)'
        :'última confirmada '+fmtDate(ext.last_confirmed_at))+
      ' · sin respaldar '+fmt(ext.unbacked_bytes||0)+
      (ext.ready_backup?' · paquete listo desde hace '+
        ext.ready_age_days+' días':'')+
      (ext.snoozed_until?' · recordatorio aplazado hasta '+
        fmtDate(ext.snoozed_until):'')+
      '<br>'+ext.steps.map(escapeHtml).join('<br>')+
      '<br><strong>Integridad:</strong> '+(last
        ?last.mode+' · '+last.status+' · '+last.checked_objects+
         ' objetos · '+fmtDate(last.finished_at)
        :'sin ejecutar')+' · próxima '+
        (integ.next_due_at?fmtDate(integ.next_due_at):'al consultar')+
      '<br><strong>Salud:</strong> batería '+
        (h.battery.percent==null?'no consta':h.battery.percent+'%'+
          (h.battery.charging?' cargando':''))+
      ' · temperatura '+(h.thermal.hottest_c==null?'no consta'
        :h.thermal.hottest_c+' °C')+
      ' · libre '+fmt(h.storage.disk_free_bytes)+
      ' · cuota '+Math.round((h.storage.quota_used_ratio||0)*100)+'%'+
      (r.alerts.length?'<br><strong>Alertas:</strong> '+
        r.alerts.map(a=>escapeHtml(a.level+': '+a.message)).join(' · '):'')+
      '<br><strong>Recomendaciones:</strong> '+
        r.recommendations.map(x=>escapeHtml(x.text)).join(' ')+
      '<br><strong>Expansión:</strong> '+(r.expansion.volumes.length
        ?r.expansion.volumes.map(v=>escapeHtml(v.label)+' libre '+
          fmt(v.free_bytes)+' · cuota recomendada '+
          fmt(v.recommended_quota_bytes)).join(' · ')
        :'sin volúmenes SD/USB detectados');
  }catch(e){$('reliability').textContent='Error: '+e.message}
}
function trKnownValues(v){
  // Mensajes conocidos ES dentro del JSON (notas/pasos de
  // fiabilidad): se traducen; hashes/nombres quedan intactos.
  if(typeof v==='string')return trUi(v);
  if(Array.isArray(v))return v.map(trKnownValues);
  if(v&&typeof v==='object'){
    const o={};for(const k in v)o[k]=trKnownValues(v[k]);return o}
  return v}
async function reliabilityAction(path,body,label){
  try{
    const r=await (await api(path,{method:'POST',
      headers:{'Content-Type':'application/json'},
      body:JSON.stringify(body||{})})).json();
    $('reliabilityResult').textContent=trUi(label)+': '+
      JSON.stringify(trKnownValues(r)).slice(0,1200);
    loadReliability();loadAll();
  }catch(e){$('reliabilityResult').textContent='Error: '+e.message}
}
$('loadReliability').addEventListener('click',loadReliability);
$('runIntegrity').addEventListener('click',()=>
  reliabilityAction('/api/reliability/integrity/run',{mode:'sample'},'Integridad muestra'));
$('runIntegrityFull').addEventListener('click',()=>
  reliabilityAction('/api/reliability/integrity/run',{mode:'full'},'Integridad completa'));
$('snoozeExternal').addEventListener('click',()=>
  reliabilityAction('/api/reliability/external-copy/snooze',{days:14},'Recordatorio aplazado'));
$('rehearseRestore').addEventListener('click',()=>{
  const ready=reliabilityState&&reliabilityState.external_copy.ready_backup;
  if(!ready){$('reliabilityResult').textContent='No hay paquete listo: prepara uno en Estado o carga Fiabilidad.';return}
  reliabilityAction('/api/backups/'+ready.id+'/restore-rehearsal',{},'Ensayo de restauración (temporal)');
});
$('migrationExport').addEventListener('click',async()=>{
  try{const r=await (await api('/api/reliability/migration/export')).json();
    $('reliabilityResult').textContent=
      trUi('Migración sin secretos')+': '+trUi(r.objects+' objetos')+
      ' · digest '+r.objects_digest+' · '+
      trUi(r.backup_chain.length+' paquetes en cadena')+'.\n'+
      r.steps.map(trUi).join('\n');
  }catch(e){$('reliabilityResult').textContent='Error: '+e.message}
});
$('expansionPlan').addEventListener('click',()=>
  reliabilityAction('/api/reliability/expansion/plan',{},'Plan de expansión (en seco)'));

loadReliability();
applyI18n();loadExperience();
$('langSel').addEventListener('change',()=>{
  prefSet('neststoreLang',$('langSel').value);
  applyI18n();loadExperience();loadAll()});
$('contrastBtn').addEventListener('click',()=>{
  const hi=document.body.dataset.contrast!=='high';
  prefSet('neststoreContrast',hi?'high':'');
  applyI18n()});
$('doGlobalSearch').addEventListener('click',doGlobalSearch);
$('globalQ').addEventListener('keydown',e=>{
  if(e.key==='Enter')doGlobalSearch()});
loadAll();loadDevices();loadServices();

// -- C3: web completa ------------------------------------------------------
// Tema: solo el nombre (sin secretos), en sessionStorage
// como la credencial: nada persiste al cerrar la pestaña.
try{const t=sessionStorage.getItem('driveTheme')||'';
  document.body.dataset.theme=t;$('themeSel').value=t}catch(e){}
$('themeSel').addEventListener('change',()=>{
  document.body.dataset.theme=$('themeSel').value;
  try{sessionStorage.setItem('driveTheme',$('themeSel').value)}catch(e){}});
function fileLine(f){return '<div class="device"><strong>'+
  escapeHtml(f.name)+'</strong>'+motionBadge(f)+
  ' <span class="muted">'+fmt(f.size)+' · '+
  fmtDate(f.timeline_at||f.created_at)+'</span>'+
  motionButtons(f)+
  '<button data-download="'+f.id+'" data-name="'+escapeHtml(f.name)+
  '">Descargar</button></div>'}
async function doSearch(){
  const q=$('searchQ').value.trim();
  try{const d=await (await api('/api/search?q='+encodeURIComponent(q)+
    '&limit=60')).json();
    const files=d.files||d.results||[];
    $('searchResults').innerHTML=files.length?files.map(fileLine).join('')
      :'Sin resultados para «'+escapeHtml(q)+'».';
  }catch(e){$('searchResults').textContent='Error: '+e.message}}
$('doSearch').addEventListener('click',doSearch);
$('searchQ').addEventListener('keydown',e=>{if(e.key==='Enter')doSearch()});
async function loadTimeline(){
  try{const d=await (await api('/api/timeline?limit=200')).json();
    const groups=d.groups||d.months||[];
    if(groups.length){$('timeline').innerHTML=groups.map(g=>
      '<h3>'+escapeHtml(g.label||g.month||g.key||'')+'</h3>'+
      (g.files||[]).map(fileLine).join('')).join('');return}
    const files=d.files||[];
    let html='',last='';
    for(const f of files){const m=new Date((f.timeline_at||f.created_at)*1000)
      .toLocaleDateString(locale()==='en'?'en-GB':'es-ES',{month:'long',year:'numeric'});
      if(m!==last){html+='<h3>'+escapeHtml(m)+'</h3>';last=m}
      html+=fileLine(f)}
    $('timeline').innerHTML=html||'Sin archivos.';
  }catch(e){$('timeline').textContent='Error: '+e.message}}
$('loadTimeline').addEventListener('click',loadTimeline);
async function loadAlbums(){
  try{const d=await (await api('/api/albums')).json();
    $('albums').innerHTML=(d.albums||[]).map(a=>
      '<div class="device"><strong>'+escapeHtml(a.name)+'</strong> '+
      '<span class="muted">'+(a.file_count??a.count??'')+' archivos</span>'+
      '<button data-album="'+a.id+'" class="secondary">Ver</button></div>'
      ).join('')||'Sin álbumes.';
  }catch(e){$('albums').textContent='Error: '+e.message}}
$('loadAlbums').addEventListener('click',loadAlbums);
document.addEventListener('click',async e=>{
  const id=e.target.dataset?.album; if(!id)return;
  try{const d=await (await api('/api/albums/'+id+'/files?limit=200')).json();
    $('albums').innerHTML=(d.files||[]).map(fileLine).join('')||'Álbum vacío.';
  }catch(err){$('albums').textContent='Error: '+err.message}});
async function loadShares(){
  try{const d=await (await api('/api/shares')).json();
    $('shares').innerHTML=(d.shares||[]).map(sh=>
      '<div class="device"><strong>'+escapeHtml(sh.target_name||'')+
      '</strong> <span class="muted">'+escapeHtml(sh.status)+' · caduca '+
      fmtDate(sh.expires_at)+' · '+sh.download_count+' descargas</span>'+
      (sh.status==='active'?'<button data-share-revoke="'+sh.id+
      '" class="danger">Revocar</button>':'')+'</div>').join('')
      ||'Sin enlaces. Crea enlaces desde la app (Compartir).';
  }catch(e){$('shares').textContent='Error: '+e.message}}
$('loadShares').addEventListener('click',loadShares);
document.addEventListener('click',async e=>{
  const id=e.target.dataset?.shareRevoke; if(!id)return;
  if(!confirmUi('¿Revocar este enlace?'))return;
  await api('/api/shares/'+id+'/revoke',{method:'POST'});loadShares()});
async function loadDupes(){
  try{const c=await (await api('/api/cleanup')).json();
    const sim=await (await api('/api/cleanup/similar')).json();
    const dup=c.duplicate_groups||c.duplicates||[];
    const groups=sim.groups||sim.similar_groups||[];
    $('dupes').innerHTML='Grupos exactos: '+dup.length+
      ' · grupos similares: '+groups.length+
      '. Compara y decide en la app; aquí no se borra nada.';
  }catch(e){$('dupes').textContent='Error: '+e.message}}
$('loadDupes').addEventListener('click',loadDupes);
let readyBackupId=null;
async function loadSchedule(){
  try{const d=await (await api('/api/backups/schedule')).json();
    readyBackupId=d.ready_backup?d.ready_backup.id:null;
    $('schedEnabled').checked=d.enabled;$('schedDays').value=d.interval_days;
    $('schedule').textContent=(d.enabled?'Programado cada '+
      d.interval_days+' días · próximo '+fmtDate(d.next_due_at)
      :'Sin programar')+' · sin copia externa: '+d.unbacked_files+
      ' archivos ('+fmt(d.unbacked_bytes)+')'+
      (d.ready_backup?' · paquete listo desde hace '+d.ready_age_days+
       ' días: descárgalo fuera y confirma':'')+
      (d.reminder?' · RECORDATORIO: copia pendiente':'');
  }catch(e){$('schedule').textContent='Error: '+e.message}}
$('loadSchedule').addEventListener('click',loadSchedule);
$('saveSchedule').addEventListener('click',async()=>{
  try{await api('/api/backups/schedule',{method:'PUT',
    headers:{'Content-Type':'application/json'},
    body:JSON.stringify({enabled:$('schedEnabled').checked,
      interval_days:parseInt($('schedDays').value,10)||7,
      reminder_after_days:3})});loadSchedule();
  }catch(e){$('schedule').textContent='Error: '+e.message}});
$('encryptReady').addEventListener('click',async()=>{
  if(!readyBackupId){$('backupC3').textContent=
    'No hay paquete listo: prepara uno en Estado.';return}
  const pass=$('backupPass').value;
  try{const d=await (await api('/api/backups/'+readyBackupId+'/encrypt',
    {method:'POST',headers:{'Content-Type':'application/json'},
     body:JSON.stringify({passphrase:pass})})).json();
    $('backupPass').value='';
    $('backupC3').innerHTML='Cifrado y verificado: '+
      escapeHtml(d.backup.encrypted_filename)+' ('+
      fmt(d.backup.encrypted_size)+') <button data-enc-download="'+
      readyBackupId+'" data-name="'+
      escapeHtml(d.backup.encrypted_filename)+'">Descargar .rdbk</button>'+
      '<br>'+escapeHtml(d.note);
  }catch(e){$('backupC3').textContent='Error: '+e.message}});
document.addEventListener('click',e=>{
  const id=e.target.dataset?.encDownload; if(!id)return;
  download('/api/backups/'+id+'/encrypted/download',e.target.dataset.name)});
$('dryRun').addEventListener('click',async()=>{
  if(!readyBackupId){$('backupC3').textContent='No hay paquete listo.';return}
  try{const d=await (await api('/api/backups/'+readyBackupId+
    '/restore-dry-run',{method:'POST'})).json();
    $('backupC3').textContent='Dry-run: verificado='+d.verified+' · '+
      d.files+' archivos ('+fmt(d.bytes)+') · ya presentes '+
      d.already_present+' · se crearían '+d.would_create+'. '+d.next_step;
  }catch(e){$('backupC3').textContent='Error: '+e.message}});
async function loadGuests(){
  try{const d=await (await api('/api/guests')).json();
    $('guests').innerHTML=(d.guests||[]).map(g=>
      '<div class="device"><strong>'+escapeHtml(g.name)+'</strong> '+
      '<span class="muted">'+escapeHtml(g.permission)+' · caduca '+
      fmtDate(g.expires_at)+(g.revoked_at?' · revocado':'')+'</span>'+
      (g.revoked_at?'':'<button data-guest-revoke="'+g.id+
      '" class="danger">Revocar</button>')+'</div>').join('')
      ||'Sin invitados. Créalos desde la app.';
  }catch(e){$('guests').textContent='Error: '+e.message}}
$('loadGuests').addEventListener('click',loadGuests);
document.addEventListener('click',async e=>{
  const id=e.target.dataset?.guestRevoke; if(!id)return;
  if(!confirmUi('¿Revocar este invitado?'))return;
  await api('/api/guests/'+id+'/revoke',{method:'POST'});loadGuests()});
$('guestView').addEventListener('click',async()=>{
  const gt=$('guestToken').value.trim();
  try{const r=await fetch('/api/guest/files',
      {headers:{'Authorization':'Bearer '+gt}});
    const d=await r.json();
    if(!r.ok)throw new Error(d.error||r.status);
    $('guestFiles').innerHTML=(d.files||[]).map(f=>
      '<div class="device"><strong>'+escapeHtml(f.name)+'</strong> '+
      '<span class="muted">'+fmt(f.size)+'</span></div>').join('')
      ||'Alcance vacío.';
  }catch(e){$('guestFiles').textContent='Error: '+e.message}});
async function loadPeople(){
  try{const d=await (await api('/api/people/status')).json();
    $('people').textContent=(d.enabled?'Activado (opt-in, solo local)':
      'Desactivado por defecto')+': '+d.reason+
      ' Personas: '+(d.people_count||0)+
      ' · fotos marcadas: '+(d.tagged_files||0)+
      ' · plantillas: '+(d.templates_stored||0)+'.'+
      ' Gestión completa en la app: Ajustes → Experiencia.';
  }catch(e){$('people').textContent='Error: '+e.message}}
$('peopleErase').addEventListener('click',async()=>{
  if(!confirmUi('¿Borrar todos los datos de personas?'))return;
  await api('/api/people/data',{method:'DELETE'});loadPeople()});
loadSchedule();loadPeople();
</script></body></html>
"""


SETUP_HTML = r"""<!doctype html>
<html lang="es"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>NestStore · Asistente de instalación</title>
<style>
:root{color-scheme:dark light;font-family:system-ui,sans-serif;
--bg:#101418;--card:#1a2129;--border:#2b3542;--text:#eef2f5;
--muted:#9fb0c0;--accent:#2f81f7}
@media (prefers-color-scheme:light){:root{--bg:#f4f6f8;--card:#fff;
--border:#d4dce3;--text:#17202a;--muted:#52616e}}
body{margin:0;background:var(--bg);color:var(--text)}
main{max-width:820px;margin:auto;padding:20px}
.card{background:var(--card);border:1px solid var(--border);
border-radius:16px;padding:16px;margin:16px 0}
button,input{font:inherit;min-height:48px;border-radius:10px;
padding:10px 14px}button{background:var(--accent);color:#fff;border:0}
input{background:transparent;color:inherit;border:1px solid var(--border)}
.muted{color:var(--muted)}code{overflow-wrap:anywhere}
.ok{color:#3fae62}.warn{color:#e0a23c}
:focus-visible{outline:3px solid var(--accent);outline-offset:2px}
</style></head><body><main>
<h1 id="setupTitle">NestStore · Asistente de instalación</h1>
<label>Idioma / Language <select id="langSel">
<option value="system">Sistema / System</option>
<option value="es">Español</option><option value="en">English</option>
</select></label>
<p class="muted">Convierte cualquier móvil antiguo en tu servidor
doméstico. Introduce la frase maestra para ver el diagnóstico de
este servidor y el texto de emparejamiento (el QR no lleva la frase:
una foto del QR no da acceso).</p>
<div class="card"><label>Frase maestra
<input id="token" type="password" autocomplete="off"></label>
<button id="load">Ver diagnóstico</button>
<div id="out" class="muted">Sin cargar.</div></div>
<div class="card"><h2>Emparejar el móvil nuevo</h2>
<div id="pair" class="muted">Carga el diagnóstico primero.</div></div>
<div class="card"><h2>Clúster doméstico</h2>
<div id="cluster" class="muted">Carga el diagnóstico primero.</div>
<p class="muted">Para unir ESTE nodo a tu clúster: abre la app en el
móvil nuevo (conectada a tu NestStore actual), Ajustes → Clúster →
Añadir nodo y escanea este QR. Es de un solo uso y caduca en
10 minutos: no lo compartas.</p>
<p><button id="joinBtn">Generar QR de unión (un solo uso, 10 min)</button></p>
<img id="joinQr" alt="QR de unión de nodo" width="264" height="264"
style="display:none;background:#fff;border-radius:12px;padding:8px">
<div id="joinText" class="muted"></div></div>
<div class="card"><h2>Familia y permisos</h2>
<div id="family" class="muted">Carga el diagnóstico primero.</div>
<p class="muted">Usuarios con espacios personales/familiares,
permisos por carpeta/álbum/servicio e invitaciones QR de un solo
uso se gestionan en la app (Ajustes → Familia). Fuera de casa:
VPN propia (Tailscale/WireGuard), sin abrir el router; no hay
relay público.</p></div>
<div class="card"><h2>Recuperación</h2><div id="rec"
class="muted">—</div></div>
<script>
const $=id=>document.getElementById(id);
function setupLocale(){let p='system';
 const m=document.cookie.match(/(?:^|; )neststoreLang=([^;]*)/);
 if(m)p=decodeURIComponent(m[1]);
 if(p==='es'||p==='en')return p;
 return (navigator.language||'es').toLowerCase().startsWith('en')?'en':'es'}
function locale(){return setupLocale()}
function prefSet(k,v){document.cookie=k+'='+encodeURIComponent(v)+';max-age=31536000;path=/;SameSite=Lax'}

// -- Capa ES->EN para texto hardcodeado (v1.47): diccionario
// inyectado desde redmi_drive.i18n.WEB_ES_EN (fuente única).
// applyI18n/applySetupLang llaman a translateDom: nodos de texto
// y atributos sin data-i18n, conservando el original español en
// __es para volver a ES sin recargar. Un MutationObserver cubre
// el contenido dinámico (listas, estados) insertado después.
// Nombres de archivo con extensión y <code> no se tocan.
const UI_ES_EN=/*__UI_DICT__*/{};
const UI_PATTERNS=[
 [/^([\d.,]+) archivos en papelera$/,'$1 files in trash'],
 [/^([\d.,]+) (archivos|archivo|descargas|días|objetos|nodo\(s\)|usuario\(s\)|espacio\(s\)|dispositivo\(s\) activo\(s\)|dispositivo\(s\))$/,
  (m,u)=>m[1]+' '+({archivos:'files',archivo:'file',
   descargas:'downloads','días':'days',objetos:'objects',
   'nodo(s)':'node(s)','usuario(s)':'user(s)',
   'espacio(s)':'space(s)','dispositivo(s)':'device(s)',
   'dispositivo(s) activo(s)':'active device(s)'}[u])],
 [/^(.+) lógicos$/,'$1 logical'],
 [/^(.+) físicos solo en papelera$/,'$1 physical, trash only'],
 [/^(.+) físicos liberados \((.*)$/,'$1 physical freed ($2'],
 [/^(.+) físicos$/,'$1 physical'],
 [/^el más antiguo desde (.+)$/,'oldest since $1'],
 [/^(.+) sin backup externo$/,'$1 without external backup'],
 [/^libre en disco (.+)$/,'free on disk $1'],
 [/^creado (.+)$/,'created $1'],
 [/^último uso (.+)$/,'last used $1'],
 [/^revocado (.+)$/,'revoked $1'],
 [/^caduca (.+)$/,'expires $1'],
 [/^Servidor (.+)$/,'Server $1'],
 [/^adaptador (.+)$/,'adapter $1'],
 [/^perfil (.+)$/,'profile $1'],
 [/^concurrencia (.+)$/,'concurrency $1'],
 [/^cuota (.+) \(recomendada (.+)\)$/,'quota $1 (recommended $2)'],
 [/^cuota (.+)$/,'quota $1'],
 [/^permisos: (.+)$/,'permissions: $1'],
 [/^datos (.+)$/,'data $1'],
 [/^Programado cada (\d+) días$/,'Scheduled every $1 days'],
 [/^próximo (.+)$/,'next $1'],
 [/^sin copia externa: (.+)$/,'without external backup: $1'],
 [/^paquete listo desde hace (\d+) días: descárgalo fuera y confirma$/,
  'ready package for $1 days: download it elsewhere and confirm'],
 [/^paquete listo desde hace (\d+) días$/,'ready package for $1 days'],
 [/^última confirmada (.+)$/,'last confirmed $1'],
 [/^sin respaldar (.+)$/,'unbacked $1'],
 [/^recordatorio aplazado hasta (.+)$/,'reminder snoozed until $1'],
 [/^próxima (.+)$/,'next $1'],
 [/^batería (.+)$/,'battery $1'],
 [/^temperatura (.+)$/,'temperature $1'],
 [/^libre (.+)$/,'free $1'],
 [/^Cargando vídeo de (.+)…$/,'Loading video from $1…'],
 [/^Preparando (.+)$/,'Preparing $1'],
 [/^Error subiendo (.+): (.+)$/,'Error uploading $1: $2'],
 [/^(.+): ya existía, deduplicado$/,'$1: already existed, deduplicated'],
 [/^(.+): almacenado$/,'$1: stored'],
 [/^Sin resultados para «(.+)»\.$/,'No results for «$1».'],
 [/^Grupos exactos: (\d+)$/,'Exact groups: $1'],
 [/^grupos similares: (\d+)\. Compara y decide en la app; aquí no se borra nada\.$/,
  'similar groups: $1. Compare and decide in the app; nothing is deleted here.'],
 [/^Versión (.+)$/,'Version $1'],
 [/^compatible: sí$/,'compatible: yes'],
 [/^compatible: revisa avisos$/,'compatible: check warnings'],
 [/^Clúster no disponible: (.+)$/,'Cluster unavailable: $1'],
 [/^Familia no disponible: (.+)$/,'Family unavailable: $1'],
 [/^acceso remoto: (.+)$/,'remote access: $1'],
 [/^Error: (.+)$/,m=>'Error: '+trUi(m[1])],
 [/^No se confirmó: (.+)$/,m=>'Not confirmed: '+trUi(m[1])],
 [/^¿Desinstalar (.+)\? Sus datos se conservan\.$/,
  'Uninstall $1? Its data is kept.'],
 [/^Confirma solo si el paquete ya está copiado FUERA de NestStore \(disco\/PC\/nube\), se lee allí y su SHA-256 es (.+)$/,
  'Confirm only if the package is already copied OUTSIDE NestStore (disk/PC/cloud), is readable there and its SHA-256 is $1'],
 [/^¿Mover TODOS los archivos vivos a la papelera\? No se borra nada físico y puedes restaurarlos todos después\.$/,
  'Move ALL live files to the trash? Nothing physical is deleted and you can restore them all afterwards.'],
 [/^Se purgarán (\d+) archivos \((.+) lógicos\)\.$/,
  '$1 files will be purged ($2 logical).'],
 [/^Los objetos que ningún archivo vivo referencia se borrarán del disco y no se podrán recuperar\. Carpetas, backups y dispositivos no se tocan\.$/,
  'Objects that no live file references will be deleted from disk and cannot be recovered. Folders, backups and devices are not touched.'],
 [/^Última copia externa confirmada: (.+)$/,
  m=>'Last confirmed external backup: '+trUi(m[1])],
 [/^Sin backup externo: (.+) \(aviso a partir de (.+)\)$/,
  'Without external backup: $1 (warning from $2)'],
 [/^Sin backup externo: (.+)$/,'Without external backup: $1'],
 [/^(warning|critical|info): (.+)$/,
  m=>m[1]+': '+trUi(m[2])],
 [/^Batería al ([\d.,]+)% sin cargar$/,'Battery at $1% not charging'],
 [/^Temperatura (.+) °C$/,'Temperature $1 °C'],
 [/^Migración sin secretos: (.+)$/,'Secret-free migration: $1'],
 [/^(\d+) paquetes en cadena$/,'$1 packages in the chain'],
 [/^4\. Arranca con DRIVE_DATA_DIR=<volumen>\/neststore-data y DRIVE_QUOTA_BYTES=(\d+)\.$/,
  '4. Start with DRIVE_DATA_DIR=<volume>/neststore-data and DRIVE_QUOTA_BYTES=$1.'],
 [/^([\d.,]+) (fotos|vídeos|carpetas|álbumes|paquetes|copias|enlaces|invitados|grupos|resultados|pendientes|fallidos|horas|minutos)$/,
  (m,u)=>m[1]+' '+({fotos:'photos','vídeos':'videos',
   carpetas:'folders','álbumes':'albums',paquetes:'packages',
   copias:'backups',enlaces:'links',invitados:'guests',
   grupos:'groups',resultados:'results',
   pendientes:'pending',fallidos:'failed',horas:'hours',
   minutos:'minutes'}[u])]
];
const UI_FRAGMENTS=[
 ['Personas:','People:'],['fotos marcadas:','tagged photos:'],
 ['plantillas:','templates:'],['cargando','charging'],
 ['sin backup externo','without external backup'],
 ['en papelera','in trash'],['respaldado','backed up']];
function trUi(s){
  if(locale()!=='en'||!s||!s.trim())return s;
  const lead=s.match(/^\s*/)[0],trail=s.match(/\s*$/)[0];
  const core=s.trim();
  if(/^[^\s\/\\]+\.[A-Za-z0-9]{2,5}$/.test(core))return s;
  const flat=core.replace(/\s+/g,' ');
  if(UI_ES_EN[flat])return lead+UI_ES_EN[flat]+trail;
  if(flat.endsWith(':')&&UI_ES_EN[flat.slice(0,-1)])
    return lead+UI_ES_EN[flat.slice(0,-1)]+':'+trail;
  // Segmentos antes que patrones: un patrón greedy no debe
  // cruzar el separador y dejar el resto sin traducir.
  if(core.includes(' · ')){
    const parts=core.split(' · ').map(p=>trUi(p));
    if(parts.join(' · ')!==core)
      return lead+parts.join(' · ')+trail;}
  for(const [re,repl] of UI_PATTERNS){
    const m=core.match(re);if(!m)continue;
    return lead+(typeof repl==='function'?repl(m,m[2])
      :core.replace(re,repl))+trail;}
  let out=core;
  for(const [es,en] of UI_FRAGMENTS)
    out=out.replace(new RegExp('(?<![\\p{L}])'+
      es.replace(/[.*+?^${}()|[\]\\]/g,'\\$&')+
      '(?![\\p{L}])','gu'),en);
  // Sin traducción parcial: si queda español UI, original.
  if(out!==core&&/(?<![\p{L}])(archivo|archivos|carpeta|foto|fotos|copia|copias|servidor|teléfono|ajustes|galería|subida|descargar|borrar|guardar|cancelar|crear|nombre|tamaño|fecha|estado|usuario|dispositivo|enlace|papelera|álbum|nota|notas|música|documentos|servicio|externa|paquete|nunca|última|activado|pendiente|conexión|pulsa|puede|todavía|seguridad|todos|cada|fuera|dentro|antes|después|también|este|esta|una|los|las|del|con|para|por|sin|desde|hasta|cuando|donde|hay|está|tiene|falta)(?![\p{L}])/iu.test(out))
    return s;
  return lead+out+trail;
}
function confirmUi(msg){return confirm(trUi(msg))}
let i18nApplying=false,i18nTimer=null;
function translateDom(root){
  if(!root||i18nApplying)return;
  i18nApplying=true;
  try{
    const en=locale()==='en';
    const walker=document.createTreeWalker(root,
      NodeFilter.SHOW_TEXT,{acceptNode(n){
        const p=n.parentElement;
        if(!p||p.closest('script,style,code,[data-i18n]'))
          return NodeFilter.FILTER_REJECT;
        return n.nodeValue.trim()?NodeFilter.FILTER_ACCEPT
          :NodeFilter.FILTER_REJECT;}});
    const nodes=[];
    while(walker.nextNode())nodes.push(walker.currentNode);
    nodes.forEach(n=>{
      if(n.__es===undefined)n.__es=n.nodeValue;
      n.nodeValue=en?trUi(n.__es):n.__es;});
    root.querySelectorAll&&root.querySelectorAll(
      '[placeholder],[title],[aria-label]').forEach(el=>{
      if(el.hasAttribute('data-i18n-placeholder'))return;
      ['placeholder','title','aria-label'].forEach(a=>{
        if(!el.hasAttribute(a))return;
        const k='__es_'+a;
        if(el[k]===undefined)el[k]=el.getAttribute(a);
        el.setAttribute(a,en?trUi(el[k]):el[k]);});});
  }finally{i18nApplying=false;}
}
new MutationObserver(muts=>{
  if(i18nApplying)return;
  muts.forEach(m=>{
    if(m.type==='characterData'&&m.target.__es!==undefined&&
       m.target.nodeValue!==trUi(m.target.__es)&&
       m.target.nodeValue!==m.target.__es)
      m.target.__es=m.target.nodeValue;});
  clearTimeout(i18nTimer);
  i18nTimer=setTimeout(()=>translateDom(document.body),30);
}).observe(document.body,{childList:true,subtree:true,
  characterData:true});

function applySetupLang(){const en=setupLocale()==='en';
 document.documentElement.lang=en?'en':'es';
 $('setupTitle').textContent=en?'NestStore · Setup assistant':
  'NestStore · Asistente de instalación';
 $('load').textContent=en?'View diagnostics':'Ver diagnóstico';
 const m=document.cookie.match(/(?:^|; )neststoreLang=([^;]*)/);
 $('langSel').value=m?decodeURIComponent(m[1]):'system';
 translateDom(document.body)}
$('langSel').addEventListener('change',()=>{
 prefSet('neststoreLang',$('langSel').value);
 applySetupLang()});
applySetupLang();
function escapeHtml(s){return String(s).replace(/[&<>"']/g,
  c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]))}
async function api(path,options={}){const r=await fetch(path,
 {...options,headers:{...(options.headers||{}),
 Authorization:'Bearer '+$('token').value,
 'Accept-Language':locale()}});
if(!r.ok){let msg='HTTP '+r.status;
 try{const j=await r.json();msg=j.error_localized||j.error||msg;
  if(typeof msg!=='string'||msg.length>300)msg='HTTP '+r.status;
 }catch(_){}
 throw new Error(msg)}return r.json()}
$('load').addEventListener('click',async()=>{try{
const s=await api('/api/v1/setup');
$('out').innerHTML='<p>Versión '+escapeHtml(s.version)+' · perfil '+
escapeHtml(s.profile)+' · compatible: '+
(s.compatible?'sí':'revisa avisos')+'</p>'+
s.steps.map(x=>'<p><span class="'+(x.ok?'ok':'warn')+'">'+
(x.ok?'✓':'!')+'</span> <b>'+escapeHtml(x.title)+'</b><br>'+
escapeHtml(x.detail)+'</p>').join('');
const p=await api('/api/v1/pairing');
$('pair').innerHTML='<p>Escanea o pega este texto en la app '+
'(Ajustes → Asistente), o deja que descubra el servidor en la '+
'misma Wi-Fi:</p><code>'+escapeHtml(p.qr_text)+
'</code><p class="muted">'+p.steps.map(escapeHtml).join('<br>')+'</p>';
$('rec').innerHTML=s.recovery.map(x=>'<p>'+escapeHtml(x)+'</p>').join('');
try{const c=await api('/api/cluster');
$('cluster').innerHTML='<p>Clúster <b>'+escapeHtml(c.cluster_name)+
'</b> · '+c.nodes.length+' nodo(s) · réplicas ×'+
escapeHtml(c.replica_factor)+' · '+c.objects.distinct_objects+
' objetos · '+(c.objects.under_replicated?'faltan réplicas de '+
c.objects.under_replicated+' objetos':'réplicas completas')+'</p>'+
c.nodes.map(n=>'<p>'+(n.online?'✓':'!')+' <b>'+escapeHtml(n.name)+
'</b> · '+escapeHtml(n.effective_role)+' · '+escapeHtml(n.status)+
(n.battery_percent!=null?' · batería '+escapeHtml(n.battery_percent)+'%':'')+
(n.temperature_c!=null?' · '+escapeHtml(n.temperature_c)+' °C':'')+
(n.compute&&n.compute.capabilities?' · cómputo: '+
escapeHtml((n.compute.capabilities.kinds||[]).join(', ')):'')+
'</p>').join('')+(c.compute?'<p>Cómputo distribuido: '+
c.compute.jobs.queued+' en cola · '+
(c.compute.jobs.running+c.compute.jobs.leased)+' ejecutándose · '+
c.compute.jobs.done+' hechos · '+c.compute.jobs.failed+' fallidos'+
(c.compute.policy_ok?'':' · en pausa: '+
escapeHtml(c.compute.policy_reasons.join('; ')))+'</p>':'');
}catch(e){$('cluster').textContent='Clúster no disponible: '+e.message}
try{const f=await api('/api/family');
$('family').innerHTML='<p>'+(f.users?f.users.length:1)+
' usuario(s) · '+f.spaces.length+' espacio(s) · acceso remoto: '+
escapeHtml(f.remote.mode)+(f.remote.endpoint_label?' ('+
escapeHtml(f.remote.endpoint_label)+')':'')+'</p>'+
(f.users?f.users.map(u=>'<p>'+(u.disabled?'!':'✓')+' <b>'+
escapeHtml(u.name)+'</b> · '+escapeHtml(u.role)+' · '+u.files+
' archivos · '+u.active_devices+' dispositivo(s) activo(s)</p>'
).join(''):'');
}catch(e){$('family').textContent='Familia no disponible: '+e.message}
}catch(e){$('out').textContent='Error: '+e.message+
' (¿frase correcta?)'}});
// El secreto de unión SOLO se genera al pulsar: cargar el
// diagnóstico no debe crear ni mostrar un código válido.
$('joinBtn').addEventListener('click',async()=>{try{
const qr=await fetch('/api/cluster/join-qr.png',{headers:
{Authorization:'Bearer '+$('token').value,
'Accept-Language':locale()}});
if(qr.ok){const blob=await qr.blob();
$('joinQr').src=URL.createObjectURL(blob);
$('joinQr').style.display='block';}
const jt=await api('/api/cluster/join-code',{method:'POST',
headers:{'Content-Type':'application/json'},body:'{}'})
.catch(()=>null);
if(jt)$('joinText').innerHTML=
'Sin cámara, pega este texto en la app:<br><code>'+
escapeHtml(jt.qr_text)+'</code>';
}catch(e){$('joinText').textContent='Error: '+e.message}});
</script></body></html>
"""


# Diccionario web ES->EN inyectado desde i18n.WEB_ES_EN.
import json as _json

from ..i18n import WEB_ES_EN as _WEB_ES_EN

_ui_dict_json = _json.dumps(_WEB_ES_EN, ensure_ascii=False)
INDEX_HTML = INDEX_HTML.replace("/*__UI_DICT__*/{}", _ui_dict_json)
SETUP_HTML = SETUP_HTML.replace("/*__UI_DICT__*/{}", _ui_dict_json)
