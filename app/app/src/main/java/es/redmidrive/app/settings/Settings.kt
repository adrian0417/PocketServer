package es.redmidrive.app.settings

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import es.redmidrive.app.FileSort
import es.redmidrive.app.FolderFilterScaffoldLogic
import es.redmidrive.app.FreeSpaceLogic
import es.redmidrive.app.GalleryLayout
import es.redmidrive.app.gallery.GalleryDensity
import es.redmidrive.app.gallery.GalleryNavigationScaffoldLogic
import es.redmidrive.app.NormalCredential
import es.redmidrive.app.PairingLogic
import es.redmidrive.app.PairingState
import es.redmidrive.app.ServerUrl
import es.redmidrive.app.StoredDeviceCredential
import es.redmidrive.app.UiKit
import es.redmidrive.app.UploadFilterConfig
import es.redmidrive.app.VerifiedBackupDownload
import es.redmidrive.app.cleanup.OfflinePolicy
import es.redmidrive.app.analysis.AnalysisPrefs
import es.redmidrive.app.sync.DiscoveryDiagnostic
import es.redmidrive.app.sync.SyncDiagnostic
import es.redmidrive.app.theme.ThemePalette
import es.redmidrive.app.theme.ThemePreference
import es.redmidrive.app.theme.ThemeStyle
import es.redmidrive.app.i18n.LangPref

/**
 * Configuración persistente. Los secretos (frase maestra y token de
 * dispositivo) se guardan cifrados con AES-GCM usando una clave del
 * Android Keystore (nunca sale del dispositivo); en SharedPreferences solo
 * quedan IV + texto cifrado en Base64. La frase maestra es transitoria:
 * solo se conserva hasta que el emparejamiento queda verificado.
 */
