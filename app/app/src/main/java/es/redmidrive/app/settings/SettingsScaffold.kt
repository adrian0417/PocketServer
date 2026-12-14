package es.redmidrive.app.settings

import android.app.Activity
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import es.redmidrive.app.UiKit
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.rounded
import es.redmidrive.app.UiKit.theme
import java.text.Normalizer

/**
 * Ajustes reorganizados en scaffolds plegables (v1.30.0).
 *
 * Antes Ajustes era una lista plana de ~15 tarjetas siempre
 * desplegadas: encontrar algo exigía recorrer toda la pantalla.
 * Ahora hay ocho secciones por uso, cada una con cabecera compacta
 * (icono fijo, título, resumen de estado y chevron fijo), plegadas
 * salvo la primera, con estado recordado entre sesiones y buscador
 * ligero que filtra por título/resumen/palabras clave sin tocar el
 * estado guardado. Una única superficie de scroll: el contenido de
 * cada scaffold vive en el mismo ScrollView de Ajustes, sin
 * ScrollView anidado ni alturas máximas.
 *
 * Plegar/desplegar/buscar es solo presentación: nunca cambia un
 * ajuste, nunca duplica un control y lo destructivo (zona de
 * riesgo) queda separado al final de su sección.
 */
object SettingsScaffoldLogic {

    enum class Section(
        val id: String,
        val title: String,
        val icon: String,
        /** Palabras de búsqueda (sin acentos) de lo que contiene. */
        val keywords: String
    ) {
        CONNECTION(
            "conexion", "Conexión y servidor", "◎",
            "servidor neststore redmi url ip wifi descubrimiento frase maestra asistente instalacion emparejar qr " +
                "guardar configuracion probar conexion redescubrimiento"
        ),
        SYNC(
            "sincronizacion", "Sincronización y subida", "⇪",
            "subida automatica fotos videos existentes filtros " +
                "carpetas locales formatos sincronizacion selectiva"
        ),
        GALLERY(
            "galeria", "Galería y apariencia", "▦",
            "apariencia tema paleta modo claro oscuro estilo csv " +
                "accesibilidad contraste avisos notificaciones densidad"
        ),
        ANALYSIS(
            "analisis", "Análisis local", "⌕",
            "ocr texto objetos escenas etiquetas similares hash " +
                "perceptual lugares gps exif opt-in"
        ),
        SECURITY(
            "seguridad", "Seguridad y dispositivos", "⚿",
            "seguridad dispositivos emparejar revocar token " +
                "compartidos enlaces invitados personas"
        ),
        FAMILY(
            "familia", "Familia y permisos", "⌂",
            "familia usuarios espacios personal familiar album compartido permisos carpeta servicio invitacion qr revocar cuota auditoria fuera de casa vpn tailscale wireguard"
        ),
        EXPERIENCE(
            "experiencia", "Experiencia", "✦",
            "experiencia recuerdos albumes inteligentes personas " +
                "musica cola caratulas offline documentos visor " +
                "editar mapa nodos espacio replicas salud"
        ),
        SERVICES(
            "servicios", "Servicios", "▤",
            "servicios plataforma notas perfil servidor bajo demanda sensores sensors bateria battery temperatura temperature almacenamiento storage wifi ram uptime tiempo encendido carga load"
        ),
        CLUSTER(
            "cluster", "Clúster doméstico", "⬡",
            "cluster nodos replica copias qr escanear unir evacuar " +
                "salud bateria temperatura espacio biblioteca transparente"
        ),
        STORAGE(
            // Fiabilidad en el título: la entrada se ve incluso con
            // la sección plegada (Ajustes → Almacenamiento, copias
            // y fiabilidad → Fiabilidad), sin depender del resumen.
            "almacenamiento", "Almacenamiento, copias y fiabilidad",
            "▣",
            "almacenamiento copias backup respaldo cifrada programada " +
                "cache offline papelera borrar todo vaciar zona de " +
                "riesgo fiabilidad integridad copia externa externo " +
                "restauracion restaurar ensayo migracion migrar " +
                "expansion ampliar verificacion verificar " +
                "recordatorio sd usb storage trash encrypted " +
                "scheduled reliability integrity external copy " +
                "restore restoration rehearsal migration expansion " +
                "verification verify reminder"
        ),
        ADVANCED(
            "avanzado", "Avanzado y diagnóstico", "⚙",
            "actualizacion app diagnostico ultimo fallo rendimiento " +
                "version logs"
        )
    }

    /** Orden de presentación: por uso, destructivo al final. */
    val sections: List<Section> = Section.entries

    /** Primera visita: solo Conexión desplegada; el resto, resumen. */
    fun defaultExpanded(section: Section): Boolean =
        section == Section.CONNECTION

    /**
     * Ancla de Fiabilidad dentro de Almacenamiento: id estable
     * (tag de la vista) y etiqueta accesible con la ruta completa,
     * para localizarla por accesibilidad/automatización igual que
     * por el buscador. La usa ReliabilityUi; una sola fuente.
     */
    const val RELIABILITY_ANCHOR_ID = "ajustes-fiabilidad"
    const val RELIABILITY_ANCHOR_LABEL =
        "Fiabilidad: integridad y copia externa. Ajustes, " +
            "Almacenamiento, copias y fiabilidad, Fiabilidad. " +
            "Integridad, copia externa, restauración, migración " +
            "y expansión SD/USB."

    // Medidas cerradas de cabecera: icono y chevron fijos, solo el
    // bloque título+resumen usa peso (lección v1.12.3: un chevron
    // MATCH_PARENT deja los textos a 0 dp).
    const val HEADER_MIN_HEIGHT_DP = 64
    const val ICON_SIZE_DP = 40
    const val CHEVRON_WIDTH_DP = 32
    const val SUMMARY_MAX_LINES = 2

