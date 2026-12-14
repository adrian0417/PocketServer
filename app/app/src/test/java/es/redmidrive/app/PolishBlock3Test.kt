package es.redmidrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import es.redmidrive.app.i18n.I18n

/** v1.51.2: descubrimiento/setup textos ES/EN. */
class PolishBlock3Test {
    @Test
    fun discoveryAndPairingEnglish() {
        fun en(s: String) = I18n.translateUiText(s, "en")
        assertEquals("Pin this server", en("Fijar servidor"))
        assertFalse(I18n.hasSpanishResidual(en(
            "NestStore encontrado por mDNS en " +
                "http://192.168.1.50:8080 (servidor v1.35.2). " +
                "Introduce la frase maestra en Ajustes → " +
                "Seguridad para emparejar este teléfono.")))
        assertFalse(I18n.hasSpanishResidual(en(
            "No se encontró NestStore en esta Wi-Fi. Comprueba " +
                "que el móvil servidor está encendido y en la " +
                "misma red.")))
        // El enlace de otro servidor no cambia nada.
        val link = SetupLogic.parsePairingText(
            "neststore://pair?server_id=abc&" +
                "url=http%3A%2F%2F192.168.1.50%3A8080")
        assertEquals(true, link is SetupLogic.ParseResult.Ok)
    }
}
