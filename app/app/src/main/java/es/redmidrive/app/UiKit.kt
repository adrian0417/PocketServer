package es.redmidrive.app

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import android.util.TypedValue
import androidx.core.widget.TextViewCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import es.redmidrive.app.i18n.I18n
import es.redmidrive.app.settings.Settings
import es.redmidrive.app.theme.ThemePalette
import es.redmidrive.app.theme.ThemeTokens

/**
 * Sistema visual Aurora Material (v1.16.0): tokens semánticos desde
 * `assets/theme-tokens.csv` (ver ThemeTokens) y componentes programáticos
 * reutilizables, sin dependencias nuevas. Estilo Aurora + paleta
 * (Predeterminada/Océano/Bosque/Atardecer) + modo Sistema/Claro/Oscuro:
 * MainActivity fuerza Configuration.uiMode y el estilo nativo de la
 * paleta antes de crear vistas y recrea de forma controlada al cambiar,
 * así tokens, diálogos y barras nacen con el tema elegido. Si el CSV
 * falta o una fila falla, se usa el fallback integrado verificado.
 * Todos los pares texto/fondo superan WCAG AA (4.5:1) y los objetivos
 * táctiles miden al menos 48 dp.
 */
object UiKit {

    /** Marca para excluir una vista (y su subárbol) de i18n. */
    const val NO_I18N_TAG = "neststore:no-i18n"

    /**
     * Traduce texto UI hardcodeado en español según el idioma
     * activo (v1.47): identidad en español. Todos los helpers de
     * creación (label/botones/chips/input/switch/nav) pasan por
     * aquí, así Ajustes/Galería/Inicio/diálogos construidos con
     * UiKit salen en inglés sin tocar cada pantalla.
     */
    fun tr(text: String): String = I18n.translateUiText(text)

    /**
     * TextView para textos dinámicos reasignados tras crear la vista
     * (estado/resúmenes de Galería): traduce en cada asignación, no
     * solo al crear o en translateTree. La caché/presupuesto de I18n
     * mantiene el coste acotado (anti-ANR v1.47.4).
     */
    class TranslatedTextView(context: Context) : TextView(context) {
        override fun setText(text: CharSequence?, type: BufferType?) {
            // NO_I18N_TAG (crashlog/datos): nunca traducir.
            val value = if (tag == NO_I18N_TAG) text
                else text?.let { tr(it.toString()) }
            super.setText(value, type)
        }
    }

    /** Botón que traduce también al reasignar texto (v1.47.6). */
    class TranslatedButton(context: Context) : Button(context) {
        override fun setText(text: CharSequence?, type: BufferType?) {
            val value = if (tag == NO_I18N_TAG) text
                else text?.let { tr(it.toString()) }
            super.setText(value, type)
        }
    }

