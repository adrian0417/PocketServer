package es.redmidrive.app.offline

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import es.redmidrive.app.DriveClient
import es.redmidrive.app.DriveException
import es.redmidrive.app.DriveFile
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.cleanup.OfflineEntry
import es.redmidrive.app.cleanup.OfflineKind
import es.redmidrive.app.cleanup.OfflineLogic
import es.redmidrive.app.cleanup.OfflinePolicy

/**
 * Caché offline privada (v1.20.0): favoritos/recientes en
 * filesDir/offline (almacenamiento interno de la app, sin backup
 * Android), índice JSON atómico y blobs por archivo/kind.
 *
 * Política (OfflinePolicy): miniatura/preview si existen y original
 * solo pequeño (≤25 MiB); descarga SOLO por Wi-Fi; límite configurable
 * con eviction LRU (favoritos los últimos); cada blob se verifica por
 * tamaño y SHA-256 al guardar y al leer. Es caché: vaciarla no borra
 * originales de NestStore ni del teléfono, y no es copia de seguridad.
 */
class OfflineCache(context: Context) {
    private val root = File(context.applicationContext.filesDir, "offline")
    private val blobsDir = File(root, "blobs")
    private val indexFile = File(root, "index.json")

    data class Summary(
        val entries: Int,
        val bytes: Long,
        val downloaded: Int,
        val skipped: Int,
        val evicted: Int
    )

    @Synchronized
    fun entries(): List<OfflineEntry> {
        if (!indexFile.isFile) return emptyList()
        return runCatching {
            val array = JSONObject(indexFile.readText())
                .optJSONArray("entries") ?: JSONArray()
            (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let(::decodeEntry)
            }.filter { entry ->
                // Solo entradas con al menos un blob presente.
                entry.blobs.keys.any { blobFile(entry.fileId, it).isFile }
            }.sortedWith(
                compareByDescending<OfflineEntry> { it.favorite }
                    .thenByDescending { it.createdAtSec }
            )
        }.getOrDefault(emptyList())
    }

    fun totalBytes(): Long = OfflineLogic.totalBytes(entries())

    @Synchronized
    /** Aplica un límite menor ya: eviction LRU, favoritos últimos. */
    fun enforceLimit(limitBytes: Long): Int {
        val current = entries()
        val evict = OfflineLogic.evictions(current, limitBytes)
        if (evict.isEmpty()) return 0
        val remaining = current.filterNot { it.fileId in evict }
        for (entry in current.filter { it.fileId in evict }) {
            removeEntry(entry)
        }
        saveIndex(remaining)
        return evict.size
    }

    fun clear(): Int {
        val count = entries().size
        root.deleteRecursively()
        return count
    }

    /** Blob verificado (tamaño+hash) o null si falta/corrupto. */
    @Synchronized
    fun blob(entry: OfflineEntry, kind: OfflineKind): File? {
        val file = blobFile(entry.fileId, kind.wire)
        val expectedSize = entry.blobs[kind.wire] ?: return null
        if (!file.isFile || file.length() != expectedSize) return null
        val expectedHash = entry.blobHashes[kind.wire]
        if (expectedHash != null && sha256(file) != expectedHash) {
            file.delete()
            return null
        }
        touch(entry.fileId)
        return file
    }

    /** Mejor blob para ver sin conexión: preview > original > thumb. */
    fun bestBlob(entry: OfflineEntry): Pair<OfflineKind, File>? {
        for (kind in listOf(
            OfflineKind.PREVIEW, OfflineKind.ORIGINAL,
            OfflineKind.THUMBNAIL
        )) {
            blob(entry, kind)?.let { return kind to it }
        }
        return null
    }

    /**
     * Sincroniza favoritos/recientes. Exige Wi-Fi: con datos móviles
     * o sin red lanza DriveException(0) sin descargar nada.
     */
    @Synchronized
    fun sync(
        context: Context,
        repository: GalleryRepository,
        limitBytes: Long,
        onProgress: (String) -> Unit = {}
    ): Summary {
        if (!isWifi(context)) {
            throw DriveException(
                0, "La caché offline solo se actualiza por Wi-Fi.")
        }
        val (files, reasons) = repository.offlineManifest()
        return syncFiles(
            context, repository,
            OfflinePolicy.prioritize(files, reasons),
            limitBytes, wifiOnly = true, evictOthers = true, onProgress)
    }

