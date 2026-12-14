package es.redmidrive.app.c2

import es.redmidrive.app.showTranslated

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlin.concurrent.thread
import es.redmidrive.app.DriveClient
import es.redmidrive.app.DriveFile
import es.redmidrive.app.GalleryRepository
import es.redmidrive.app.UiKit.caption
import es.redmidrive.app.UiKit.label
import es.redmidrive.app.UiKit.primaryButton
import es.redmidrive.app.UiKit.secondaryButton

/**
 * Editor no destructivo (C2): recorte central, rotación 90° y
 * brillo/contraste/saturación con receta JSON. Render en el realme;
 * guarda como NUEVA VERSIÓN o COPIA, el original nunca se toca.
 * Antes/después: botón alterna la vista previa con el original.
 */
object ImageEditor {

    fun open(
        activity: Activity, repository: GalleryRepository,
        file: DriveFile, onSaved: () -> Unit
    ) {
        Toast.makeText(activity, es.redmidrive.app.UiKit.tr("Cargando imagen…"),
            Toast.LENGTH_SHORT).show()
        thread {
            runCatching {
                val client = repository.analysisClient()
                val bytes = if (file.size <= 25L * 1024 * 1024) {
                    val out = ByteArrayOutputStream()
                    client.downloadOriginal(file.id, out)
                    out.toByteArray()
                } else {
                    client.imageBytes(
                        file.id, DriveClient.ImageKind.PREVIEW)
                }
                val bitmap = decodeBounded(bytes, 2048)
                    ?: error("No se pudo decodificar la imagen")
                activity.runOnUiThread {
                    showEditor(activity, repository, file, bitmap,
                        onSaved)
                }
            }.onFailure {
                activity.runOnUiThread {
                    Toast.makeText(activity,
                        es.redmidrive.app.UiKit.tr("Editor: ${it.message}"), Toast.LENGTH_LONG)
                        .show()
                }
            }
        }
    }

