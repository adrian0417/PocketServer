package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupModelsTest {

    private val sha = "a".repeat(64)

    private fun pkgMap(extra: Map<String, Any?> = emptyMap()): Map<String, Any?> = mapOf(
        "id" to "b1",
        "filename" to "redmi-drive-backup-20261211-120000-abcd1234.tar.gz",
        "size" to 12345,
        "sha256" to sha,
        "file_count" to 7,
        "created_at" to 1_700_000_000,
        "confirmed_at" to null
    ) + extra

    @Test
    fun `parsea paquete de servidor viejo sin status y deriva listo`() {
        val pkg = BackupPackage.fromMap(pkgMap())
        assertEquals("b1", pkg.id)
        assertEquals(12345L, pkg.size)
        assertEquals(7L, pkg.fileCount)
        assertNull(pkg.confirmedAtSec)
        assertNull(pkg.serverStatus)
        assertNull(pkg.packageAvailable)
        assertEquals(BackupStatus.READY, pkg.status)
        assertTrue(pkg.isDownloadable)
        assertNull(pkg.validationError())
        assertEquals(sha.take(12), pkg.shortSha256)
        assertEquals(pkg.filename, pkg.suggestedFilename)
    }

    @Test
    fun `estado confirmado por confirmed_at o por status futuro`() {
        val byDate = BackupPackage.fromMap(pkgMap(mapOf("confirmed_at" to 1_700_000_100)))
        assertEquals(BackupStatus.CONFIRMED, byDate.status)
        assertTrue(byDate.isConfirmed)

        val byStatus = BackupPackage.fromMap(pkgMap(mapOf("status" to "confirmed")))
        assertEquals(BackupStatus.CONFIRMED, byStatus.status)

        // Confirmado pero paquete ya borrado del servidor: estado válido,
        // pero no descargable desde el servidor.
        val confirmedMissing = BackupPackage.fromMap(
            pkgMap(mapOf("confirmed_at" to 1_700_000_100, "package_available" to false))
        )
        assertEquals(BackupStatus.CONFIRMED, confirmedMissing.status)
        assertFalse(confirmedMissing.isDownloadable)
    }

    @Test
    fun `estado no disponible por package_available o status futuro`() {
        val unavailable = BackupPackage.fromMap(
            pkgMap(mapOf("package_available" to false))
        )
        assertEquals(BackupStatus.UNAVAILABLE, unavailable.status)
        assertFalse(unavailable.isDownloadable)

        val expired = BackupPackage.fromMap(pkgMap(mapOf("status" to "expired")))
        assertEquals(BackupStatus.UNAVAILABLE, expired.status)

        // package_available nulo (servidor viejo) no marca no disponible.
        val unknown = BackupPackage.fromMap(
            pkgMap(mapOf("package_available" to null, "status" to "ready"))
        )
        assertEquals(BackupStatus.READY, unknown.status)
        assertNull(unknown.packageAvailable)
    }

    @Test
    fun `acepta package_sha256 y lista envuelta en backups`() {
        val list = BackupPackage.listFromMap(
            mapOf(
                "backups" to listOf(
                    pkgMap(mapOf("sha256" to "", "package_sha256" to sha.uppercase())),
                    "basura"
                )
            )
        )
        assertEquals(1, list.size)
        assertEquals(sha, list[0].sha256)
        assertTrue(BackupPackage.listFromMap(emptyMap()).isEmpty())
    }

    @Test
    fun `validacion rechaza nombre hash y tamano no validos`() {
        assertTrue(
            BackupPackage.fromMap(pkgMap(mapOf("filename" to "../evil.tar.gz")))
                .validationError() != null
        )
        assertTrue(
            BackupPackage.fromMap(pkgMap(mapOf("filename" to "paquete.zip")))
                .validationError() != null
        )
        assertTrue(
            BackupPackage.fromMap(pkgMap(mapOf("sha256" to "abc")))
                .validationError() != null
        )
        assertTrue(
            BackupPackage.fromMap(pkgMap(mapOf("size" to 0)))
                .validationError() != null
        )
        assertTrue(
            BackupPackage.fromMap(pkgMap(mapOf("id" to "")))
                .validationError() != null
        )
        // Nombre sugerido seguro aunque el del servidor no lo sea.
        val weird = BackupPackage.fromMap(pkgMap(mapOf("filename" to "../evil.tar.gz")))
        assertEquals("neststore-backup-b1.tar.gz", weird.suggestedFilename)
    }

    @Test
    fun `puerta de confirmacion exige verificada exacta o via manual`() {
        val pkg = BackupPackage.fromMap(pkgMap())
        assertEquals(
            BackupConfirmGate.MANUAL_ONLY,
            pkg.confirmGate(emptyList())
        )

        val record = VerifiedBackupDownload("b1", sha, 12345, "copia.tar.gz", 100)
        assertEquals(
            BackupConfirmGate.VERIFIED_ON_THIS_PHONE,
            pkg.confirmGate(listOf(record))
        )
        assertTrue(pkg.isVerifiedOnThisPhone(listOf(record)))

        // Registro de otro paquete, otro tamaño u otro hash no vale.
        assertEquals(
            BackupConfirmGate.MANUAL_ONLY,
            pkg.confirmGate(listOf(record.copy(backupId = "otro")))
        )
        assertEquals(
            BackupConfirmGate.MANUAL_ONLY,
            pkg.confirmGate(listOf(record.copy(size = 999)))
        )
        assertEquals(
            BackupConfirmGate.MANUAL_ONLY,
            pkg.confirmGate(listOf(record.copy(sha256 = "b".repeat(64))))
        )

        val confirmed = BackupPackage.fromMap(
            pkgMap(mapOf("confirmed_at" to 1_700_000_100))
        )
        assertEquals(
            BackupConfirmGate.ALREADY_CONFIRMED,
            confirmed.confirmGate(listOf(record))
        )

        val unavailable = BackupPackage.fromMap(
            pkgMap(mapOf("package_available" to false))
        )
        assertEquals(
            BackupConfirmGate.UNAVAILABLE,
            unavailable.confirmGate(listOf(record))
        )
    }

    @Test
    fun `verificacion de descarga compara tamano y hash`() {
        val pkg = BackupPackage.fromMap(pkgMap())
        assertNull(BackupDownloadResult(12345, sha.uppercase()).verificationError(pkg))
        assertTrue(BackupDownloadResult(12344, sha).verificationError(pkg) != null)
        assertTrue(
            BackupDownloadResult(12345, "b".repeat(64)).verificationError(pkg) != null
        )
    }

    @Test
    fun `registro verificado se codifica y decodifica sin perder campos`() {
        val records = listOf(
            VerifiedBackupDownload("b1", sha, 12345, "Mi copia\tfinal\n.tar.gz", 100),
            VerifiedBackupDownload("b2", "c".repeat(64), 5, "otra.tar.gz", 90)
        )
        val decoded = VerifiedBackupDownload.decodeAll(
            VerifiedBackupDownload.encodeAll(records)
        )
        assertEquals(records, decoded)
        assertTrue(VerifiedBackupDownload.decodeAll("").isEmpty())
        assertTrue(VerifiedBackupDownload.decodeAll("linea-rota").isEmpty())
    }

    @Test
    fun `upsert de verificados deduplica por id y pone el nuevo primero`() {
        val old = VerifiedBackupDownload("b1", sha, 1, "vieja.tar.gz", 1)
        val other = VerifiedBackupDownload("b2", sha, 2, "otra.tar.gz", 2)
        val fresh = VerifiedBackupDownload("b1", sha, 3, "nueva.tar.gz", 3)
        val result = VerifiedBackupDownload.upsert(listOf(old, other), fresh)
        assertEquals(listOf(fresh, other), result)
    }

    @Test
    fun `urls de backups se construyen sin recursar`() {
        assertEquals(
            "http://192.168.1.84:8080/api/backups",
            DriveClient.buildApiUrl("http://192.168.1.84:8080", listOf("backups"))
        )
        assertEquals(
            "http://192.168.1.84:8080/api/backups/b1/download",
            DriveClient.buildApiUrl(
                "http://192.168.1.84:8080", listOf("backups", "b1", "download")
            )
        )
        assertEquals(
            "http://192.168.1.84:8080/api/backups/b1/confirm",
            DriveClient.buildApiUrl(
                "http://192.168.1.84:8080", listOf("backups", "b1", "confirm")
            )
        )
    }
}
