package es.redmidrive.app.gallery
import es.redmidrive.app.R

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.view.Gravity
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import es.redmidrive.app.UiKit.dp
import es.redmidrive.app.UiKit.rounded
import es.redmidrive.app.UiKit.theme
import android.util.TypedValue
import androidx.core.widget.TextViewCompat
import es.redmidrive.app.DriveClient
import es.redmidrive.app.DriveFile
import es.redmidrive.app.UiKit

/** Adaptador de grid con reciclaje de vistas (sin dependencias nuevas). */
class GalleryAdapter(
    private val context: Context,
    private val imageLoader: ImageLoader
) : BaseAdapter() {

    private val items = mutableListOf<DriveFile>()

    /** Métricas de celda fijadas por la pantalla según el ancho (dp). */
    var cellWidthDp: Int = 112
        private set
    var thumbHeightDp: Int = 84
        private set

    fun setCellMetrics(cellWidthDp: Int, thumbHeightDp: Int) {
        if (this.cellWidthDp == cellWidthDp && this.thumbHeightDp == thumbHeightDp) return
        this.cellWidthDp = cellWidthDp
        this.thumbHeightDp = thumbHeightDp
        notifyDataSetChanged()
    }

    fun replace(files: List<DriveFile>) {
        items.clear()
        items += files
        notifyDataSetChanged()
    }

    fun append(files: List<DriveFile>) {
        val known = items.map { it.id }.toHashSet()
        items += files.filter { it.id !in known }
        notifyDataSetChanged()
    }

    fun update(file: DriveFile) {
        val index = items.indexOfFirst { it.id == file.id }
        if (index >= 0) {
            items[index] = file
            notifyDataSetChanged()
        }
    }

    /** Ids en selección múltiple; la celda marca ✓ y borde primario. */
    var selectedIds: Set<String> = emptySet()
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    /** Ids con copia en caché offline: badge «Sin conexión». */
    var offlineIds: Set<String> = emptySet()
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    /** Archivos cargados en orden (para «Seleccionar visibles»). */
    fun currentFiles(): List<DriveFile> = items.toList()

    fun remove(fileId: String) {
        if (items.removeAll { it.id == fileId }) notifyDataSetChanged()
    }

    override fun getCount(): Int = items.size
    override fun getItem(position: Int): DriveFile = items[position]
    override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()
    override fun hasStableIds(): Boolean = true

    private class Holder(
        val frame: FrameLayout,
        val image: ImageView,
        val badge: TextView,
        val star: ImageView,
        val check: TextView
    )

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val holder: Holder
        val view: LinearLayout
        if (convertView is LinearLayout && convertView.tag is Holder) {
            view = convertView
            holder = convertView.tag as Holder
        } else {
            val theme = context.theme()
            val image = ImageView(context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, context.dp(thumbHeightDp)
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = context.rounded(
                    theme.surfaceVariant, UiKit.Tokens.RADIUS_THUMBNAIL
                )
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(
                        v: View, outline: android.graphics.Outline
                    ) {
                        outline.setRoundRect(
                            0, 0, v.width, v.height,
                        context.dp(UiKit.Tokens.RADIUS_THUMBNAIL).toFloat()
                        )
                    }
                }
            }
            val badge = TextView(context).apply {
                textSize = 11f
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
                TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    this, 9, 11, 1, TypedValue.COMPLEX_UNIT_SP
                )
                setTextColor(theme.onOverlay)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                background = context.rounded(
                    theme.overlay, UiKit.Tokens.RADIUS_CHIP
                )
                setPadding(context.dp(8), context.dp(2), context.dp(8), context.dp(2))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.START
                ).apply {
                    marginStart = context.dp(6)
                    bottomMargin = context.dp(6)
                }
            }
            val star = ImageView(context).apply {
                setImageResource(R.drawable.ic_star)
                setColorFilter(theme.favorite)
                layoutParams = FrameLayout.LayoutParams(
                    context.dp(20), context.dp(20),
                    Gravity.TOP or Gravity.END
                ).apply {
                    marginEnd = context.dp(6)
                    topMargin = context.dp(6)
                }
                contentDescription = "Favorito"
            }
            val check = TextView(context).apply {
                text = "✓"
                textSize = 15f
                gravity = Gravity.CENTER
                setTextColor(theme.onPrimary)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                background = context.rounded(
                    theme.primary, UiKit.Tokens.RADIUS_CHIP
                )
                layoutParams = FrameLayout.LayoutParams(
                    context.dp(26), context.dp(26),
                    Gravity.TOP or Gravity.START
                ).apply {
                    marginStart = context.dp(6)
                    topMargin = context.dp(6)
                }
                contentDescription = "Seleccionado"
                visibility = View.GONE
            }
            val frame = FrameLayout(context).apply {
                addView(image)
                addView(badge)
                addView(star)
                addView(check)
            }
            view = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = context.rounded(
                theme.surface, UiKit.Tokens.RADIUS_CARD, theme.outline
            )
                // Celda solo imagen (v1.29.0): sin nombre ni tamaño;
                // ambos quedan en detalle y vista lista.
                setPadding(context.dp(3), context.dp(3),
                    context.dp(3), context.dp(3))
                addView(frame)
            }
            holder = Holder(frame, image, badge, star, check)
            view.tag = holder
        }
        // Métricas responsive también en vistas recicladas tras rotar.
        holder.image.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, context.dp(thumbHeightDp)
        )
        holder.badge.maxWidth = context.dp((cellWidthDp - 28).coerceAtLeast(48))
        val file = items[position]
        val badges = GalleryChromeLogic.gridBadges(
            file, offline = file.id in offlineIds)
        holder.badge.text = badges.joinToString(" · ")
        holder.badge.visibility =
            if (badges.isEmpty()) View.GONE else View.VISIBLE
        holder.star.visibility = if (file.favorite) View.VISIBLE else View.GONE
        val selected = file.id in selectedIds
        holder.check.visibility = if (selected) View.VISIBLE else View.GONE
        // Borde primario grueso en seleccionadas; el fondo se reaplica
        // también al reciclar para no arrastrar el estado anterior.
        val theme = context.theme()
        view.background = if (selected) {
            context.rounded(
                theme.primaryContainer, UiKit.Tokens.RADIUS_CARD,
                theme.primaryText
            )
        } else {
            context.rounded(
                theme.surface, UiKit.Tokens.RADIUS_CARD, theme.outline
            )
        }
        holder.image.contentDescription =
            "${file.name}, ${file.typeLabel}" +
                (if (file.isMotion) ", " +
                    es.redmidrive.app.i18n.I18n.t("motion.badge") else "") +
                (if (file.favorite) ", favorito" else "") +
                (if (selected) ", seleccionado" else "")
        view.contentDescription = holder.image.contentDescription
        val placeholder = when {
            file.isVideo -> android.R.drawable.ic_media_play
            file.isAudio -> android.R.drawable.ic_lock_silent_mode_off
            file.trashed -> android.R.drawable.ic_menu_delete
            else -> android.R.drawable.ic_menu_save
        }
        if (!file.trashed && (file.isImage || file.hasThumbnail)) {
            // Sin tinte sobre la foto; el placeholder del loader es
            // transitorio y la miniatura llega sin teñir.
            holder.image.imageTintList = null
            // Miniatura también para vídeo/PDF si el realme la generó y
            // subió; si la carga falla queda el placeholder por tipo.
            imageLoader.load(
                holder.image, file, DriveClient.ImageKind.THUMBNAIL,
                placeholderRes = placeholder,
                // Decodificar a tamaño visible de la celda (v1.21.0).
                targetPx = context.dp(maxOf(cellWidthDp, thumbHeightDp))
            )
        } else {
            holder.image.tag = null
            holder.image.setImageResource(placeholder)
            // Placeholder del sistema teñido con token: visible y con
            // contraste en claro y oscuro sobre surfaceVariant.
            holder.image.imageTintList =
                android.content.res.ColorStateList.valueOf(theme.muted)
        }
        return view
    }
}