    private fun decodeBounded(bytes: ByteArray, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) /
            (sample * 2) >= maxSide) sample *= 2
        return BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /** Render puro de la receta sobre el bitmap (original intacto). */
    fun render(source: Bitmap, recipe: EditRecipe): Bitmap {
        val r = recipe.validated()
        val left = (source.width * r.cropLeft).toInt()
        val top = (source.height * r.cropTop).toInt()
        val width = maxOf(1,
            (source.width * (r.cropRight - r.cropLeft)).toInt())
        val height = maxOf(1,
            (source.height * (r.cropBottom - r.cropTop)).toInt())
        var bitmap = Bitmap.createBitmap(
            source, left.coerceAtMost(source.width - 1),
            top.coerceAtMost(source.height - 1),
            width.coerceAtMost(source.width - left),
            height.coerceAtMost(source.height - top))
        if (r.rotateDegrees != 0) {
            val matrix = Matrix().apply {
                postRotate(r.rotateDegrees.toFloat())
            }
            bitmap = Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }
        if (r.brightness == 0f && r.contrast == 1f &&
            r.saturation == 1f) return bitmap
        val out = Bitmap.createBitmap(
            bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val saturation = ColorMatrix().apply {
            setSaturation(r.saturation)
        }
        val scale = r.contrast
        val translate = (-0.5f * scale + 0.5f + r.brightness) * 255f
        val contrast = ColorMatrix(floatArrayOf(
            scale, 0f, 0f, 0f, translate,
            0f, scale, 0f, 0f, translate,
            0f, 0f, scale, 0f, translate,
            0f, 0f, 0f, 1f, 0f))
        contrast.postConcat(saturation)
        val paint = Paint().apply {
            colorFilter = ColorMatrixColorFilter(contrast)
        }
        Canvas(out).drawBitmap(bitmap, 0f, 0f, paint)
        return out
    }

    private fun showEditor(
        activity: Activity, repository: GalleryRepository,
        file: DriveFile, source: Bitmap, onSaved: () -> Unit
    ) {
        var recipe = EditRecipe()
        var showingOriginal = false
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 24)
        }
        val preview = ImageView(activity).apply {
            adjustViewBounds = true
            maxHeight = 900
            contentDescription = "Vista previa de la edición"
            setImageBitmap(source)
        }
        content.addView(preview)
        val status = activity.caption(
            "El original no se toca: guardar crea versión o copia.")
        content.addView(status)

        fun refresh() {
            preview.setImageBitmap(
                if (showingOriginal) source else render(source, recipe))
        }
        fun slider(
            title: String, initial: Int,
            onChange: (Int) -> Unit
        ) {
            content.addView(activity.label(title, 14f, bold = true))
            val bar = SeekBar(activity).apply {
                max = 100
                progress = initial
                contentDescription = title
                minHeight = 48
                setOnSeekBarChangeListener(
                    object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(
                            seekBar: SeekBar?, progress: Int,
                            fromUser: Boolean
                        ) {
                            onChange(progress); refresh()
                        }
                        override fun onStartTrackingTouch(
                            seekBar: SeekBar?) = Unit
                        override fun onStopTrackingTouch(
                            seekBar: SeekBar?) = Unit
                    })
            }
            content.addView(bar)
        }
        slider("Recorte (margen %)", 0) { p ->
            val margin = p / 200f  // 0..0.5 por lado
            recipe = recipe.copy(
                cropLeft = margin, cropTop = margin,
                cropRight = 1f - margin, cropBottom = 1f - margin)
        }
        slider("Brillo", 50) { p ->
            recipe = recipe.copy(brightness = (p - 50) / 100f)
        }
        slider("Contraste", 50) { p ->
            recipe = recipe.copy(contrast = 0.5f + p / 100f)
        }
        slider("Saturación", 50) { p ->
            recipe = recipe.copy(saturation = p / 50f)
        }
        content.addView(activity.secondaryButton("Rotar 90°") {
            recipe = recipe.copy(
                rotateDegrees = recipe.rotateDegrees + 90)
            refresh()
        })
        content.addView(activity.secondaryButton(
            "Antes / después") {
            showingOriginal = !showingOriginal
            status.text = if (showingOriginal) "Viendo el original."
                else "Viendo la edición."
            refresh()
        })

        val dialog = AlertDialog.Builder(activity)
            .setTitle("Editar «${file.name}»")
            .setView(ScrollView(activity).apply { addView(content) })
            .setNegativeButton("Cancelar", null)
            .create()

        fun save(mode: String) {
            if (recipe.isIdentity) {
                Toast.makeText(activity,
                    es.redmidrive.app.UiKit.tr("Sin cambios que guardar."), Toast.LENGTH_SHORT)
                    .show()
                return
            }
            status.text = "Guardando…"
            thread {
                runCatching {
                    val edited = render(source, recipe)
                    val out = ByteArrayOutputStream()
                    edited.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    val bytes = out.toByteArray()
                    val sha = MessageDigest.getInstance("SHA-256")
                        .digest(bytes)
                        .joinToString("") { "%02x".format(it) }
                    val client = repository.analysisClient()
                    val name = if (mode == "copy") {
                        file.name.substringBeforeLast('.') +
                            " (editada).jpg"
                    } else file.name
                    val init = client.initUpload(
                        name = name, folder = file.folder,
                        mime = "image/jpeg", size = bytes.size.toLong(),
                        sha256 = sha, folderId = file.folderId,
                        useFolderId = true,
                        source = if (mode == "version") "version"
                            else "manual",
                        versionOfFileId = if (mode == "version")
                            file.id else null)
                    if (init is DriveClient.InitResult.Started) {
                        var offset = init.offset
                        while (offset < bytes.size) {
                            val chunk = bytes.copyOfRange(
                                offset.toInt(),
                                minOf(bytes.size,
                                    offset.toInt() + 4 * 1024 * 1024))
                            offset = client.patchChunk(
                                init.uploadId, offset, chunk, chunk.size)
                        }
                        client.complete(init.uploadId)
                    }
                    client.c2Post(
                        mapOf("mode" to mode,
                            "recipe" to recipe.toMap()),
                        "files", file.id, "edit-recipe")
                    mode
                }.onSuccess { savedMode ->
                    activity.runOnUiThread {
                        dialog.dismiss()
                        Toast.makeText(activity,
                            es.redmidrive.app.UiKit.tr(
                                if (savedMode == "version")
                                    "Guardado como nueva versión."
                                else "Guardado como copia editada."),
                            Toast.LENGTH_LONG).show()
                        onSaved()
                    }
                }.onFailure {
                    activity.runOnUiThread {
                        status.text = "Error: ${it.message}"
                    }
                }
            }
        }
        content.addView(activity.primaryButton(
            "Guardar como nueva versión") { save("version") })
        content.addView(activity.secondaryButton(
            "Guardar como copia") { save("copy") })
        dialog.showTranslated()
    }
}
