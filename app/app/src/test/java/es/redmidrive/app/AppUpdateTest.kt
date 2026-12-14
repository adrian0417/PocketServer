package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateTest {
    private fun manifest(
        packageName: String = "es.redmidrive.app",
        versionCode: Long = 4,
        sha256: String = "a".repeat(64),
        size: Long = 3_000_000,
        filename: String = "redmi-drive-v1.3.0.apk"
    ) = AppUpdate(
        packageName = packageName,
        versionCode = versionCode,
        versionName = "1.3.0",
        sha256 = sha256,
        size = size,
        notes = "Autoactualización",
        minServerVersion = "1.3.0",
        publishedAtSec = 1_700_000_000,
        filename = filename
    )

    @Test
    fun parsesManifestAndComparesVersions() {
        val update = AppUpdate.fromMap(
            mapOf(
                "package" to "es.redmidrive.app",
                "version_code" to 4,
                "version_name" to "1.3.0",
                "sha256" to "A".repeat(64),
                "size" to 3_000_000,
                "notes" to "Notas",
                "min_server_version" to "1.3.0",
                "published_at" to 1_700_000_000,
                "filename" to "redmi-drive-v1.3.0.apk"
            )
        )
        assertEquals(4L, update.versionCode)
        assertEquals("a".repeat(64), update.sha256)
        assertTrue(update.isNewerThan(3))
        assertFalse(update.isNewerThan(4))
        assertFalse(update.isNewerThan(5))
        assertNull(update.validationError("es.redmidrive.app"))
    }

    @Test
    fun rejectsWrongPackageHashSizeAndFilename() {
        assertNotNull(manifest(packageName = "otra.app").validationError("es.redmidrive.app"))
        assertNotNull(manifest(sha256 = "xyz").validationError("es.redmidrive.app"))
        assertNotNull(manifest(size = 0).validationError("es.redmidrive.app"))
        assertNotNull(manifest(filename = "../token.txt").validationError("es.redmidrive.app"))
        assertNotNull(manifest(versionCode = 0).validationError("es.redmidrive.app"))
    }

    @Test
    fun signerComparisonIsExactSet() {
        assertTrue(SignerCheck.sameSigners(setOf("AB12"), setOf("ab12")))
        assertFalse(SignerCheck.sameSigners(setOf("ab12"), setOf("cd34")))
        assertFalse(SignerCheck.sameSigners(emptySet(), setOf("ab12")))
        assertFalse(SignerCheck.sameSigners(setOf("ab12"), emptySet()))
    }
}
