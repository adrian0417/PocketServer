package es.redmidrive.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Autoactualización desde el servidor NestStore.
 *
 * Flujo: manifiesto autenticado -> descarga en streaming -> verificación de
 * SHA-256, paquete, versionCode mayor y certificado firmante idéntico al
 * instalado -> instalador del sistema. Nunca instala sin confirmación del
 * usuario/Android.
 */
class UpdateManager(
    private val context: Context,
    private val repository: GalleryRepository
) {
    val currentVersionCode: Long
        get() = packageInfo(context.packageName)?.longVersionCodeCompat() ?: 0L

    val currentVersionName: String
        get() = packageInfo(context.packageName)?.versionName ?: "?"

    /** Actualización más nueva que la instalada, o null si no hay. */
    fun checkForUpdate(onStatus: (String) -> Unit = {}): AppUpdate? {
        val update = repository.appUpdate(onStatus) ?: return null
        update.validationError(context.packageName)?.let {
            throw DriveException(422, it)
        }
        return if (update.isNewerThan(currentVersionCode)) update else null
    }

    /**
     * Descarga y verifica la APK en caché compartida (FileProvider).
     * Devuelve el archivo listo para el instalador.
     */
    fun downloadAndVerify(
        update: AppUpdate,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> }
    ): File {
        val dir = File(context.cacheDir, "shared").apply { mkdirs() }
        val destination = File(dir, "${Brand.UPDATE_FILENAME_PREFIX}${update.versionName}.apk")
        val partial = File(dir, destination.name + ".part")
        partial.delete()
        try {
            FileOutputStream(partial).use { out ->
                repository.downloadAppUpdate(out, onProgress)
            }
            verifyDownloaded(update, partial)
            if (destination.exists()) destination.delete()
            check(partial.renameTo(destination)) {
                "No se pudo preparar la actualización descargada."
            }
            return destination
        } catch (e: Exception) {
            partial.delete()
            throw e
        }
    }

    private fun verifyDownloaded(update: AppUpdate, apk: File) {
        if (apk.length() != update.size) {
            throw DriveException(
                422,
                "La descarga está incompleta: ${apk.length()} de ${update.size} bytes."
            )
        }
        val actualSha = sha256(apk)
        if (!actualSha.equals(update.sha256, ignoreCase = true)) {
            throw DriveException(422, "El SHA-256 de la actualización no coincide; no se instala.")
        }
        val candidate = archiveInfo(apk)
            ?: throw DriveException(422, "El archivo descargado no es una APK válida.")
        if (candidate.packageName != context.packageName) {
            throw DriveException(422, "La APK descargada es de otro paquete; no se instala.")
        }
        if (candidate.longVersionCodeCompat() <= currentVersionCode) {
            throw DriveException(422, "La APK descargada no es más nueva que la instalada.")
        }
        if (candidate.longVersionCodeCompat() != update.versionCode) {
            throw DriveException(422, "El versionCode descargado no coincide con el manifiesto.")
        }
        val installedSigners = signerDigests(packageInfo(context.packageName))
        val candidateSigners = signerDigests(candidate)
        if (!SignerCheck.sameSigners(installedSigners, candidateSigners)) {
            throw DriveException(
                422,
                "La firma de la actualización no coincide con la app instalada; no se instala."
            )
        }
    }

    fun canInstallPackages(): Boolean =
        Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()

    /** Intent a ajustes de «instalar apps desconocidas» para esta app. */
    fun unknownSourcesSettingsIntent(): Intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Intent del instalador del sistema para la APK verificada. */
    fun installIntent(apk: File): Intent {
        val uri = FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", apk
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun packageInfo(packageName: String): PackageInfo? = try {
        if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(
                packageName,
                PackageManager.PackageInfoFlags.of(
                    PackageManager.GET_SIGNING_CERTIFICATES.toLong()
                )
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(
                packageName, PackageManager.GET_SIGNING_CERTIFICATES
            )
        }
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    private fun archiveInfo(apk: File): PackageInfo? =
        if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageArchiveInfo(
                apk.absolutePath,
                PackageManager.PackageInfoFlags.of(
                    PackageManager.GET_SIGNING_CERTIFICATES.toLong()
                )
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(
                apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES
            )
        }

    private fun signerDigests(info: PackageInfo?): Set<String> {
        val signers = info?.signingInfo?.apkContentsSigners ?: return emptySet()
        return signers.map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun PackageInfo.longVersionCodeCompat(): Long =
        if (Build.VERSION.SDK_INT >= 28) longVersionCode
        else @Suppress("DEPRECATION") versionCode.toLong()
}
