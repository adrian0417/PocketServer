package es.redmidrive.app.gallery

/**
 * Nombres seguros para descargar una selección (v1.57.0).
 * Lógica pura: sin Android, testeable en JVM.
 */
object SelectionDownloadLogic {

    /** Nombre de entrada ZIP: sin rutas ni controles, unicode intacto. */
    fun safeEntryName(rawName: String, fallbackId: String): String {
        val cleaned = rawName
            .replace('\\', '_')
            .replace('/', '_')
            .filter { !it.isISOControl() }
            .trim()
            .trim('.')
            .trim()
        if (cleaned.isNotEmpty()) return cleaned
        val safeId = fallbackId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
        return if (safeId.isEmpty()) "archivo" else "archivo-$safeId"
    }

    /**
     * Nombres únicos en orden de selección: la primera copia conserva
     * el nombre y las siguientes llevan « (2)», « (3)»… antes de la
     * extensión. Comparación sin distinguir mayúsculas, como los
     * sistemas de archivos donde se abrirá el ZIP.
     */
    fun uniqueEntryNames(
        namesAndIds: List<Pair<String, String>>
    ): List<String> {
        val used = mutableSetOf<String>()
        return namesAndIds.map { (name, id) ->
            val base = safeEntryName(name, id)
            if (used.add(base.lowercase())) {
                base
            } else {
                val dot = base.lastIndexOf('.')
                val stem = if (dot > 0) base.substring(0, dot) else base
                val ext = if (dot > 0) base.substring(dot) else ""
                var n = 2
                var candidate = "$stem ($n)$ext"
                while (!used.add(candidate.lowercase())) {
                    n++
                    candidate = "$stem ($n)$ext"
                }
                candidate
            }
        }
    }

    /** Nombre del ZIP de una selección múltiple. */
    fun zipFileName(count: Int): String =
        "neststore-seleccion-$count-archivos.zip"

    fun isZip(count: Int): Boolean = count > 1
}