    fun Context.translatedLabel(
        text: String,
        size: Float = Tokens.BODY,
        bold: Boolean = false,
        topMarginDp: Int = 10
    ): TextView {
        val theme = theme()
        return TranslatedTextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(
                when {
                    size >= Tokens.HEADER || bold -> theme.onSurface
                    size <= Tokens.SMALL -> theme.muted
                    else -> theme.onSurface
                }
            )
            if (bold || size >= Tokens.HEADER) {
                setTypeface(typeface, Typeface.BOLD)
            }
            setLineSpacing(0f, 1.15f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(topMarginDp) }
        }
    }

    fun Context.translatedCaption(
        text: String, topMarginDp: Int = 4
    ): TextView = translatedLabel(
        text, Tokens.SMALL, topMarginDp = topMarginDp
    ).apply { setTextColor(theme().muted) }

    /**
     * Traduce un árbol de vistas ya creado (scaffolds de Ajustes,
     * diálogos, pantallas con TextView directos): texto visible,
     * hints y contentDescription. No toca el texto tecleado en
     * EditText ni subárboles marcados con [NO_I18N_TAG].
     * Devuelve cuántas vistas cambiaron. El principal puede
     * invocarlo tras construir cada pantalla y al mostrar diálogos
     * (ver [translateDialog]); es idempotente.
     */
    fun translateTree(root: View): Int {
        if (I18n.current != "en") return 0
        if (root.tag == NO_I18N_TAG) return 0
        var changed = 0
        val description = root.contentDescription?.toString()
        if (!description.isNullOrEmpty()) {
            val translated = tr(description)
            if (translated != description) {
                root.contentDescription = translated
                changed++
            }
        }
        // NavItem guarda la etiqueta completa en tag == descripción.
        val tag = root.tag as? String
        if (tag != null && tag == description) {
            root.tag = tr(tag)
        }
        if (root is TextView) {
            if (root is EditText) {
                val hint = root.hint?.toString()
                if (!hint.isNullOrEmpty()) {
                    // Una sola traducción por vista (v1.47.3: antes
                    // se traducía dos veces, comparar y asignar).
                    val translated = tr(hint)
                    if (translated != hint) {
                        root.hint = translated
                        changed++
                    }
                }
            } else {
                val text = root.text?.toString()
                if (!text.isNullOrEmpty()) {
                    val translated = tr(text)
                    if (translated != text) {
                        root.text = translated
                        changed++
                    }
                }
            }
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                changed += translateTree(root.getChildAt(i))
            }
        }
        return changed
    }

    /** Traduce un diálogo ya creado (título, mensaje, botones). */
    fun translateDialog(dialog: android.app.Dialog): Int =
        dialog.window?.decorView?.let { translateTree(it) } ?: 0

    /** Tokens de color de un modo (claro u oscuro). */
    data class Theme(
        val dark: Boolean,
        val background: Int,
        val surface: Int,
        val surfaceVariant: Int,
        val onBackground: Int,
        val onSurface: Int,
        val muted: Int,
        val outline: Int,
        val primary: Int,
        /** Primario como texto/icono sobre superficie (AA también en oscuro). */
        val primaryText: Int,
        val onPrimary: Int,
        val primaryContainer: Int,
        val onPrimaryContainer: Int,
        val success: Int,
        val successContainer: Int,
        val warning: Int,
        val warningContainer: Int,
        val danger: Int,
        val onDanger: Int,
        val dangerContainer: Int,
        /** Velo sobre foto (badge) y su texto; favorito; reproductor. */
        val overlay: Int,
        val onOverlay: Int,
        val favorite: Int,
        val mediaBackground: Int,
        val onMedia: Int,
        val mediaSurface: Int,
        /** Tokens resueltos completos (dimensiones incluidas). */
        val resolved: ThemeTokens.ResolvedTheme
    )

    /** Construye el Theme de UI desde tokens ya validados. */
    private fun themeFrom(resolved: ThemeTokens.ResolvedTheme): Theme =
        Theme(
            dark = resolved.dark,
            background = resolved.color("background"),
            surface = resolved.color("surface"),
            surfaceVariant = resolved.color("surfaceVariant"),
            onBackground = resolved.color("onBackground"),
            onSurface = resolved.color("onSurface"),
            muted = resolved.color("muted"),
            outline = resolved.color("outline"),
            primary = resolved.color("primary"),
            // Primario como texto: tono propio AA también en oscuro.
            primaryText = resolved.color("primaryText"),
            onPrimary = resolved.color("onPrimary"),
            primaryContainer = resolved.color("primaryContainer"),
            onPrimaryContainer = resolved.color("onPrimaryContainer"),
            success = resolved.color("success"),
            successContainer = resolved.color("successContainer"),
            warning = resolved.color("warning"),
            warningContainer = resolved.color("warningContainer"),
            danger = resolved.color("danger"),
            onDanger = resolved.color("onDanger"),
            dangerContainer = resolved.color("dangerContainer"),
            overlay = resolved.color("overlay"),
            onOverlay = resolved.color("onOverlay"),
            favorite = resolved.color("favorite"),
            mediaBackground = resolved.color("mediaBackground"),
            onMedia = resolved.color("onMedia"),
            mediaSurface = resolved.color("mediaSurface"),
            resolved = resolved
        )

    /** Predeterminada integrada (fallback y tests de contraste). */
    val lightTheme: Theme = themeFrom(
        ThemeTokens.builtinDocument()
            .resolve(ThemePalette.DEFAULT, dark = false)
    )
    val darkTheme: Theme = themeFrom(
        ThemeTokens.builtinDocument()
            .resolve(ThemePalette.DEFAULT, dark = true)
    )

    // Documento CSV cargado una vez desde assets; si falla, fallback.
    @Volatile
    private var document: ThemeTokens.ThemeDocument? = null
    private val resolvedCache =
        mutableMapOf<Pair<ThemePalette, Boolean>, Theme>()

    /** Diagnóstico del CSV cargado (filas rechazadas), para Ajustes. */
    @Volatile
    var themeDiagnostics: List<ThemeTokens.RejectedRow> = emptyList()
        private set

    /**
     * Carga (una vez) el CSV de assets. Idempotente y sin lanzar: un
     * asset ausible/corrupto deja el fallback integrado y diagnóstico.
     */
    /** Fuerza recarga tras importar/restaurar tema CSV (C2). */
    fun reloadTheme(context: Context) {
        synchronized(this) { document = null; resolvedCache.clear() }
        initialize(context)
    }

    fun initialize(context: Context) {
        if (document != null) return
        synchronized(this) {
            if (document != null) return
            document = try {
                val csv = context.assets
                    .open(ThemeTokens.ASSET_NAME)
                    .bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
                ThemeTokens.parse(csv)
            } catch (t: Throwable) {
                ThemeTokens.ThemeDocument(
                    ThemeTokens.CSV_VERSION, emptyList(),
                    listOf(
                        ThemeTokens.RejectedRow(
                            0,
                            "No se pudo leer ${ThemeTokens.ASSET_NAME} " +
                                "(${t.javaClass.simpleName}); fallback.",
                            ""
                        )
                    )
                )
            }
            // Tema CSV importado (C2): sus filas van DESPUÉS de las
            // del asset (a igual especificidad gana la última) y pasan
            // por la misma validación de contraste/fallback al resolver.
            val custom = runCatching {
                Settings.readCustomThemeCsv(context)
            }.getOrDefault("")
            if (custom.isNotBlank()) {
                val imported = ThemeTokens.parse(custom)
                document = ThemeTokens.ThemeDocument(
                    document!!.version,
                    document!!.rows + imported.rows,
                    document!!.diagnostics + imported.diagnostics)
            }
            themeDiagnostics = document!!.diagnostics
            resolvedCache.clear()
        }
    }

    /** Tema de una paleta/modo concretos (muestras, reproductor). */
    fun Context.themeFor(palette: ThemePalette, dark: Boolean): Theme {
        initialize(this)
        return synchronized(UiKit) {
            resolvedCache.getOrPut(palette to dark) {
                themeFrom(document!!.resolve(palette, dark))
            }
        }
    }

    /**
     * Espaciado (dp), radios (dp), tipografía (sp) y elevación del
     * estilo activo, desde el CSV. Getters sobre el tema actual: al
     * recrear por cambio de paleta/modo todo nace con los nuevos.
     */
    object Tokens {
        private fun dim(name: String): Float =
            currentDims[name] ?: ThemeTokens.BUILTIN_DIMS.getValue(name)

        val SCREEN_PADDING: Int get() = dim("space.screen").toInt()
        val CARD_PADDING: Int get() = dim("space.card").toInt()
        val GAP: Int get() = dim("space.gap").toInt()
        val SECTION_GAP: Int get() = dim("space.section").toInt()
        val RADIUS_CARD: Int get() = dim("radius.card").toInt()
        val RADIUS_CONTROL: Int get() = dim("radius.control").toInt()
        val RADIUS_CHIP: Int get() = dim("radius.chip").toInt()
        val RADIUS_NAV_PILL: Int get() = dim("radius.navPill").toInt()
        val RADIUS_THUMBNAIL: Int get() = dim("radius.thumbnail").toInt()
        val MIN_TOUCH: Int get() = dim("space.touch").toInt()
        val ELEVATION_CARD: Int get() = dim("elevation.card").toInt()
        val ELEVATION_NAV: Int get() = dim("elevation.nav").toInt()
        val ELEVATION_STRIP: Int get() = dim("elevation.strip").toInt()
        val TITLE: Float get() = dim("type.title")
        val HEADER: Float get() = dim("type.header")
        val SECTION: Float get() = dim("type.section")
        val BODY: Float get() = dim("type.body")
        val SMALL: Float get() = dim("type.small")
        val NAV: Float get() = dim("type.nav")
    }

    @Volatile
    private var currentDims: Map<String, Float> = ThemeTokens.BUILTIN_DIMS

    fun Context.isDarkMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    /** Tema activo: paleta guardada + modo resuelto de la configuración. */
    fun Context.theme(): Theme {
        val base = themeFor(Settings.readPalette(this), isDarkMode())
        currentDims = base.resolved.dims
        // Contraste reforzado (C2): texto secundario = principal y
        // bordes = texto principal; sigue siendo AA por construcción.
        return if (runCatching { Settings.readHighContrast(this) }
                .getOrDefault(false)) {
            base.copy(muted = base.onSurface, outline = base.onSurface)
        } else base
    }

    fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ---- Fondos redondeados ----

    fun Context.rounded(fill: Int, radiusDp: Int, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (stroke != null) setStroke(max(1, dp(1)), stroke)
        }

    /** Fondo con estado pulsado/deshabilitado para botones y chips. */
    private fun Context.statefulBackground(
        normal: Int, pressed: Int, disabled: Int, radiusDp: Int, stroke: Int? = null
    ): android.graphics.drawable.StateListDrawable =
        android.graphics.drawable.StateListDrawable().apply {
            addState(
                intArrayOf(-android.R.attr.state_enabled),
                rounded(disabled, radiusDp, stroke)
            )
            addState(
                intArrayOf(android.R.attr.state_pressed),
                rounded(pressed, radiusDp, stroke)
            )
            addState(intArrayOf(), rounded(normal, radiusDp, stroke))
        }

    private fun blend(color: Int, other: Int, ratio: Float): Int {
        fun channel(shift: Int): Int {
            val a = (color shr shift) and 0xFF
            val b = (other shr shift) and 0xFF
            return (a * (1 - ratio) + b * ratio).toInt()
        }
        return (0xFF shl 24) or (channel(16) shl 16) or
            (channel(8) shl 8) or channel(0)
    }

    // ---- Texto ----

    fun Context.label(
        text: String,
        size: Float = Tokens.BODY,
        bold: Boolean = false,
        topMarginDp: Int = 10
    ): TextView {
        val theme = theme()
        return TranslatedTextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(
                when {
                    size >= Tokens.HEADER || bold -> theme.onSurface
                    size <= Tokens.SMALL -> theme.muted
                    else -> theme.onSurface
                }
            )
            if (bold || size >= Tokens.HEADER) {
                setTypeface(typeface, Typeface.BOLD)
            }
            setLineSpacing(0f, 1.15f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(topMarginDp) }
        }
    }

    /**
     * Cabecera de pantalla: título + subtítulo de estado/contexto. En
     * ventanas bajas (landscape/multiwindow) se compacta para dejar sitio
     * al contenido: título menor y subtítulo de una línea con ellipsis.
     */
    fun Context.header(title: String, subtitle: String): LinearLayout {
        val theme = theme()
        val window = responsiveWindow()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(label(
                title, Responsive.headerTitleSp(window), bold = true,
                topMarginDp = if (window.isShort) 4 else 8
            ).apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            if (Responsive.showHeaderSubtitle(window)) {
                addView(label(subtitle, Tokens.SMALL, topMarginDp = 2).apply {
                    setTextColor(theme.muted)
                    maxLines = Responsive.headerSubtitleMaxLines(window)
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
            }
        }
    }

    fun Context.sectionTitle(text: String): TextView =
        label(text, Tokens.SECTION, bold = true, topMarginDp = Tokens.SECTION_GAP)

    fun Context.caption(text: String, topMarginDp: Int = 4): TextView =
        label(text, Tokens.SMALL, topMarginDp = topMarginDp).apply {
            setTextColor(theme().muted)
        }

    // ---- Botones ----

    enum class ButtonKind { PRIMARY, SECONDARY, DANGER, TEXT }

    private fun Context.styledButton(
        text: String,
        kind: ButtonKind,
        iconRes: Int = 0,
        singleLine: Boolean = false,
        action: () -> Unit
    ): Button {
        val theme = theme()
        val (fill, content, stroke) = when (kind) {
            ButtonKind.PRIMARY -> Triple(theme.primary, theme.onPrimary, null)
            ButtonKind.SECONDARY -> Triple(theme.surface, theme.onSurface, theme.outline)
            ButtonKind.DANGER -> Triple(theme.dangerContainer, theme.danger, null)
            ButtonKind.TEXT -> Triple(Color.TRANSPARENT, theme.primaryText, null)
        }
        return TranslatedButton(this).apply {
            this.text = text
            isAllCaps = false
            textSize = Tokens.BODY
            if (singleLine) {
                // En filas estrechas la etiqueta se reduce antes que partirse.
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
                minWidth = 0
                minimumWidth = 0
                TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    this, 11, Tokens.BODY.toInt(), 1, TypedValue.COMPLEX_UNIT_SP
                )
            } else {
                maxLines = 3
            }
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(
                ColorStateList(
                    arrayOf(
                        intArrayOf(-android.R.attr.state_enabled),
                        intArrayOf()
                    ),
                    intArrayOf(theme.muted, content)
                )
            )
            background = statefulBackground(
                normal = fill,
                pressed = blend(fill, theme.onSurface, 0.12f),
                disabled = theme.surfaceVariant,
                radiusDp = Tokens.RADIUS_CONTROL,
                stroke = stroke
            )
            minHeight = dp(Tokens.MIN_TOUCH)
            minimumHeight = dp(Tokens.MIN_TOUCH)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            if (iconRes != 0) {
                setCompoundDrawablesWithIntrinsicBounds(iconRes, 0, 0, 0)
                compoundDrawablePadding = dp(8)
                compoundDrawableTintList = ColorStateList.valueOf(content)
            }
            setOnClickListener { action() }
        }
    }

    /** Acción primaria a ancho completo. */
    fun Context.button(text: String, action: () -> Unit): Button =
        styledButton(text, ButtonKind.PRIMARY, action = action).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(Tokens.GAP) }
        }

    fun Context.primaryButton(
        text: String, iconRes: Int = 0, action: () -> Unit
    ): Button = styledButton(text, ButtonKind.PRIMARY, iconRes, action = action).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(Tokens.GAP) }
    }

    fun Context.secondaryButton(
        text: String, iconRes: Int = 0, action: () -> Unit
    ): Button = styledButton(text, ButtonKind.SECONDARY, iconRes, action = action).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(Tokens.GAP) }
    }

    fun Context.dangerButton(text: String, action: () -> Unit): Button =
        styledButton(text, ButtonKind.DANGER, action = action).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(Tokens.GAP) }
        }

    /** Botón en fila (peso 1), secundario por defecto. */
    fun Context.rowButton(text: String, action: () -> Unit): Button =
        styledButton(text, ButtonKind.SECONDARY, singleLine = true, action = action).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply {
                topMargin = dp(Tokens.GAP)
                marginEnd = dp(6)
            }
        }

    fun Context.rowPrimaryButton(text: String, action: () -> Unit): Button =
        styledButton(text, ButtonKind.PRIMARY, singleLine = true, action = action).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply {
                topMargin = dp(Tokens.GAP)
                marginEnd = dp(6)
            }
        }

    /** Chip de filtro seleccionable (Favoritos/Papelera/Carpetas…). */
    fun Context.chip(text: String, selected: Boolean, action: () -> Unit): Button {
        val theme = theme()
        return TranslatedButton(this).apply {
            this.text = text
            isAllCaps = false
            setSingleLine(true)
            textSize = Tokens.SMALL + 1
            setTypeface(typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(
                if (selected) theme.onPrimaryContainer else theme.onSurface
            )
            background = statefulBackground(
                normal = if (selected) theme.primaryContainer else theme.surface,
                pressed = theme.surfaceVariant,
                disabled = theme.surfaceVariant,
                radiusDp = Tokens.RADIUS_CHIP,
                stroke = if (selected) null else theme.outline
            )
            minHeight = dp(Tokens.MIN_TOUCH)
            minimumHeight = dp(Tokens.MIN_TOUCH)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            contentDescription = if (selected) tr(text) + ", " +
                I18n.t("a11y.selected") else tr(text)
            setOnClickListener { action() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(Tokens.GAP)
                marginEnd = dp(8)
            }
        }
    }

    /** Reaplica el estado seleccionado a un chip ya creado. */
    fun Context.styleChip(chip: Button, selected: Boolean, text: String) {
        val theme = theme()
        chip.text = tr(text)
        chip.setTypeface(chip.typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
        chip.setTextColor(if (selected) theme.onPrimaryContainer else theme.onSurface)
        chip.background = statefulBackground(
            normal = if (selected) theme.primaryContainer else theme.surface,
            pressed = theme.surfaceVariant,
            disabled = theme.surfaceVariant,
            radiusDp = Tokens.RADIUS_CHIP,
            stroke = if (selected) null else theme.outline
        )
        chip.contentDescription = if (selected) tr(text) + ", " +
                I18n.t("a11y.selected") else tr(text)
    }

    /**
     * Opción de un selector segmentado (Sistema/Claro/Oscuro): una línea
     * con auto-size antes que partirse, estado seleccionado con contenedor
     * primario y descripción accesible con el estado.
     */
    fun Context.segmentedOption(
        text: String,
        selected: Boolean,
        action: () -> Unit
    ): Button {
        val theme = theme()
        return Button(this).apply {
            this.text = tr(text)
            isAllCaps = false
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
            minWidth = 0
            minimumWidth = 0
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, 11, Tokens.BODY.toInt(), 1, TypedValue.COMPLEX_UNIT_SP
            )
            textSize = Tokens.BODY
            setTypeface(typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(
                if (selected) theme.onPrimaryContainer else theme.onSurface
            )
            background = statefulBackground(
                normal = if (selected) theme.primaryContainer else theme.surface,
                pressed = theme.surfaceVariant,
                disabled = theme.surfaceVariant,
                radiusDp = Tokens.RADIUS_CONTROL,
                stroke = if (selected) theme.primaryText else theme.outline
            )
            minHeight = dp(Tokens.MIN_TOUCH)
            minimumHeight = dp(Tokens.MIN_TOUCH)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            contentDescription = if (selected) tr(text) + ", " +
                I18n.t("a11y.selected") else tr(text)
            isSelected = selected
            setOnClickListener { action() }
        }
    }

    /**
     * Opción de paleta con muestras claro/oscuro (primario y contenedor
     * de cada modo): fila táctil completa, texto que envuelve con fuente
     * grande y estado seleccionado con borde primario + «Activada».
     * Las muestras salen del CSV resuelto, no de colores literales.
     */
    fun Context.paletteOption(
        palette: ThemePalette,
        selected: Boolean,
        action: () -> Unit
    ): LinearLayout {
        val theme = theme()
        val light = themeFor(palette, dark = false)
        val dark = themeFor(palette, dark = true)
        fun swatch(color: Int, stroke: Int?): View = View(this).apply {
            background = rounded(color, Tokens.RADIUS_CONTROL, stroke)
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
                .apply { marginEnd = dp(6) }
            importantForAccessibility =
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            addView(label(
                palette.label + if (selected) " · Activada" else "",
                Tokens.BODY, bold = true, topMarginDp = 0
            ))
            addView(caption(palette.description, topMarginDp = 2))
        }
        val swatches = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(swatch(light.primary, null))
            addView(swatch(light.primaryContainer, light.outline))
            addView(swatch(dark.primary, null))
            addView(swatch(dark.surface, dark.outline))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            isSelected = selected
            contentDescription = tr(
                "Paleta ${palette.label}. " + palette.description +
                    if (selected) " Activada." else "")
            background = statefulBackground(
                normal = if (selected) theme.primaryContainer
                else theme.surface,
                pressed = theme.surfaceVariant,
                disabled = theme.surfaceVariant,
                radiusDp = Tokens.RADIUS_CARD,
                stroke = if (selected) theme.primaryText else theme.outline
            )
            setPadding(dp(14), dp(12), dp(14), dp(12))
            minimumHeight = dp(Tokens.MIN_TOUCH)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(Tokens.GAP) }
            addView(texts)
            addView(swatches)
            setOnClickListener { action() }
        }
    }

    // ---- Contenedores ----

    /** Tarjeta de superficie con borde suave; el contenido va dentro. */
    fun Context.card(topMarginDp: Int = Tokens.GAP): LinearLayout {
        val theme = theme()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(theme.surface, Tokens.RADIUS_CARD, theme.outline)
            val cardPad = Responsive.cardPaddingDp(responsiveWindow())
            setPadding(dp(cardPad), dp(12), dp(cardPad), dp(cardPad))
            elevation = dp(Tokens.ELEVATION_CARD).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(topMarginDp) }
        }
    }

    /** Tarjeta de aviso (info/éxito/advertencia) con texto ya creado dentro. */
    fun Context.noticeCard(kind: NoticeKind, text: String): LinearLayout {
        val theme = theme()
        val (fill, content) = when (kind) {
            NoticeKind.INFO -> theme.primaryContainer to theme.onPrimaryContainer
            NoticeKind.SUCCESS -> theme.successContainer to theme.success
            NoticeKind.WARNING -> theme.warningContainer to theme.warning
            NoticeKind.DANGER -> theme.dangerContainer to theme.danger
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(fill, Tokens.RADIUS_CARD)
            setPadding(dp(Tokens.CARD_PADDING), dp(12), dp(Tokens.CARD_PADDING), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(Tokens.GAP) }
            addView(label(text, Tokens.BODY, topMarginDp = 0).apply {
                setTextColor(content)
            })
        }
    }

    enum class NoticeKind { INFO, SUCCESS, WARNING, DANGER }

    /** Barra de progreso fina con color primario. */
    fun Context.progressBar(): ProgressBar {
        val theme = theme()
        return ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(theme.primaryText)
            progressBackgroundTintList = ColorStateList.valueOf(theme.surfaceVariant)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(8)
            ).apply { topMargin = dp(Tokens.GAP) }
        }
    }

    // ---- Entradas ----

    fun Context.input(hint: String, initial: String = ""): EditText {
        val theme = theme()
        return EditText(this).apply {
            this.hint = tr(hint)
            setText(initial)
            setSingleLine(true)
            textSize = Tokens.BODY
            setTextColor(theme.onSurface)
            setHintTextColor(theme.muted)
            highlightColor = theme.primaryContainer
            background = rounded(theme.surface, Tokens.RADIUS_CONTROL, theme.outline)
            minHeight = dp(Tokens.MIN_TOUCH)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(Tokens.GAP) }
        }
    }

    /** Interruptor con título y descripción, objetivo táctil completo. */
    fun Context.switchRow(
        title: String,
        description: String,
        switch: Switch
    ): LinearLayout {
        val theme = theme()
        switch.apply {
            text = tr(title)
            maxLines = 3
            textSize = Tokens.BODY
            setTextColor(theme.onSurface)
            // Tinte explícito: no depender del acento del tema del
            // sistema cuando la preferencia fuerza claro u oscuro.
            thumbTintList = ColorStateList(
                arrayOf(
                    intArrayOf(android.R.attr.state_checked),
                    intArrayOf(-android.R.attr.state_enabled),
                    intArrayOf()
                ),
                intArrayOf(theme.primaryText, theme.outline, theme.muted)
            )
            trackTintList = ColorStateList(
                arrayOf(
                    intArrayOf(android.R.attr.state_checked),
                    intArrayOf()
                ),
                intArrayOf(theme.primaryContainer, theme.surfaceVariant)
            )
            minHeight = dp(Tokens.MIN_TOUCH)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
            addView(switch)
            if (description.isNotEmpty()) {
                addView(caption(description, topMarginDp = 0))
            }
        }
    }

    // ---- Navegación inferior ----

    /**
     * Elemento de navegación: icono vectorial + etiqueta de una línea,
     * píldora de selección. La etiqueta visible puede acortarse
     * («Sincronizar») según el ancho/fuente; el contentDescription conserva
     * siempre el nombre completo. [styleNavItem] cambia el estado y
     * [refreshNavLabel] reaplica la etiqueta al redimensionar.
     */
    fun Context.navItem(
        label: String,
        iconRes: Int,
        tintIcon: Boolean = true,
        action: () -> Unit
    ): LinearLayout {
        val label = tr(label)
        val icon = android.widget.ImageView(this).apply {
            setImageResource(iconRes)
            // Iconos de servicio a color (degradado): sin tinte ni
            // recorte; teñirlos los convertía en un cuadrado sólido.
            tag = tintIcon
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = false
            setPadding(dp(1), dp(1), dp(1), dp(1))
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            contentDescription = null
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val text = TextView(this).apply {
            this.text = Responsive.navLabel(label, responsiveWindow())
            // Sin auto-size: con alto WRAP_CONTENT algunos fabricantes
            // miden la etiqueta a 0 y desaparece (captura realme v1.7.1).
            // Tamaño fijo legible + alto explícito: siempre visible.
            textSize = Tokens.NAV
            setSingleLine(true)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            includeFontPadding = true
            visibility = View.VISIBLE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(Responsive.navLabelHeightDp(responsiveWindow()))
            ).apply { topMargin = dp(2) }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            contentDescription = label
            tag = label
            setPadding(dp(4), dp(5), dp(4), dp(5))
            minimumHeight = dp(Responsive.navItemContentHeightDp(responsiveWindow()))
            minimumWidth = dp(Tokens.MIN_TOUCH)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
            )
            addView(icon)
            addView(text)
            setOnClickListener { action() }
        }
    }

    /** Reaplica la etiqueta (completa o corta) tras rotar/redimensionar. */
    fun Context.refreshNavLabel(item: LinearLayout) {
        val full = item.tag as? String ?: return
        val window = responsiveWindow()
        (item.getChildAt(1) as? TextView)?.apply {
            text = Responsive.navLabel(full, window)
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply {
                height = dp(Responsive.navLabelHeightDp(window))
            }
        }
        item.minimumHeight = dp(Responsive.navItemContentHeightDp(window))
        item.contentDescription = full
    }

    fun Context.styleNavItem(item: LinearLayout, selected: Boolean) {
        val theme = theme()
        val color = if (selected) theme.onPrimaryContainer else theme.muted
        item.background = if (selected) {
            rounded(theme.primaryContainer, Tokens.RADIUS_NAV_PILL)
        } else {
            null
        }
        (item.getChildAt(0) as? android.widget.ImageView)?.let { icon ->
            if (icon.tag == false) icon.clearColorFilter()
            else icon.setColorFilter(color)
        }
        (item.getChildAt(1) as? TextView)?.apply {
            setTextColor(color)
            setTypeface(typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
        item.isSelected = selected
    }

    /**
     * Fila de acciones responsive: horizontal con pesos iguales si cabe,
     * vertical apilada en ancho estrecho o fuente grande. Los botones
     * deben crearse con rowButton/rowPrimaryButton; al apilarse pasan a
     * ancho completo. Devuelve el contenedor ya orientado.
     */
    fun Context.actionRow(buttons: List<Button>): LinearLayout {
        val stack = Responsive.stackButtonRow(responsiveWindow(), buttons.size)
        return LinearLayout(this).apply {
            orientation = if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            buttons.forEachIndexed { index, button ->
                button.layoutParams = if (stack) {
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(Tokens.GAP) }
                } else {
                    LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ).apply {
                        topMargin = dp(Tokens.GAP)
                        if (index < buttons.lastIndex) marginEnd = dp(6)
                    }
                }
                addView(button)
            }
        }
    }

    /** Reorienta una fila creada con [actionRow] tras redimensionar. */
    fun Context.refreshActionRow(row: LinearLayout) {
        val buttons = (0 until row.childCount).mapNotNull {
            row.getChildAt(it) as? Button
        }
        val stack = Responsive.stackButtonRow(responsiveWindow(), buttons.size)
        row.orientation =
            if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        buttons.forEachIndexed { index, button ->
            button.layoutParams = if (stack) {
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(Tokens.GAP) }
            } else {
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply {
                    topMargin = dp(Tokens.GAP)
                    if (index < buttons.lastIndex) marginEnd = dp(6)
                }
            }
        }
    }

    /** Campo de diálogo con márgenes laterales en cualquier ancho. */
    fun Context.dialogField(field: EditText): android.widget.FrameLayout =
        android.widget.FrameLayout(this).apply {
            setPadding(dp(20), dp(4), dp(20), dp(4))
            field.layoutParams = android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(field)
        }

    /**
     * Aplica los insets al contenedor exterior (no al contenido desplazable):
     * así ninguna pantalla, ni al hacer scroll, queda bajo la barra de estado,
     * la cámara o la barra de navegación. targetSdk 35 dibuja edge-to-edge.
     */
    fun applySafeArea(root: View) {
        // Padding base de la vista + insets (no sustituir: en overlays el
        // padding lateral de diseño debe sumarse al de barras/recorte).
        val baseLeft = root.paddingLeft
        val baseTop = root.paddingTop
        val baseRight = root.paddingRight
        val baseBottom = root.paddingBottom
        root.setOnApplyWindowInsetsListener { view, insets ->
            val padding = if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                SafeAreaPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                SafeAreaPadding(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom
                )
            }
            view.setPadding(
                baseLeft + padding.left, baseTop + padding.top,
                baseRight + padding.right, baseBottom + padding.bottom
            )
            insets
        }
        root.requestApplyInsets()
    }

    // Formatos según idioma elegido (v1.37.0): un solo sitio, I18n.
    fun formatBytes(bytes: Long): String =
        es.redmidrive.app.i18n.I18n.formatBytes(bytes)

    fun formatDate(epochSec: Long): String =
        es.redmidrive.app.i18n.I18n.formatDate(epochSec)
}