class Settings(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Apariencia Sistema/Claro/Oscuro (v1.14.0). Sin clave guardada se
     * sigue el sistema, como hasta ahora. Se guarda con commit(): el
     * cambio recrea la actividad al instante y debe sobrevivir a que
     * realme UI mate el proceso justo después.
     */
    /**
     * Idioma Sistema/Español/English (v1.37.0). commit(): el cambio
     * recrea la actividad y debe sobrevivir a que realme UI mate el
     * proceso justo después, como el tema.
     */
    var languagePreference: LangPref
        get() = LangPref.decode(prefs.getString(KEY_LANGUAGE, null))
        set(value) {
            prefs.edit().putString(KEY_LANGUAGE, value.storageValue)
                .commit()
        }

    var themePreference: ThemePreference
        get() = ThemePreference.decode(prefs.getString(KEY_THEME, null))
        set(value) {
            prefs.edit().putString(KEY_THEME, value.storageValue).commit()
        }

    /**
     * Estilo y paleta Aurora (v1.16.0). Sin clave guardada: Aurora
     * Material + Predeterminada, es decir, el aspecto anterior. commit()
     * como el modo: el cambio recrea la actividad al instante.
     */
    var themeStyle: ThemeStyle
        get() = ThemeStyle.decode(prefs.getString(KEY_STYLE, null))
        set(value) {
            prefs.edit().putString(KEY_STYLE, value.storageValue).commit()
        }

    var themePalette: ThemePalette
        get() = ThemePalette.decode(prefs.getString(KEY_PALETTE, null))
        set(value) {
            prefs.edit().putString(KEY_PALETTE, value.storageValue).commit()
        }

    /** Vista lista/cuadrícula y ordenación de Galería (v1.19.0). */
    var galleryLayout: GalleryLayout
        get() = GalleryLayout.decode(
            prefs.getString(KEY_GALLERY_LAYOUT, null))
        set(value) {
            prefs.edit().putString(KEY_GALLERY_LAYOUT, value.wire).apply()
        }

    /** Densidad de cuadrícula Pequeña/Mediana/Grande (v1.29.0). */
    var galleryDensity: GalleryDensity
        get() = GalleryDensity.decode(
            prefs.getString(KEY_GALLERY_DENSITY, null))
        set(value) {
            // commit(): sobrevive a que realme UI mate el proceso.
            prefs.edit().putString(KEY_GALLERY_DENSITY, value.wire)
                .commit()
        }

    /** Orden elegido por Adrian; null = defecto de cada vista. */
    var gallerySortOrNull: FileSort?
        get() = prefs.getString(KEY_GALLERY_SORT, null)
            ?.let { FileSort.decode(it) }
        set(value) {
            if (value == null) {
                prefs.edit().remove(KEY_GALLERY_SORT).apply()
            } else {
                prefs.edit().putString(KEY_GALLERY_SORT, value.wire)
                    .apply()
            }
        }

    var gallerySort: FileSort
        get() = FileSort.decode(prefs.getString(KEY_GALLERY_SORT, null))
        set(value) {
            prefs.edit().putString(KEY_GALLERY_SORT, value.wire).apply()
        }

    /** Caché offline (v1.20.0): opt-in, límite y última sync. */
    var offlineEnabled: Boolean
        get() = prefs.getBoolean(KEY_OFFLINE_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_OFFLINE_ENABLED, value)
            .commit().let { }

    var offlineLimitBytes: Long
        get() = OfflinePolicy.decodeLimit(
            prefs.getLong(KEY_OFFLINE_LIMIT, OfflinePolicy.DEFAULT_LIMIT_BYTES))
        set(value) = prefs.edit()
            .putLong(KEY_OFFLINE_LIMIT, OfflinePolicy.decodeLimit(value))
            .commit().let { }

    var offlineLastSyncMs: Long
        get() = prefs.getLong(KEY_OFFLINE_LAST_SYNC, 0L)
        set(value) = prefs.edit().putLong(KEY_OFFLINE_LAST_SYNC, value)
            .apply()

    /**
     * Análisis derivado local (v1.25.0, C1): opt-in por tipo, apagado
     * por defecto, solo Wi-Fi y cargando salvo que Adrian lo cambie.
     */
    var analysisPrefs: AnalysisPrefs
        get() = AnalysisPrefs(
            phashEnabled = prefs.getBoolean(KEY_ANALYSIS_PHASH, false),
            ocrEnabled = prefs.getBoolean(KEY_ANALYSIS_OCR, false),
            labelsEnabled = prefs.getBoolean(KEY_ANALYSIS_LABELS, false),
            wifiOnly = prefs.getBoolean(KEY_ANALYSIS_WIFI, true),
            chargingOnly = prefs.getBoolean(KEY_ANALYSIS_CHARGING, true)
        )
        set(value) {
            prefs.edit()
                .putBoolean(KEY_ANALYSIS_PHASH, value.phashEnabled)
                .putBoolean(KEY_ANALYSIS_OCR, value.ocrEnabled)
                .putBoolean(KEY_ANALYSIS_LABELS, value.labelsEnabled)
                .putBoolean(KEY_ANALYSIS_WIFI, value.wifiOnly)
                .putBoolean(KEY_ANALYSIS_CHARGING, value.chargingOnly)
                .commit()
        }

    var analysisLastSummary: String
        get() = prefs.getString(KEY_ANALYSIS_SUMMARY, "") ?: ""
        set(value) = prefs.edit()
            .putString(KEY_ANALYSIS_SUMMARY, value).apply()

    /** Bloque C2 (v1.26.0): tema CSV importado, accesibilidad,
     * notificaciones inteligentes y estado anti-spam. */
    var customThemeCsv: String
        get() = prefs.getString(KEY_CUSTOM_THEME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_THEME, value)
            .commit().let { }

    var highContrast: Boolean
        get() = prefs.getBoolean(KEY_HIGH_CONTRAST, false)
        set(value) = prefs.edit().putBoolean(KEY_HIGH_CONTRAST, value)
            .commit().let { }

    var smartNotifications: Boolean
        get() = prefs.getBoolean(KEY_SMART_NOTIF, true)
        set(value) = prefs.edit().putBoolean(KEY_SMART_NOTIF, value)
            .apply()

    var lastNotificationKey: String
        get() = prefs.getString(KEY_LAST_NOTIF_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_NOTIF_KEY, value)
            .apply()

    var selectiveLastSummary: String
        get() = prefs.getString(KEY_SELECTIVE_SUMMARY, "") ?: ""
        set(value) = prefs.edit()
            .putString(KEY_SELECTIVE_SUMMARY, value).apply()

    var serverUrl: String
        get() = prefs.getString(KEY_URL, ServerUrl.DEFAULT) ?: ServerUrl.DEFAULT
        set(value) = prefs.edit().putString(KEY_URL, value).apply()

    var autoSync: Boolean
        get() = prefs.getBoolean(KEY_AUTO, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO, value).apply()

    var includeExisting: Boolean
        get() = prefs.getBoolean(KEY_INCLUDE_EXISTING, false)
        set(value) = prefs.edit().putBoolean(KEY_INCLUDE_EXISTING, value).apply()

    /**
     * Vídeos automáticos: desactivado por defecto. Solo vídeos nuevos desde
     * [videoActivationEpochSec]; nunca se sube el histórico de golpe.
     */
    var includeVideos: Boolean
        get() = prefs.getBoolean(KEY_INCLUDE_VIDEOS, false)
        set(value) = prefs.edit().putBoolean(KEY_INCLUDE_VIDEOS, value).apply()

    var videoActivationEpochSec: Long
        get() = prefs.getLong(KEY_VIDEO_ACTIVATION, 0L)
        set(value) = prefs.edit().putLong(KEY_VIDEO_ACTIVATION, value).apply()

    /**
     * Históricos por tipo: solo se activan tras la previsualización
     * controlada y su confirmación explícita (v1.11.0). Por defecto
     * ninguno: actualizar la app nunca dispara una subida histórica.
     */
    var includeExistingVideos: Boolean
        get() = prefs.getBoolean(KEY_INCLUDE_EXISTING_VIDEOS, false)
        set(value) = prefs.edit().putBoolean(KEY_INCLUDE_EXISTING_VIDEOS, value).apply()

    var includeExistingAudio: Boolean
        get() = prefs.getBoolean(KEY_INCLUDE_EXISTING_AUDIO, false)
        set(value) = prefs.edit().putBoolean(KEY_INCLUDE_EXISTING_AUDIO, value).apply()

    var includeExistingFiles: Boolean
        get() = prefs.getBoolean(KEY_INCLUDE_EXISTING_FILES, false)
        set(value) = prefs.edit().putBoolean(KEY_INCLUDE_EXISTING_FILES, value).apply()

    /** Corte para audio/documentos nuevos al activar su categoría. */
    var audioActivationEpochSec: Long
        get() = prefs.getLong(KEY_AUDIO_ACTIVATION, 0L)
        set(value) = prefs.edit().putLong(KEY_AUDIO_ACTIVATION, value).apply()

    var fileActivationEpochSec: Long
        get() = prefs.getLong(KEY_FILE_ACTIVATION, 0L)
        set(value) = prefs.edit().putLong(KEY_FILE_ACTIVATION, value).apply()

    /**
     * Filtros de subida (carpetas locales + formatos). Sin clave guardada
     * se devuelve el default, que conserva el comportamiento anterior:
     * la migración no pierde token, frase ni el resto de ajustes.
     */
    var uploadFilters: UploadFilterConfig
        get() = UploadFilterConfig.decode(prefs.getString(KEY_UPLOAD_FILTERS, null))
        set(value) {
            saveUploadFilters(value)
        }

    /**
     * Guarda filtros con commit(): un toggle debe sobrevivir a que
     * realme UI mate el proceso justo después. Con apply() la selección
     * podía reaparecer desactivada al reabrir si el flush no llegó.
     */
    fun saveUploadFilters(value: UploadFilterConfig): Boolean {
        val encoded = value.encode()
        if (!prefs.edit().putString(KEY_UPLOAD_FILTERS, encoded).commit()) {
            return false
        }
        // Verificación de ida y vuelta: lo releído debe ser exactamente
        // lo guardado; si no, la UI revierte el toggle y lo dice.
        return prefs.getString(KEY_UPLOAD_FILTERS, null) == encoded &&
            UploadFilterConfig.decode(encoded) ==
            UploadFilterConfig.decode(value.encode())
    }

    /** Última acción sobre filtros y resultado de guardado (sin secretos). */
    var filterLastAction: String
        get() = prefs.getString(KEY_FILTER_LAST_ACTION, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_FILTER_LAST_ACTION, value).commit()
        }

    /**
     * Scaffold del filtro de carpetas desplegado o no (v1.12.2). Solo
     * presentación: plegado por defecto y recordado entre sesiones;
     * nunca afecta a las reglas guardadas.
     */
    var filterFoldersExpanded: Boolean
        get() = prefs.getBoolean(
            KEY_FILTER_FOLDERS_EXPANDED,
            FolderFilterScaffoldLogic.DEFAULT_EXPANDED
        )
        set(value) {
            prefs.edit().putBoolean(KEY_FILTER_FOLDERS_EXPANDED, value).commit()
        }

    /** Scaffolds de navegación de Galería (v1.28.0), plegados por defecto. */
    var galleryExploreExpanded: Boolean
        get() = prefs.getBoolean(
            KEY_GALLERY_EXPLORE_EXPANDED,
            GalleryNavigationScaffoldLogic.DEFAULT_EXPLORE_EXPANDED)
        set(value) {
            prefs.edit().putBoolean(KEY_GALLERY_EXPLORE_EXPANDED, value).commit()
        }

    var galleryToolsExpanded: Boolean
        get() = prefs.getBoolean(
            KEY_GALLERY_TOOLS_EXPANDED,
            GalleryNavigationScaffoldLogic.DEFAULT_TOOLS_EXPANDED)
        set(value) {
            prefs.edit().putBoolean(KEY_GALLERY_TOOLS_EXPANDED, value).commit()
        }

    var homeStarredExpanded: Boolean
        get() = prefs.getBoolean(
            KEY_HOME_STARRED_EXPANDED,
            GalleryNavigationScaffoldLogic.DEFAULT_HOME_STARRED_EXPANDED)
        set(value) {
            prefs.edit().putBoolean(KEY_HOME_STARRED_EXPANDED, value).commit()
        }

    var homeSharedExpanded: Boolean
        get() = prefs.getBoolean(
            KEY_HOME_SHARED_EXPANDED,
            GalleryNavigationScaffoldLogic.DEFAULT_HOME_SHARED_EXPANDED)
        set(value) {
            prefs.edit().putBoolean(KEY_HOME_SHARED_EXPANDED, value).commit()
        }

    var homeActivityExpanded: Boolean
        get() = prefs.getBoolean(
            KEY_HOME_ACTIVITY_EXPANDED,
            GalleryNavigationScaffoldLogic.DEFAULT_HOME_ACTIVITY_EXPANDED)
        set(value) {
            prefs.edit().putBoolean(KEY_HOME_ACTIVITY_EXPANDED, value).commit()
        }

    /**
     * Secciones de Ajustes desplegadas (v1.30.0). Solo presentación:
     * plegar/buscar nunca cambia un ajuste. Se guarda el conjunto
     * exacto con commit() para sobrevivir a muerte del proceso, y
     * alternar una sección no reescribe las demás.
     */
    var settingsSectionsExpanded: Set<SettingsScaffoldLogic.Section>
        get() = SettingsScaffoldLogic.decodeExpanded(
            prefs.getString(KEY_SETTINGS_SECTIONS_EXPANDED, null)
        )
        set(value) {
            prefs.edit().putString(
                KEY_SETTINGS_SECTIONS_EXPANDED,
                SettingsScaffoldLogic.encodeExpanded(value)
            ).commit()
        }

    /** Diagnóstico del último escaneo filtrado (sin secretos). */
    var filterDiagnostic: String
        get() = prefs.getString(KEY_FILTER_DIAGNOSTIC, "") ?: ""
        set(value) = prefs.edit().putString(KEY_FILTER_DIAGNOSTIC, value).apply()

    /**
     * Carpeta destino elegida para «Subir archivo» mientras el selector SAF
     * está abierto (sobrevive a muerte del proceso). "" = sin elección
     * pendiente; [ROOT_FOLDER] = raíz; otro valor = folder_id del servidor.
     */
    var pendingUploadFolderId: String
        get() = prefs.getString(KEY_PENDING_UPLOAD_FOLDER, "") ?: ""
        set(value) { prefs.edit().putString(KEY_PENDING_UPLOAD_FOLDER, value).commit() }

    var pendingUploadFolderLabel: String
        get() = prefs.getString(KEY_PENDING_UPLOAD_LABEL, "Raíz") ?: "Raíz"
        set(value) { prefs.edit().putString(KEY_PENDING_UPLOAD_LABEL, value).commit() }

    /**
     * Álbum destino lógico elegido para «Subir archivo» / «Subir a
     * este álbum» mientras el selector SAF está abierto (v1.22.0).
     * "" = sin álbum. Se limpia en subida genérica sin álbum, nueva
     * versión, cancelación SAF y al encolar: nunca contamina otra
     * subida. Solo id+nombre visible, nada secreto.
     */
    var pendingUploadAlbumId: String
        get() = prefs.getString(KEY_PENDING_UPLOAD_ALBUM, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_PENDING_UPLOAD_ALBUM, value)
                .commit()
        }

    var pendingUploadAlbumLabel: String
        get() = prefs.getString(KEY_PENDING_UPLOAD_ALBUM_LABEL, "") ?: ""
        set(value) {
            prefs.edit()
                .putString(KEY_PENDING_UPLOAD_ALBUM_LABEL, value)
                .commit()
        }

    /** Fija o limpia el álbum pendiente de forma atómica (commit). */
    fun setPendingUploadAlbum(albumId: String?, albumLabel: String?) {
        prefs.edit()
            .putString(KEY_PENDING_UPLOAD_ALBUM, albumId.orEmpty())
            .putString(
                KEY_PENDING_UPLOAD_ALBUM_LABEL, albumLabel.orEmpty())
            .commit()
    }

    fun clearPendingUploadAlbum() = setPendingUploadAlbum(null, null)

    /** Archivo del Drive cuya descarga SAF («Guardar copia») está pendiente. */
    /** Archivo destino de «Subir nueva versión» con SAF abierto. */
    var pendingVersionFileId: String
        get() = prefs.getString(KEY_PENDING_VERSION_FILE, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_PENDING_VERSION_FILE, value)
                .commit()
        }

    var pendingVersionFileName: String
        get() = prefs.getString(KEY_PENDING_VERSION_NAME, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_PENDING_VERSION_NAME, value)
                .commit()
        }

    var pendingSaveFileId: String
        get() = prefs.getString(KEY_PENDING_SAVE_FILE, "") ?: ""
        set(value) { prefs.edit().putString(KEY_PENDING_SAVE_FILE, value).commit() }

    /** La descarga SAF pendiente es el vídeo de una foto en movimiento. */
    /** Ids de la selección cuya descarga ZIP SAF está pendiente. */
    var pendingSaveSelectionIds: List<String>
        get() = (prefs.getString(KEY_PENDING_SAVE_SELECTION, "") ?: "")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }
        set(value) {
            prefs.edit()
                .putString(KEY_PENDING_SAVE_SELECTION, value.joinToString(","))
                .commit()
        }

    var pendingSaveMotion: Boolean
        get() = prefs.getBoolean(KEY_PENDING_SAVE_MOTION, false)
        set(value) {
            prefs.edit().putBoolean(KEY_PENDING_SAVE_MOTION, value).commit()
        }

    /**
     * Instante (epoch, segundos) desde el que cuentan las fotos "nuevas".
     * Se fija la primera vez que se activa la subida automática; así, por
     * defecto no se sube todo el carrete histórico.
     */
    var activationEpochSec: Long
        get() = prefs.getLong(KEY_ACTIVATION, 0L)
        set(value) = prefs.edit().putLong(KEY_ACTIVATION, value).apply()

    var lastSyncSummary: String
        get() = prefs.getString(KEY_LAST_SUMMARY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_SUMMARY, value).apply()

    /** Identidad no secreta del servidor, fijada tras /health + /api/stats OK. */
    var pinnedServerId: String
        get() = prefs.getString(KEY_SERVER_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_SERVER_ID, value).apply()

    var discoverySummary: String
        get() = prefs.getString(KEY_DISCOVERY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DISCOVERY, value).apply()

    var lastStatsSummary: String
        get() = prefs.getString(KEY_LAST_STATS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_STATS, value).apply()

    /** Diagnóstico del último descubrimiento LAN (sin secretos). */
    var discoveryDiagnostic: DiscoveryDiagnostic?
        get() = DiscoveryDiagnostic.decode(
            prefs.getString(KEY_DISCOVERY_DIAGNOSTIC, "") ?: ""
        )
        set(value) {
            prefs.edit()
                .putString(KEY_DISCOVERY_DIAGNOSTIC, value?.encode() ?: "")
                .apply()
        }

    /** Últimas sincronizaciones con origen (manual/automática), sin secretos. */
    fun syncDiagnostics(): List<SyncDiagnostic> =
        SyncDiagnostic.decodeAll(prefs.getString(KEY_SYNC_DIAGNOSTICS, "") ?: "")

    fun recordSyncDiagnostic(diagnostic: SyncDiagnostic) {
        val updated = (listOf(diagnostic) + syncDiagnostics())
            .take(SyncDiagnostic.MAX_SYNC_DIAGNOSTICS)
        prefs.edit()
            .putString(KEY_SYNC_DIAGNOSTICS, SyncDiagnostic.encodeAll(updated))
            .apply()
    }

    /** Último trigger MediaStore observado / encolado (epoch ms). */
    var lastContentTriggerAtMs: Long
        get() = prefs.getLong(KEY_CONTENT_TRIGGER_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_CONTENT_TRIGGER_AT, value).apply()

    var lastContentSyncEnqueueMs: Long
        get() = prefs.getLong(KEY_CONTENT_SYNC_ENQUEUE, 0L)
        set(value) = prefs.edit().putLong(KEY_CONTENT_SYNC_ENQUEUE, value).apply()

    /**
     * Descargas de paquetes de backup verificadas en este teléfono (id,
     * tamaño, SHA-256, nombre visible del destino; nada secreto). Permite
     * confirmar la copia externa tras copiar el paquete fuera, aunque la
     * app se haya cerrado entre la descarga y la confirmación.
     */
    fun verifiedBackups(): List<VerifiedBackupDownload> =
        VerifiedBackupDownload.decodeAll(prefs.getString(KEY_VERIFIED_BACKUPS, "") ?: "")

    /** Registra una descarga verificada con commit(): debe sobrevivir a un cierre inmediato. */
    fun markBackupVerified(record: VerifiedBackupDownload) {
        val updated = VerifiedBackupDownload.upsert(verifiedBackups(), record)
        prefs.edit()
            .putString(KEY_VERIFIED_BACKUPS, VerifiedBackupDownload.encodeAll(updated))
            .commit()
    }

    /**
     * Id del paquete cuya descarga SAF está pendiente de elegir destino.
     * Sobrevive a rotación/muerte del proceso mientras el selector de
     * archivos está abierto; se limpia al recibir el resultado.
     */
    var pendingBackupDownloadId: String
        get() = prefs.getString(KEY_PENDING_BACKUP, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_PENDING_BACKUP, value).commit()
        }

    /**
     * versionCode con el que ya corrió la pasada ligera automática de
     * reconciliación taken_at (solo DONE con SHA). 0 = nunca; tras
     * actualizar la app se repite una vez al conectar, sin hashear.
     */
    var takenAtReconcileDoneVersion: Int
        get() = prefs.getInt(KEY_TAKEN_AT_RECONCILE_VERSION, 0)
        set(value) {
            prefs.edit().putInt(KEY_TAKEN_AT_RECONCILE_VERSION, value).commit()
        }

    /** Último resumen de recuperación de fechas (sin secretos). */
    var takenAtReconcileSummary: String
        get() = prefs.getString(KEY_TAKEN_AT_RECONCILE_SUMMARY, "") ?: ""
        set(value) = prefs.edit()
            .putString(KEY_TAKEN_AT_RECONCILE_SUMMARY, value).apply()

    /**
     * Petición de «Liberar espacio» ya lanzada al diálogo del sistema
     * (v1.15.0), codificada por FreeSpaceLogic sin secretos. Sobrevive
     * a muerte del proceso con el diálogo abierto para poder verificar
     * el resultado archivo a archivo al volver. "" = ninguna pendiente.
     */
    var pendingFreeSpace: String
        get() = prefs.getString(KEY_PENDING_FREE_SPACE, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_PENDING_FREE_SPACE, value).commit()
        }

    /** Último informe de «Liberar espacio» (sin secretos). */
    var lastFreeSpaceSummary: String
        get() = prefs.getString(KEY_LAST_FREE_SPACE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_FREE_SPACE, value).apply()

    // ---- Credenciales: frase maestra (transitoria) y token de dispositivo ----

    /** ¿Hay frase maestra guardada? Solo hasta verificar el emparejamiento. */
    fun hasMasterPassphrase(): Boolean = prefs.contains(KEY_PASSPHRASE)

    @Deprecated("Usa hasMasterPassphrase/hasNormalCredential")
    fun hasPassphrase(): Boolean = hasMasterPassphrase()

    fun saveMasterPassphrase(passphrase: String) {
        saveEncrypted(KEY_PASSPHRASE, passphrase)
        // Una maestra nueva reabre el emparejamiento: ya no es «revocado sin salida».
        if (deviceRevoked) deviceRevoked = false
    }

    @Deprecated("Usa saveMasterPassphrase")
    fun savePassphrase(passphrase: String) = saveMasterPassphrase(passphrase)

    /** Frase maestra descifrada o null si no hay ninguna guardada. */
    fun masterPassphrase(): String? = readEncrypted(KEY_PASSPHRASE)

    @Deprecated("Usa masterPassphrase/normalCredential")
    fun passphrase(): String? = masterPassphrase()

    /** Borra la maestra guardada (solo tras verificar el token). */
    fun clearMasterPassphrase() {
        prefs.edit().remove(KEY_PASSPHRASE).commit()
    }

    /**
     * Credencial de dispositivo guardada (token+id+nombre+verified, todo
     * cifrado como un único registro) o null si no hay emparejamiento.
     */
    fun deviceCredential(): StoredDeviceCredential? =
        readEncrypted(KEY_DEVICE_CREDENTIAL)?.let(StoredDeviceCredential::decode)

    /** Guarda el registro con commit(): debe sobrevivir a un cierre inmediato. */
    fun saveDeviceCredential(credential: StoredDeviceCredential) {
        saveEncrypted(KEY_DEVICE_CREDENTIAL, credential.encode(), commit = true)
        preferredDeviceName = credential.name
    }

    /** Descarta el token local (401/revocación). Conserva el nombre preferido. */
    fun clearDeviceCredential() {
        prefs.edit().remove(KEY_DEVICE_CREDENTIAL).commit()
    }

    /**
     * Nombre preferido para este dispositivo (no secreto): se reutiliza al
     * re-emparejar tras una revocación para no volver al nombre de fábrica.
     */
    var preferredDeviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DEVICE_NAME, value).apply()

    /** Último 401 del token sin maestra: estado «revocado/no emparejado». */
    var deviceRevoked: Boolean
        get() = prefs.getBoolean(KEY_DEVICE_REVOKED, false)
        set(value) { prefs.edit().putBoolean(KEY_DEVICE_REVOKED, value).commit() }

    /** Asistente de instalación completado (no reabrir solo). */
    var setupWizardDone: Boolean
        get() = prefs.getBoolean(KEY_SETUP_WIZARD_DONE, false)
        set(value) = prefs.edit()
            .putBoolean(KEY_SETUP_WIZARD_DONE, value).apply()

    /** Último resultado del emparejamiento automático (sin secretos). */
    var pairingSummary: String
        get() = prefs.getString(KEY_PAIRING_SUMMARY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PAIRING_SUMMARY, value).apply()

    /**
     * Credencial para el uso normal: token verificado si existe; si no, la
     * frase maestra guardada (transición). Nunca un token pendiente.
     */
    fun normalCredential(): NormalCredential? =
        PairingLogic.normalCredential(deviceCredential(), masterPassphrase())

    fun hasNormalCredential(): Boolean = normalCredential() != null

    fun pairingState(): PairingState = PairingLogic.state(
        stored = deviceCredential(),
        hasMaster = hasMasterPassphrase(),
        revokedKnown = deviceRevoked
    )

    // ---- Cifrado compartido (AES-GCM + Android Keystore) ----

    private fun saveEncrypted(key: String, plaintext: String, commit: Boolean = false) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        val stored = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(
                cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8)),
                Base64.NO_WRAP
            )
        val editor = prefs.edit().putString(key, stored)
        if (commit) editor.commit() else editor.apply()
    }

    private fun readEncrypted(key: String): String? {
        val stored = prefs.getString(key, null) ?: return null
        return try {
            val (ivB64, dataB64) = stored.split(":", limit = 2)
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val data = Base64.decode(dataB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(data), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    private fun keystoreKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let {
            return it.secretKey
        }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val PREFS = "redmi_drive_settings"
        private const val KEY_URL = "server_url"
        private const val KEY_THEME = "theme_preference"
        private const val KEY_LANGUAGE = "language_preference"
        private const val KEY_STYLE = "theme_style"
        private const val KEY_PALETTE = "theme_palette"
        private const val KEY_GALLERY_LAYOUT = "gallery_layout"
        private const val KEY_GALLERY_DENSITY = "gallery_density"
        private const val KEY_GALLERY_SORT = "gallery_sort"
        private const val KEY_OFFLINE_ENABLED = "offline_enabled"
        private const val KEY_ANALYSIS_PHASH = "analysis_phash_enabled"
        private const val KEY_ANALYSIS_OCR = "analysis_ocr_enabled"
        private const val KEY_ANALYSIS_LABELS = "analysis_labels_enabled"
        private const val KEY_ANALYSIS_WIFI = "analysis_wifi_only"
        private const val KEY_ANALYSIS_CHARGING = "analysis_charging_only"
        private const val KEY_ANALYSIS_SUMMARY = "analysis_last_summary"
        private const val KEY_OFFLINE_LIMIT = "offline_limit_bytes"
        private const val KEY_OFFLINE_LAST_SYNC = "offline_last_sync_ms"

        /**
         * Lectura temprana para attachBaseContext(), antes de que exista
         * la actividad: misma preferencia, sin construir Settings entero.
         */
        /** Lectura temprana de idioma (attachBaseContext/widget). */
        fun readLanguagePreference(context: Context): LangPref {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return LangPref.decode(prefs.getString(KEY_LANGUAGE, null))
        }

        fun readThemePreference(context: Context): ThemePreference {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return ThemePreference.decode(prefs.getString(KEY_THEME, null))
        }

        /** Lectura temprana de paleta (attachBaseContext / UiKit). */
        fun readPalette(context: Context): ThemePalette {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return ThemePalette.decode(prefs.getString(KEY_PALETTE, null))
        }

        /** Lectura temprana de estilo (attachBaseContext). */
        fun readCustomThemeCsv(context: Context): String {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return prefs.getString("custom_theme_csv", "") ?: ""
        }

        fun readHighContrast(context: Context): Boolean {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return prefs.getBoolean("high_contrast", false)
        }

        fun readStyle(context: Context): ThemeStyle {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return ThemeStyle.decode(prefs.getString(KEY_STYLE, null))
        }
        private const val KEY_AUTO = "auto_sync"
        private const val KEY_INCLUDE_EXISTING = "include_existing"
        private const val KEY_INCLUDE_VIDEOS = "include_videos"
        private const val KEY_VIDEO_ACTIVATION = "video_activation_epoch_sec"
        private const val KEY_INCLUDE_EXISTING_VIDEOS = "include_existing_videos"
        private const val KEY_INCLUDE_EXISTING_AUDIO = "include_existing_audio"
        private const val KEY_INCLUDE_EXISTING_FILES = "include_existing_files"
        private const val KEY_AUDIO_ACTIVATION = "audio_activation_epoch_sec"
        private const val KEY_FILE_ACTIVATION = "file_activation_epoch_sec"
        private const val KEY_UPLOAD_FILTERS = "upload_filters_v1"
        private const val KEY_FILTER_DIAGNOSTIC = "filter_diagnostic"
        private const val KEY_FILTER_LAST_ACTION = "filter_last_action"
        private const val KEY_FILTER_FOLDERS_EXPANDED =
            "filter_folders_expanded"
        private const val KEY_GALLERY_EXPLORE_EXPANDED =
            "gallery_explore_expanded"
        private const val KEY_GALLERY_TOOLS_EXPANDED =
            "gallery_tools_expanded"
        private const val KEY_HOME_STARRED_EXPANDED =
            "home_starred_expanded"
        private const val KEY_HOME_SHARED_EXPANDED =
            "home_shared_expanded"
        private const val KEY_HOME_ACTIVITY_EXPANDED =
            "home_activity_expanded"
        private const val KEY_SETTINGS_SECTIONS_EXPANDED =
            "settings_sections_expanded"
        private const val KEY_PENDING_UPLOAD_FOLDER = "pending_upload_folder_id"
        private const val KEY_PENDING_UPLOAD_LABEL = "pending_upload_folder_label"
        private const val KEY_PENDING_UPLOAD_ALBUM =
            "pending_upload_album_id"
        private const val KEY_PENDING_UPLOAD_ALBUM_LABEL =
            "pending_upload_album_label"
        private const val KEY_PENDING_VERSION_FILE =
            "pending_version_file_id"
        private const val KEY_PENDING_VERSION_NAME =
            "pending_version_file_name"
        private const val KEY_PENDING_SAVE_FILE = "pending_save_file_id"
        private const val KEY_PENDING_SAVE_MOTION = "pending_save_motion"
        private const val KEY_PENDING_SAVE_SELECTION = "pending_save_selection_ids"
        const val ROOT_FOLDER = "__root__"
        private const val KEY_ACTIVATION = "activation_epoch_sec"
        private const val KEY_LAST_SUMMARY = "last_sync_summary"
        private const val KEY_LAST_STATS = "last_stats_summary"
        private const val KEY_SERVER_ID = "pinned_server_id"
        private const val KEY_DISCOVERY = "discovery_summary"
        private const val KEY_DISCOVERY_DIAGNOSTIC = "discovery_diagnostic"
        private const val KEY_SYNC_DIAGNOSTICS = "sync_diagnostics"
        private const val KEY_CONTENT_TRIGGER_AT = "content_trigger_at_ms"
        private const val KEY_CONTENT_SYNC_ENQUEUE = "content_sync_enqueue_ms"
        private const val KEY_VERIFIED_BACKUPS = "verified_backup_downloads"
        private const val KEY_PENDING_BACKUP = "pending_backup_download_id"
        private const val KEY_PENDING_FREE_SPACE = "pending_free_space_v1"
        private const val KEY_LAST_FREE_SPACE = "last_free_space_summary"
        private const val KEY_PASSPHRASE = "passphrase_encrypted"
        private const val KEY_DEVICE_CREDENTIAL = "device_credential_encrypted"
        private const val KEY_DEVICE_NAME = "preferred_device_name"
        private const val KEY_DEVICE_REVOKED = "device_revoked"
        private const val KEY_PAIRING_SUMMARY = "pairing_summary"
        private const val KEY_SETUP_WIZARD_DONE = "setup_wizard_done"
        private const val KEY_TAKEN_AT_RECONCILE_VERSION =
            "taken_at_reconcile_done_version"
        private const val KEY_TAKEN_AT_RECONCILE_SUMMARY =
            "taken_at_reconcile_summary"
        private const val KEY_ALIAS = "redmi_drive_passphrase_key"
        private const val KEY_CUSTOM_THEME = "custom_theme_csv"
        private const val KEY_HIGH_CONTRAST = "high_contrast"
        private const val KEY_SMART_NOTIF = "smart_notifications"
        private const val KEY_LAST_NOTIF_KEY = "last_notification_key"
        private const val KEY_SELECTIVE_SUMMARY = "selective_summary"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
