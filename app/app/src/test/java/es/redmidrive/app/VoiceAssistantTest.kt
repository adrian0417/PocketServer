package es.redmidrive.app

import es.redmidrive.app.settings.AssistantLogic
import es.redmidrive.app.settings.VoiceLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceAssistantTest {
    @Test
    fun voiceEffectsAndStatus() {
        assertEquals(10, VoiceLogic.EFFECTS.size)
        assertTrue(VoiceLogic.EFFECTS.any { it.first == "ding" })
        assertTrue(VoiceLogic.statusLine(mapOf(
            "ready" to true, "speaking" to true, "queued" to 2
        )).contains("Hablando"))
        assertTrue(VoiceLogic.statusLine(mapOf(
            "ready" to false
        )).contains("espeak"))
    }

    @Test
    fun assistantStatusIsHonest() {
        assertTrue(AssistantLogic.statusLine(mapOf(
            "runtime" to "llama.cpp", "model_installed" to false
        )).contains("462 MiB"))
        assertTrue(AssistantLogic.statusLine(mapOf(
            "runtime" to "llama.cpp", "model_installed" to true
        )).contains("20,8"))
    }
}
