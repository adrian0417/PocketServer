package es.redmidrive.app

import es.redmidrive.app.family.FamilyLogic
import es.redmidrive.app.family.FamilyOverview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Familia y permisos v1.44.0: parseo, resúmenes e invitación. */
class FamilyTest {

    private fun overviewMap(): Map<String, Any?> = mapOf(
        "admin" to true,
        "principal" to mapOf(
            "name" to "Adrian", "role" to "admin",
            "is_admin" to true
        ),
        "users" to listOf(
            mapOf(
                "id" to "user-adrian", "name" to "Adrian",
                "role" to "admin", "quota_bytes" to null,
                "quota_used_bytes" to 5_000_000_000L, "files" to 708,
                "disabled" to false, "active_devices" to 1
            ),
            mapOf(
                "id" to "user-lucia", "name" to "Lucía",
                "role" to "member",
                "quota_bytes" to 10_000_000_000L,
                "quota_used_bytes" to 1_500_000_000L, "files" to 42,
                "disabled" to false, "active_devices" to 1
            )
        ),
        "spaces" to listOf(
            mapOf(
                "id" to "space-family", "kind" to "family",
                "name" to "Familia", "my_permission" to "admin",
                "files" to 12,
                "members" to listOf(
                    mapOf("name" to "Lucía", "permission" to "edit"))
            )
        ),
        "services" to listOf(
            mapOf("id" to "notas", "permission" to "edit"),
            mapOf("id" to "copias", "permission" to "none")
        ),
        "remote" to mapOf(
            "mode" to "tailscale",
            "endpoint_label" to "redmi.tailnet.ts.net",
            "relay_available" to false
        ),
        "audit" to listOf(mapOf("event" to "family_invite_accept")),
        "catalog" to mapOf(
            "folders" to listOf(
                mapOf("id" to "f1", "name" to "Pictures")),
            "albums" to listOf(
                mapOf("id" to "a1", "name" to "Familia 2026"))
        )
    )

    @Test
    fun `parseo de familia completa`() {
        val overview = FamilyOverview.fromMap(overviewMap())
        assertTrue(overview.isAdmin)
        assertEquals(2, overview.users.size)
        assertEquals("Lucía", overview.users[1].name)
        assertEquals(10_000_000_000L, overview.users[1].quotaBytes)
        assertEquals("Familia", overview.spaces[0].name)
        assertTrue(overview.spaces[0].members[0].contains("editar"))
        assertFalse(overview.relayAvailable)
        assertEquals("a1", overview.catalogAlbums[0].first)
        val summary = FamilyLogic.summary(overview)
        assertTrue(summary.contains("Adrian"))
        assertTrue(summary.contains("Tailscale propio"))
        assertTrue(
            FamilyLogic.userSummary(overview.users[1])
                .contains("1.5 GB de 10.0 GB"))
    }

    @Test
    fun `invitacion qr y cuota`() {
        val parsed = FamilyLogic.parseInvite(
            "neststore://invite?url=" +
                "http%3A%2F%2F192.168.1.5%3A8765&code=abc123")
        assertEquals("http://192.168.1.5:8765", parsed?.first)
        assertEquals("abc123", parsed?.second)
        assertNull(FamilyLogic.parseInvite("neststore://pair?x=1"))
        assertNull(FamilyLogic.parseInvite("hola"))
        assertEquals(5_000_000_000L, FamilyLogic.parseQuotaGb("5"))
        assertEquals(2_500_000_000L, FamilyLogic.parseQuotaGb("2,5"))
        assertNull(FamilyLogic.parseQuotaGb(""))
        assertEquals(
            "upload",
            FamilyLogic.next("view", FamilyLogic.permissions))
        assertEquals(
            "view",
            FamilyLogic.next("none", FamilyLogic.permissions))
        assertEquals("sin acceso", FamilyLogic.permissionLabel("none"))
    }
}