    fun headerTextWidthDp(cardWidthDp: Int, paddingDp: Int): Int =
        (cardWidthDp - 2 * paddingDp - ICON_SIZE_DP - CHEVRON_WIDTH_DP)
            .coerceAtLeast(0)

    fun chevron(expanded: Boolean): String = if (expanded) "▾" else "▸"

    fun toggled(expanded: Boolean): Boolean = !expanded

    /** Codifica el conjunto desplegado para persistirlo tal cual. */
    fun encodeExpanded(expanded: Set<Section>): String =
        sections.filter { it in expanded }.joinToString(",") { it.id }

    /**
     * Decodifica lo persistido. Null (primera vez) = por defecto;
     * ids desconocidos se ignoran y un conjunto vacío guardado se
     * respeta (todo plegado es una elección válida de Adrian).
     */
    fun decodeExpanded(raw: String?): Set<Section> {
        if (raw == null) {
            return sections.filter { defaultExpanded(it) }.toSet()
        }
        val ids = raw.split(",").map { it.trim() }.toSet()
        return sections.filter { it.id in ids }.toSet()
    }

    /** Alterna una sección sin tocar las demás (persistencia exacta). */
    fun toggle(expanded: Set<Section>, section: Section): Set<Section> =
        if (section in expanded) expanded - section else expanded + section

    /** Normaliza para buscar sin acentos ni mayúsculas. */
    fun normalize(text: String): String =
        Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")

    /**
     * ¿La sección coincide con la búsqueda? Por título, resumen
     * visible o palabras clave; cada palabra de la consulta debe
     * aparecer (AND), para afinar con dos términos.
     */
    fun matches(section: Section, summary: String, query: String): Boolean {
        val words = normalize(query).split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val haystack = normalize(
            section.title + " " + summary + " " + section.keywords
        )
        return words.all { it in haystack }
    }

    /** Secciones visibles con una búsqueda (orden intacto). */
    fun visibleSections(
        summaries: Map<Section, String>,
        query: String
    ): List<Section> = sections.filter {
        matches(it, summaries[it].orEmpty(), query)
    }

    /**
     * Con búsqueda activa las coincidentes se muestran desplegadas
     * sin reescribir lo guardado; al borrar la búsqueda vuelve el
     * estado persistido tal cual.
     */
    fun effectiveExpanded(
        persisted: Set<Section>,
        section: Section,
        query: String,
        summary: String
    ): Boolean =
        if (query.isBlank()) {
            section in persisted
        } else {
            matches(section, summary, query)
        }

    fun accessibilityLabel(
        section: Section,
        summary: String,
        expanded: Boolean
    ): String = "${section.title}. $summary. " +
        if (expanded) {
            "Sección desplegada; toca para plegar."
        } else {
            "Sección plegada; toca para desplegar."
        }
}

/**
 * Scaffold de una sección de Ajustes: cabecera tocable + contenido.
 * El contenido se construye una sola vez (los controles no se
 * duplican ni se recrean al plegar) y vive en la única superficie
 * de scroll de la pantalla.
 */
class SettingsScaffold(
    private val activity: Activity,
    val section: SettingsScaffoldLogic.Section,
    summary: String,
    expanded: Boolean,
    private val onToggle: (SettingsScaffoldLogic.Section) -> Unit
) {
    val root: LinearLayout
    /** Aquí se añaden las tarjetas existentes de la sección. */
    val content: LinearLayout
    private val summaryView: TextView
    private val chevronView: TextView
    private val headerView: LinearLayout
    var summary: String = summary
        private set
    var expanded: Boolean = expanded
        private set

    init {
        val theme = activity.theme()
        summaryView = UiKit.TranslatedTextView(activity).apply {
            text = summary
            textSize = 13f
            setTextColor(theme.muted)
            maxLines = SettingsScaffoldLogic.SUMMARY_MAX_LINES
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        chevronView = TextView(activity).apply {
            text = SettingsScaffoldLogic.chevron(expanded)
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(theme.primaryText)
            layoutParams = LinearLayout.LayoutParams(
                activity.dp(SettingsScaffoldLogic.CHEVRON_WIDTH_DP),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        headerView = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = activity.dp(
                SettingsScaffoldLogic.HEADER_MIN_HEIGHT_DP
            )
            setPadding(
                activity.dp(12), activity.dp(8),
                activity.dp(8), activity.dp(8)
            )
            background = activity.rounded(
                theme.surface, UiKit.Tokens.RADIUS_CARD, theme.outline
            )
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(12) }
            addView(TextView(activity).apply {
                text = section.icon
                textSize = 20f
                gravity = Gravity.CENTER
                setTextColor(theme.primaryText)
                layoutParams = LinearLayout.LayoutParams(
                    activity.dp(SettingsScaffoldLogic.ICON_SIZE_DP),
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            })
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
                addView(UiKit.TranslatedTextView(activity).apply {
                    text = section.title
                    textSize = 16f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(theme.onSurface)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                })
                addView(summaryView)
            })
            addView(chevronView)
            setOnClickListener { onToggle(section) }
        }
        content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(headerView)
            addView(content)
        }
        applyState()
    }

    fun setSummary(value: String) {
        summary = value
        summaryView.text = value
        applyState()
    }

    fun setExpanded(value: Boolean) {
        expanded = value
        applyState()
    }

    fun setVisibleSection(visible: Boolean) {
        root.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun applyState() {
        content.visibility = if (expanded) View.VISIBLE else View.GONE
        chevronView.text = SettingsScaffoldLogic.chevron(expanded)
        headerView.contentDescription = UiKit.tr(
            SettingsScaffoldLogic.accessibilityLabel(
                section, summary, expanded
            ))
    }
}
