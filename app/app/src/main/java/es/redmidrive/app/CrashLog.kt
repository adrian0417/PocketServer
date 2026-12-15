package es.redmidrive.app

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import es.redmidrive.app.i18n.I18n

/**
 * Registro local del último fallo no capturado (sin secretos: nunca se
 * escriben frase de paso, URLs con credenciales ni contenido de archivos).
 * Permite diagnosticar un cierre al abrir desde Ajustes sin adb/logcat.
 */
object CrashLog {

    private const val FILE_NAME = "last-crash.txt"
    private const val MAX_CHARS = 12_000

    /** Formato puro y testeable del registro. */
    fun format(where: String, error: Throwable, timeMs: Long): String {
        val date = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale("es", "ES"))
            .format(Date(timeMs))
        val trace = StringWriter().also { writer ->
            error.printStackTrace(PrintWriter(writer))
        }.toString()
        return buildString {
            append("Fecha: ").append(date).append('\n')
            append("Dónde: ").append(where).append('\n')
            append("Error: ").append(error.javaClass.name)
            error.message?.let { append(": ").append(it) }
            append("\n\n").append(trace)
        }.take(MAX_CHARS)
    }

    fun record(context: Context, where: String, error: Throwable) {
        runCatching {
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            file.writeText(format(where, error, System.currentTimeMillis()))
        }
    }

    /**
     * Etiquetas del resumen en el idioma activo: solo se traducen
     * «Fecha:»/«Dónde:» y el contexto conocido de la segunda línea;
     * mensaje de error y traza son datos crudos y quedan intactos.
     * En español es identidad.
     */
    fun localizeSummary(text: String): String {
        if (I18n.current != "en") return text
        return text.lineSequence().mapIndexed { index, line ->
            when {
                index == 0 && line.startsWith("Fecha: ") ->
                    I18n.t("crash.date") + ": " +
                        line.removePrefix("Fecha: ")
                index == 1 && line.startsWith("Dónde: ") ->
                    I18n.t("crash.where") + ": " +
                        I18n.translateUiText(
                            line.removePrefix("Dónde: "))
                else -> line
            }
        }.joinToString("\n")
    }

    /** Resumen visible en Ajustes: primeras líneas del último fallo. */
    fun summary(context: Context): String = runCatching {
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        if (!file.isFile) {
            I18n.t("crash.none")
        } else {
            localizeSummary(
                file.readText().lineSequence().take(14)
                    .joinToString("\n"))
        }
    }.getOrDefault(I18n.t("crash.unreadable"))

    /**
     * Instala un manejador que guarda el fallo y delega en el anterior
     * (Android sigue cerrando el proceso; no ocultamos crashes reales,
     * solo dejamos evidencia local para diagnosticarlos).
     */
    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            record(appContext, "hilo ${thread.name}", error)
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }
}
