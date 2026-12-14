package es.redmidrive.app.cluster

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.atomic.AtomicBoolean

/** Decodificación QR pura desde luminancia Y (testeable sin cámara). */
object QrDecodeLogic {
    fun decodeLuminance(
        luminance: ByteArray, width: Int, height: Int
    ): String? {
        if (width <= 0 || height <= 0 ||
            luminance.size < width * height
        ) {
            return null
        }
        val source = PlanarYUVLuminanceSource(
            luminance, width, height, 0, 0, width, height, false
        )
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        val reader = MultiFormatReader()
        reader.setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to
                    listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true
            )
        )
        return try {
            reader.decodeWithState(bitmap).text
        } catch (e: Exception) {
            null
        } finally {
            reader.reset()
        }
    }
}

/**
 * Escáner QR de cámara (v1.42.0) para unir nodos: Camera2 +
 * ImageReader YUV + ZXing local. Solo acepta QR de unión NestStore
 * (el resto se ignora y sigue escaneando); el resultado vuelve a
 * Ajustes → Clúster, que pide la frase maestra antes de unir.
 */
class QrScannerActivity : Activity() {

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private lateinit var preview: TextureView
    private lateinit var statusView: TextView
    private val finished = AtomicBoolean(false)
    @Volatile private var decoding = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preview = TextureView(this)
        statusView = TextView(this).apply {
            text = "Apunta al QR del nodo nuevo " +
                "(web del servidor → Clúster doméstico)"
            textSize = 16f
            setPadding(32, 32, 32, 32)
            gravity = Gravity.CENTER
        }
        val cancel = Button(this).apply {
            text = "Cancelar"
            setOnClickListener { finish() }
        }
        val root = FrameLayout(this)
        root.addView(
            preview,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        root.addView(
            statusView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP
            )
        )
        root.addView(
            cancel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            )
        )
        setContentView(root)
        if (checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA &&
            grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED
        ) {
            statusView.text = "Sin permiso de cámara: pega el texto del " +
                "QR a mano en Ajustes → Clúster."
        }
    }

    override fun onResume() {
        super.onResume()
        cameraThread = HandlerThread("qr-scanner").also { it.start() }
        cameraHandler = Handler(cameraThread!!.looper)
        if (preview.isAvailable) {
            openCamera()
        } else {
            preview.surfaceTextureListener =
                object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        surface: SurfaceTexture, width: Int, height: Int
                    ) = openCamera()

                    override fun onSurfaceTextureSizeChanged(
                        surface: SurfaceTexture, width: Int, height: Int
                    ) = Unit

                    override fun onSurfaceTextureDestroyed(
                        surface: SurfaceTexture
                    ): Boolean = true

                    override fun onSurfaceTextureUpdated(
                        surface: SurfaceTexture
                    ) = Unit
                }
        }
    }

    override fun onPause() {
        closeCamera()
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
        super.onPause()
    }

    private fun openCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = getSystemService(Context.CAMERA_SERVICE)
            as CameraManager
        val cameraId = manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(
                CameraCharacteristics.LENS_FACING
            ) == CameraCharacteristics.LENS_FACING_BACK
        } ?: manager.cameraIdList.firstOrNull() ?: run {
            statusView.text = "Este teléfono no expone cámara trasera."
            return
        }
        imageReader = ImageReader.newInstance(
            1280, 720, ImageFormat.YUV_420_888, 2
        ).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    if (!decoding && !finished.get()) {
                        decoding = true
                        val plane = image.planes[0]
                        val buffer = plane.buffer
                        val rowStride = plane.rowStride
                        val width = image.width
                        val height = image.height
                        val luminance = ByteArray(width * height)
                        val row = ByteArray(rowStride)
                        for (y in 0 until height) {
                            buffer.position(y * rowStride)
                            val toRead = minOf(rowStride, buffer.remaining())
                            buffer.get(row, 0, toRead)
                            System.arraycopy(
                                row, 0, luminance, y * width,
                                minOf(width, toRead)
                            )
                        }
                        val text = QrDecodeLogic.decodeLuminance(
                            luminance, width, height
                        )
                        if (text != null && ClusterLogic.isJoinQr(text)) {
                            if (finished.compareAndSet(false, true)) {
                                runOnUiThread {
                                    setResult(
                                        RESULT_OK,
                                        Intent().putExtra(EXTRA_QR_TEXT, text)
                                    )
                                    finish()
                                }
                            }
                        }
                        decoding = false
                    }
                } catch (e: Exception) {
                    decoding = false
                } finally {
                    image.close()
                }
            }, cameraHandler)
        }
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    startPreview(camera)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    runOnUiThread {
                        statusView.text =
                            "No se pudo abrir la cámara (error $error)."
                    }
                }
            }, cameraHandler)
        } catch (e: Exception) {
            statusView.text = "No se pudo abrir la cámara: ${e.message}"
        }
    }

    private fun startPreview(camera: CameraDevice) {
        val texture = preview.surfaceTexture ?: return
        texture.setDefaultBufferSize(1280, 720)
        val previewSurface = Surface(texture)
        val readerSurface = imageReader?.surface ?: return
        try {
            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                listOf(previewSurface, readerSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(
                        captureSession: CameraCaptureSession
                    ) {
                        session = captureSession
                        val request = camera.createCaptureRequest(
                            CameraDevice.TEMPLATE_PREVIEW
                        ).apply {
                            addTarget(previewSurface)
                            addTarget(readerSurface)
                            set(
                                CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                            )
                        }.build()
                        try {
                            captureSession.setRepeatingRequest(
                                request, null, cameraHandler
                            )
                        } catch (e: Exception) {
                            // Cámara cerrada al salir: nada que hacer.
                        }
                    }

                    override fun onConfigureFailed(
                        captureSession: CameraCaptureSession
                    ) {
                        runOnUiThread {
                            statusView.text =
                                "No se pudo iniciar la vista de cámara."
                        }
                    }
                },
                cameraHandler
            )
        } catch (e: Exception) {
            statusView.text = "No se pudo iniciar la cámara: ${e.message}"
        }
    }

    private fun closeCamera() {
        try {
            session?.close()
        } catch (e: Exception) {
            // ignorar al cerrar
        }
        session = null
        try {
            cameraDevice?.close()
        } catch (e: Exception) {
            // ignorar al cerrar
        }
        cameraDevice = null
        imageReader?.close()
        imageReader = null
    }

    companion object {
        const val EXTRA_QR_TEXT = "qr_text"
        private const val REQ_CAMERA = 4201
    }
}