    /**
     * Sync selectiva (C2): descarga SOLO los archivos fijados
     * (carpetas/álbumes) con cuota dura y Wi-Fi opcional, reutilizando
     * blobs verificados por SHA-256. No expulsa el resto de la caché
     * ni toca originales: es copia local, no bidireccional.
     */
    @Synchronized
    fun syncFiles(
        context: Context,
        repository: GalleryRepository,
        prioritized: List<DriveFile>,
        limitBytes: Long,
        wifiOnly: Boolean,
        evictOthers: Boolean,
        onProgress: (String) -> Unit = {},
        // Bloque D: música offline explícita por ruta familiar
        // (permisos de miembro) y original aunque pase de 25 MiB,
        // siempre dentro del límite de caché elegido.
        useFamilyRoute: Boolean = false,
        explicitOriginal: Boolean = false,
        /** Fijado explícito: protegido de evictions ajenas. */
        markExplicit: Boolean = false
    ): Summary {
        if (wifiOnly && !isWifi(context)) {
            throw DriveException(
                0, "La sincronización selectiva exige Wi-Fi.")
        }
        val desiredIds = prioritized.map { it.id }.toSet()
        val now = System.currentTimeMillis()
        val current = entries().associateBy { it.fileId }.toMutableMap()
        var downloaded = 0
        var skipped = 0
        var evicted = 0

        // Fuera del manifiesto (ya no favorito/reciente o borrado):
        // sale de la caché, nunca del Drive.
        for (id in if (evictOthers) {
            // Nunca expulsar lo fijado explícitamente aunque ya
            // no sea favorito/reciente (v1.49.0).
            current.values.filter {
                it.fileId !in desiredIds && !it.explicit
            }.map { it.fileId }
        } else emptyList()) {
            removeEntry(current.remove(id)!!)
            evicted++
        }

        for (file in prioritized) {
            if (wifiOnly && !isWifi(context)) {
                throw DriveException(
                    0, "Se perdió la Wi-Fi; sincronización pausada.")
            }
            onProgress("Caché offline: ${file.name}")
            val existing = current[file.id]
            val stale = existing != null && existing.sha256 != file.sha256
            if (stale) removeEntry(existing!!)
            val blobs = if (stale) mutableMapOf()
            else (existing?.blobs ?: emptyMap()).toMutableMap()
            val hashes = if (stale) mutableMapOf()
            else (existing?.blobHashes ?: emptyMap()).toMutableMap()
            // Kinds que ya no tocan (p. ej. original al bajar límite).
            val kinds = if (explicitOriginal &&
                file.size in 1..limitBytes
            ) {
                listOf(OfflineKind.ORIGINAL)
            } else {
                OfflinePolicy.kindsFor(file, limitBytes)
            }
            for (kindWire in blobs.keys.filter {
                it !in kinds.map { kind -> kind.wire }
            }) {
                blobFile(file.id, kindWire).delete()
                blobs.remove(kindWire); hashes.remove(kindWire)
            }
            for (kind in kinds) {
                val target = blobFile(file.id, kind.wire)
                if (blobs[kind.wire] != null && target.isFile &&
                    target.length() == blobs[kind.wire]
                ) {
                    continue
                }
                val ok = runCatching {
                    downloadBlob(repository, file, kind, target,
                        useFamilyRoute)
                }.getOrDefault(false)
                if (!ok) {
                    skipped++
                    continue
                }
                blobs[kind.wire] = target.length()
                hashes[kind.wire] = sha256(target)
                downloaded++
            }
            if (blobs.isEmpty()) {
                current.remove(file.id)
                continue
            }
            current[file.id] = OfflineEntry(
                fileId = file.id, name = file.name, mime = file.mime,
                size = file.size, sha256 = file.sha256,
                favorite = file.favorite,
                createdAtSec = file.createdAtSec,
                cachedAtMs = existing?.cachedAtMs ?: now,
                lastAccessMs = existing?.lastAccessMs ?: now,
                blobs = blobs, blobHashes = hashes,
                explicit = markExplicit ||
                    (existing?.explicit == true)
            )
            // Eviction LRU tras cada archivo, protegiendo el actual.
            val victims = OfflineLogic.evictions(
                current.values.toList(), limitBytes,
                protectedIds = setOf(file.id) +
                    current.values.filter { it.explicit }
                        .map { it.fileId })
            for (victim in victims) {
                current.remove(victim)?.let {
                    removeEntry(it); evicted++
                }
            }
            if (OfflineLogic.totalBytes(current.values.toList()) >
                limitBytes
            ) {
                // Ni expulsando cabe (entrada única enorme): fuera.
                current.remove(file.id)?.let { removeEntry(it) }
                skipped++
            }
            saveIndex(current.values.toList())
        }
        saveIndex(current.values.toList())
        return Summary(
            entries = current.size,
            bytes = OfflineLogic.totalBytes(current.values.toList()),
            downloaded = downloaded, skipped = skipped,
            evicted = evicted)
    }

