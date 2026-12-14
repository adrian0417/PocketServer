package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import es.redmidrive.app.c2.AccessibilityLogic
import es.redmidrive.app.c2.EditRecipe
import es.redmidrive.app.c2.LocationLogic
import es.redmidrive.app.c2.NotificationLogic
import es.redmidrive.app.c2.SelectiveSyncLogic
import es.redmidrive.app.c2.ThemeImportLogic
import es.redmidrive.app.theme.ThemePalette
import es.redmidrive.app.theme.ThemeTokens

class C2Test {
    @Test
    fun locationPrecisionAndClusters() {
        assertEquals(40.417, LocationLogic.roundCoord(40.416775), 0.0)
        assertEquals(
            LocationLogic.clusterKey(40.417, -3.704),
            LocationLogic.clusterKey(40.42, -3.71))
        assertFalse(LocationLogic.valid(0.0, 0.0))
        assertTrue(LocationLogic.valid(40.4, -3.7))
    }

    @Test
    fun recipeValidatedAndIdentity() {
        assertTrue(EditRecipe().isIdentity)
        val r = EditRecipe(rotateDegrees = 450, brightness = 9f,
            contrast = 9f).validated()
        assertEquals(90, r.rotateDegrees)
        assertEquals(0.5f, r.brightness)
        assertEquals(1.5f, r.contrast)
        @Suppress("UNCHECKED_CAST")
        val crop = EditRecipe(cropLeft = 0.1f).toMap()["crop"]
            as Map<String, Double>
        assertEquals(0.1, crop["left"]!!, 0.001)
    }

    @Test
    fun selectivePlanQuota() {
        val (included, excluded) = SelectiveSyncLogic.plan(
            listOf(10L, 10L, 10L), quotaBytes = 25L)
        assertEquals(2, included)
        assertEquals(1, excluded)
    }

    @Test
    fun themeImportPreviewAndFallback() {
        val exported = ThemeTokens.builtinDocument()
            .exportCsv(ThemePalette.DEFAULT)
        val ok = ThemeImportLogic.preview(exported, ThemePalette.DEFAULT)
        assertTrue(ok.summary, ok.ok)
        val bad = ThemeImportLogic.preview(
            "token,style,palette,mode,value\n" +
                "color.background,aurora,default,light,#FFFFFF\n" +
                "color.onBackground,aurora,default,light,#FFFFFE\n",
            ThemePalette.DEFAULT)
        // Contraste insuficiente: preview avisa del fallback.
        assertTrue(bad.usedFallback)
        val url = ThemeImportLogic.preview(
            "token,style,palette,mode,value\n" +
                "color.background,aurora,default,light,https://x\n",
            ThemePalette.DEFAULT)
        assertFalse(url.ok)
    }

    @Test
    fun notificationsThresholdsAndAccessibility() {
        val now = 100L * 3600 * 1000
        val alerts = NotificationLogic.evaluate(
            pendingUploads = 3, lastSyncMs = now - 25L * 3600 * 1000,
            nowMs = now, serverFreeBytes = 10L,
            backupReady = true, shareExpiringSoon = false,
            enabled = true)
        assertEquals(3, alerts.size)
        assertTrue(NotificationLogic.evaluate(
            0, now, now, 10L * 1024 * 1024 * 1024,
            false, false, enabled = true).isEmpty())
        assertTrue(NotificationLogic.evaluate(
            3, 1, now, 1, true, true, enabled = false).isEmpty())
        assertEquals(48, AccessibilityLogic.minTouchDp(1f))
        assertEquals(56, AccessibilityLogic.minTouchDp(1.5f))
        assertTrue(AccessibilityLogic.stackOptions(800, 1.5f))
    }
}
