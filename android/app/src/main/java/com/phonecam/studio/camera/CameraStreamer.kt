package com.phonecam.studio.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class CameraStreamer(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val previewView: PreviewView,
    private val onJpegFrame: (bytes: ByteArray, width: Int, height: Int, rotationDeg: Int, rear: Boolean) -> Unit,
) {
    private val analyzerExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    private var activeCamera: Camera? = null

    @Volatile var jpegQuality: Int = 80
    @Volatile var targetFps: Int = 30
    @Volatile var isRearCamera: Boolean = true
    @Volatile var targetResolution: Size = Size(1280, 720)
    @Volatile var streamingEnabled: Boolean = false

    private var lastFrameEmitNs: Long = 0L
    private val started = AtomicBoolean(false)

    fun start(onReady: (() -> Unit)? = null) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            cameraProvider = future.get()
            bindUseCases()
            started.set(true)
            onReady?.invoke()
        }, ContextCompat.getMainExecutor(context))
    }

    fun flipCamera() {
        isRearCamera = !isRearCamera
        bindUseCases()
    }

    fun setFacing(rear: Boolean) {
        if (isRearCamera != rear) {
            isRearCamera = rear
            bindUseCases()
        }
    }

    fun setPreset(resolution: String) {
        val next = when (resolution) {
            "480p" -> Size(854, 480)
            "1080p" -> Size(1920, 1080)
            "4k" -> Size(3840, 2160)
            else -> Size(1280, 720)
        }
        if (next != targetResolution) {
            targetResolution = next
            bindUseCases()
        }
    }

    fun setTorch(enabled: Boolean) {
        val cam = activeCamera ?: return
        if (cam.cameraInfo.hasFlashUnit()) {
            cam.cameraControl.enableTorch(enabled)
        }
    }

    fun setZoom(zoomRatio: Float) {
        val cam = activeCamera ?: return
        val state = cam.cameraInfo.zoomState.value
        val minZ = state?.minZoomRatio ?: 1f
        val maxZ = state?.maxZoomRatio ?: 5f
        cam.cameraControl.setZoomRatio(zoomRatio.coerceIn(minZ, maxZ))
    }

    fun setExposureEv(ev: Float) {
        val cam = activeCamera ?: return
        val expState = cam.cameraInfo.exposureState
        if (!expState.isExposureCompensationSupported) return
        val step = expState.exposureCompensationStep.toFloat()
        if (step <= 0f) return
        val range = expState.exposureCompensationRange
        val idx = (ev / step).toInt().coerceIn(range.lower, range.upper)
        cam.cameraControl.setExposureCompensationIndex(idx)
    }

    fun triggerFocus(normX: Float, normY: Float) {
        val cam = activeCamera ?: return
        val factory = SurfaceOrientedMeteringPointFactory(1f, 1f)
        val point = factory.createPoint(normX.coerceIn(0f, 1f), normY.coerceIn(0f, 1f))
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        cam.cameraControl.startFocusAndMetering(action)
    }

    @Suppress("DEPRECATION")
    private fun bindUseCases() {
        val provider = cameraProvider ?: return
        val selector = if (isRearCamera) {
            CameraSelector.DEFAULT_BACK_CAMERA
        } else {
            CameraSelector.DEFAULT_FRONT_CAMERA
        }

        val preview = Preview.Builder()
            .build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }

        val analysis = ImageAnalysis.Builder()
            .setTargetResolution(targetResolution)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()

        analysis.setAnalyzer(analyzerExecutor) { image ->
            try {
                if (!streamingEnabled) return@setAnalyzer
                val minIntervalNs = 1_000_000_000L / targetFps.coerceIn(5, 60)
                val now = System.nanoTime()
                if (now - lastFrameEmitNs < minIntervalNs) return@setAnalyzer
                lastFrameEmitNs = now

                val nv21 = yuv420ToNv21(image)
                val yuv = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
                val out = ByteArrayOutputStream(64 * 1024)
                yuv.compressToJpeg(Rect(0, 0, image.width, image.height), jpegQuality.coerceIn(35, 95), out)
                onJpegFrame(
                    out.toByteArray(),
                    image.width,
                    image.height,
                    image.imageInfo.rotationDegrees,
                    isRearCamera,
                )
            } finally {
                image.close()
            }
        }

        provider.unbindAll()
        activeCamera = provider.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
    }

    private fun yuv420ToNv21(image: ImageProxy): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val uvSize = width * height / 2
        val nv21 = ByteArray(ySize + uvSize)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer
        val yRowStride = yPlane.rowStride
        var dst = 0
        for (row in 0 until height) {
            val offset = row * yRowStride
            if (offset < yBuffer.limit()) {
                yBuffer.position(offset)
                val toCopy = minOf(width, yBuffer.remaining())
                yBuffer.get(nv21, dst, toCopy)
            }
            dst += width
        }

        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride

        val halfH = height / 2
        val halfW = width / 2
        for (row in 0 until halfH) {
            for (col in 0 until halfW) {
                val vIdx = row * vRowStride + col * vPixelStride
                val uIdx = row * uRowStride + col * uPixelStride
                nv21[dst++] = vBuffer.get(vIdx)
                nv21[dst++] = uBuffer.get(uIdx)
            }
        }
        return nv21
    }

    fun release() {
        streamingEnabled = false
        cameraProvider?.unbindAll()
        analyzerExecutor.shutdownNow()
    }
}