    private fun downloadBlob(
        repository: GalleryRepository,
        file: DriveFile,
        kind: OfflineKind,
        target: File,
        useFamilyRoute: Boolean = false
    ): Boolean {
        blobsDir.mkdirs()
        val temp = File(blobsDir, target.name + ".tmp")
        temp.delete()
        try {
            when (kind) {
                OfflineKind.THUMBNAIL, OfflineKind.PREVIEW -> {
                    val bytes = if (useFamilyRoute &&
                        kind == OfflineKind.THUMBNAIL
                    ) {
                        repository.familyThumbnailBytes(file.id)
                    } else repository.imageBytes(
                        file,
                        if (kind == OfflineKind.THUMBNAIL) {
                            DriveClient.ImageKind.THUMBNAIL
                        } else {
                            DriveClient.ImageKind.PREVIEW
                        })
                    if (bytes.isEmpty() ||
                        bytes.size > MAX_DERIVATIVE_BYTES
                    ) {
                        return false
                    }
                    temp.writeBytes(bytes)
                }
                OfflineKind.ORIGINAL -> {
                    FileOutputStream(temp).use { out ->
                        if (useFamilyRoute) {
                            repository.familyDownload(file, out)
                        } else {
                            repository.downloadOriginal(file, out)
                        }
                    }
                    // Original verificado por tamaño y SHA-256 exactos.
                    if (temp.length() != file.size ||
                        sha256(temp) != file.sha256.lowercase()
                    ) {
                        return false
                    }
                }
            }
            if (temp.length() == 0L) return false
            target.delete()
            return temp.renameTo(target)
        } finally {
            temp.delete()
        }
    }

    private fun touch(fileId: String) {
        val all = entries().map {
            if (it.fileId == fileId) {
                it.copy(lastAccessMs = System.currentTimeMillis())
            } else {
                it
            }
        }
        saveIndex(all)
    }

    private fun removeEntry(entry: OfflineEntry) {
        for (kindWire in entry.blobs.keys) {
            blobFile(entry.fileId, kindWire).delete()
        }
        // Restos de kinds antiguos/tmp del mismo archivo.
        blobsDir.listFiles()?.filter {
            it.name.startsWith(safeId(entry.fileId) + "-")
        }?.forEach { it.delete() }
    }

    private fun blobFile(fileId: String, kindWire: String): File =
        File(blobsDir, "${safeId(fileId)}-$kindWire.bin")

    private fun safeId(fileId: String): String =
        fileId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            .ifEmpty { "file" }

    private fun saveIndex(entries: List<OfflineEntry>) {
        root.mkdirs()
        val array = JSONArray()
        for (entry in entries) {
            array.put(JSONObject().apply {
                put("file_id", entry.fileId)
                put("name", entry.name)
                put("mime", entry.mime)
                put("size", entry.size)
                put("sha256", entry.sha256)
                put("favorite", entry.favorite)
                put("created_at", entry.createdAtSec)
                put("cached_at_ms", entry.cachedAtMs)
                put("last_access_ms", entry.lastAccessMs)
                put("explicit", entry.explicit)
                put("blobs", JSONObject(entry.blobs))
                put("blob_hashes", JSONObject(entry.blobHashes))
            })
        }
        val temp = File(root, "index.json.tmp")
        temp.writeText(JSONObject().put("entries", array).toString())
        indexFile.delete()
        temp.renameTo(indexFile)
    }

    private fun decodeEntry(json: JSONObject): OfflineEntry {
        fun longMap(key: String): Map<String, Long> {
            val obj = json.optJSONObject(key) ?: return emptyMap()
            return obj.keys().asSequence().associateWith {
                obj.optLong(it)
            }
        }
        fun stringMap(key: String): Map<String, String> {
            val obj = json.optJSONObject(key) ?: return emptyMap()
            return obj.keys().asSequence().associateWith {
                obj.optString(it)
            }
        }
        return OfflineEntry(
            fileId = json.optString("file_id"),
            name = json.optString("name", "archivo"),
            mime = json.optString("mime", "application/octet-stream"),
            size = json.optLong("size"),
            sha256 = json.optString("sha256"),
            favorite = json.optBoolean("favorite"),
            createdAtSec = json.optLong("created_at"),
            cachedAtMs = json.optLong("cached_at_ms"),
            lastAccessMs = json.optLong("last_access_ms"),
            blobs = longMap("blobs"),
            blobHashes = stringMap("blob_hashes"),
            explicit = json.optBoolean("explicit")
        )
    }

    companion object {
        private const val MAX_DERIVATIVE_BYTES = 25L * 1024 * 1024

        /** Solo Wi-Fi (no datos móviles ni VPN sobre móvil). */
        fun isWifi(context: Context): Boolean {
            val manager = context.applicationContext
                .getSystemService(ConnectivityManager::class.java)
                ?: return false
            val network = manager.activeNetwork ?: return false
            val caps = manager.getNetworkCapabilities(network)
                ?: return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