/**
 * Lógica pura de presentación (testeable sin Android): contraste, breadcrumb,
 * traducción de errores y paso actual del flujo de copias.
 */
object UiLogic {

    /** Relación de contraste WCAG entre dos colores ARGB. */
    fun contrastRatio(foreground: Int, background: Int): Double =
        ThemeTokens.contrastRatio(foreground, background)

    /** «Pictures › Gallery › owner» a partir de una ruta del servidor. */
    fun breadcrumb(path: String): String =
        path.split('/').map { it.trim() }.filter { it.isNotEmpty() }
            .joinToString(" › ")
            .ifEmpty { I18n.translateUiText("Raíz") }

    /**
     * Traduce errores técnicos a un mensaje accionable. El detalle crudo se
     * conserva en el registro de fallos; aquí solo va lo que Adrian puede
     * hacer al respecto.
     */
    fun friendlyError(raw: String?): String {
        val trimmed = raw.orEmpty().trim()
        // Nunca JSON crudo ni volcados enormes al usuario (v1.48.0):
        // un error de servicio/proxy puede traer el cuerpo entero.
        val message = if (trimmed.startsWith("{") ||
            trimmed.startsWith("[") || trimmed.length > 400
        ) {
            if (es.redmidrive.app.i18n.I18n.current == "en") {
                es.redmidrive.app.i18n.I18n.t("error.generic")
            } else {
                "Algo salió mal. Inténtalo de nuevo."
            }
        } else {
            trimmed
        }
        val lower = message.lowercase(Locale.ROOT)
        // Errores localizados (v1.37.0): mismas señales, texto EN.
        if (es.redmidrive.app.i18n.I18n.current == "en") {
            val i18n = es.redmidrive.app.i18n.I18n
            return when {
                message.isBlank() -> i18n.t("error.generic")
                "401" in message || "revocado" in lower ->
                    i18n.errorFor(401)
                "sin conexión" in lower ||
                    "failed to connect" in lower ||
                    "timeout" in lower || "unreachable" in lower ->
                    i18n.errorFor(0)
                "409" in message -> i18n.errorFor(409)
                "429" in message -> i18n.errorFor(429)
                "503" in message -> i18n.errorFor(503)
                else -> i18n.translateUiText(message)
            }
        }
        return when {
            message.isBlank() -> "Algo salió mal. Inténtalo de nuevo."
            "revocado" in lower || "sin emparejar" in lower ->
                "Dispositivo revocado o no emparejado. Vuelve a " +
                    "emparejarlo con la frase maestra en Ajustes → Seguridad."
            "401" in message || "frase" in lower ->
                "Credencial rechazada (401): este dispositivo puede estar " +
                    "revocado o la frase de paso maestra no coincide. " +
                    "Revísalo en Ajustes → Seguridad."
            "sin conexión" in lower || "failed to connect" in lower ||
                "timeout" in lower || "unreachable" in lower ||
                "no se encontró" in lower || "no encontrado" in lower ->
                "No se localiza el servidor. Comprueba que estás en la Wi-Fi " +
                    "de casa y que el servidor está encendido."
            "bulk" in lower && "404" in message ->
                "El servidor NestStore aún no soporta el borrado masivo " +
                    "(404 en /api/files/bulk/…). Actualiza el servidor; " +
                    "no se ha borrado nada."
            "409" in message -> message
            "413" in message || "cuota" in lower ->
                "No cabe: se alcanzó la cuota del Drive en el servidor."
            "sha-256" in lower || "422" in message ->
                "La copia no coincide con el original (verificación " +
                    "SHA-256). No se ha dado por buena; reinténtalo."
            else -> message
        }
    }

    /** Paso actual del flujo de copias: 1 crear, 2 descargar, 3 confirmar. */
    fun backupStep(
        hasReadyPackage: Boolean,
        hasVerifiedDownload: Boolean,
        allConfirmed: Boolean
    ): Int = when {
        allConfirmed -> 3
        hasVerifiedDownload -> 3
        hasReadyPackage -> 2
        else -> 1
    }

    /**
     * Indicador «hay más chips» (v1.10.0): sustituye al fading edge de
     * Android, que dibujaba un rectángulo semitransparente sobre el chip
     * del borde (tapaba texto/borde de «Actualizar» en claro y oscuro).
     * El indicador vive FUERA del área desplazable (columna reservada),
     * así nunca se superpone a ningún control: visible solo si queda
     * contenido por desplazar a la derecha; al llegar al final (o si todo
     * cabe, en cualquier tamaño) se oculta sin mover el layout.
     */
    fun chipMoreIndicatorVisible(
        scrollX: Int, viewportWidth: Int, contentWidth: Int
    ): Boolean {
        if (viewportWidth <= 0 || contentWidth <= viewportWidth) return false
        // Margen de 1 px: el último píxel no debe parpadear el indicador.
        return scrollX + viewportWidth < contentWidth - 1
    }

    /** Progreso 0..1000 de bytes sin backup frente al umbral de aviso. */
    fun unbackedPermille(unbackedBytes: Long, thresholdBytes: Long): Int =
        if (thresholdBytes <= 0) 0
        else ((unbackedBytes.coerceAtLeast(0) * 1000) / thresholdBytes)
            .coerceIn(0, 1000).toInt()
}

/**
 * Muestra un diálogo traduciendo título/mensaje/botones/items y
 * vista personalizada al idioma activo (v1.48.0). Antes la mayoría
 * de diálogos se mostraba con .show() directo y quedaba en español
 * con English elegido. Traduce al mostrar y otra vez en el
 * siguiente frame (items de lista que aún no existían); es
 * idempotente y respeta NO_I18N_TAG (crashlog/datos).
 */
fun android.app.AlertDialog.Builder.showTranslated():
        android.app.AlertDialog {
    val dialog = create()
    dialog.showTranslated()
    return dialog
}

fun android.app.AlertDialog.showTranslated() {
    show()
    runCatching { UiKit.translateDialog(this) }
    window?.decorView?.post {
        runCatching { UiKit.translateDialog(this) }
    }
}
