package com.example.szelfiboxapp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.LifecycleOwner
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import androidx.core.graphics.createBitmap

class CameraEngine(
    private val context: Context,
    private val owner: LifecycleOwner,
    private val server: CameraServer,
    private val onPreviewStats: (fps: Double, kbPerFrame: Int) -> Unit,
    private val onStill: (String) -> Unit,
) {
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val analyzer = PreviewAnalyzer()
    private val capturing = AtomicBoolean(false)

    private var provider: ProcessCameraProvider? = null
    @Volatile private var imageCapture: ImageCapture? = null

    fun helloJson(): String = JSONObject()
        .put("proto", Proto.VERSION)
        .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
        .put("preview", JSONObject()
            .put("codec", "jpeg")
            .put("width", Config.PREVIEW_W)
            .put("height", Config.PREVIEW_H)
            .put("fps", Config.PREVIEW_FPS))
        .put("still", JSONObject().put("codec", "jpeg").put("aspect", "3:2"))
        .toString()

    fun start() {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            provider = future.get()
            bind()
        }, ContextCompat.getMainExecutor(context))
    }

    fun shutdown() {
        analysisExecutor.shutdown()
        ioExecutor.shutdown()
    }

    private fun selector(strategy: ResolutionStrategy) = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
        .setResolutionStrategy(strategy)
        .build()

    private fun bind() {
        val provider = provider ?: return
        val rotation = Config.TARGET_ROTATION

        val modest = selector(
            ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
        )

        // ~1280x960 gives a clean downscale to 720x480 after the 3:2 crop.
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(modest)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setTargetRotation(rotation)
            .build()
            .also { it.setAnalyzer(analysisExecutor, analyzer) }

        val stillStrategy = Config.STILL_TARGET?.let {
            ResolutionStrategy(it, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
        } ?: ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY

        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(selector(stillStrategy))
            .setTargetRotation(rotation)
            .build()
        imageCapture = capture

        // One ViewPort shared by all use cases: this is what makes preview and still
        // show the same region. 3:2 is expressed in the (landscape) display orientation.
        val viewPort = ViewPort.Builder(Rational(3, 2), rotation)
            .setScaleType(ViewPort.FILL_CENTER)
            .build()

        val group = UseCaseGroup.Builder()
            .setViewPort(viewPort)
            .addUseCase(analysis)
            .addUseCase(capture)
            .build()

        provider.unbindAll()
        val camera = provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, group)
        camera.cameraControl.setZoomRatio(1f)
    }

    // ---------------------------------------------------------------- still capture

    private class StillJob(val jpeg: ByteArray, val rotation: Int, val crop: Rect)

    /** Callable from any thread. requestId 0 = triggered from the phone's own button. */
    fun takePhoto(requestId: Int) {
        val capture = imageCapture
        if (capture == null) { fail(requestId, IllegalStateException("camera not ready")); return }
        if (!capturing.compareAndSet(false, true)) {
            fail(requestId, IllegalStateException("capture already in progress")); return
        }

        ContextCompat.getMainExecutor(context).execute {
            capture.takePicture(ioExecutor, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val job = try {
                        check(image.format == ImageFormat.JPEG) { "unexpected format ${image.format}" }
                        val buf = image.planes[0].buffer
                        StillJob(
                            ByteArray(buf.remaining()).also { buf.get(it) },
                            image.imageInfo.rotationDegrees,
                            Rect(image.cropRect),
                        )
                    } catch (t: Throwable) {
                        fail(requestId, t); capturing.set(false); return
                    } finally {
                        image.close()
                    }
                    try { finishStill(requestId, job) }
                    catch (t: Throwable) { fail(requestId, t) }
                    finally { capturing.set(false) }
                }

                override fun onError(exception: ImageCaptureException) {
                    fail(requestId, exception); capturing.set(false)
                }
            })
        }
    }

    private fun finishStill(requestId: Int, job: StillJob) {
        val t0 = SystemClock.elapsedRealtime()
        val file = newStillFile()
        val size = StillProcessor.process(job.jpeg, job.crop, job.rotation, file, Config.STILL_JPEG_QUALITY)
        val bytes = file.readBytes()
        server.sendPhoto(requestId, size.width, size.height, bytes)
        val where = if (Config.SAVE_COPY_ON_PHONE) file.absolutePath else { file.delete(); "(copy not kept)" }
        onStill("still #$requestId: ${size.width}x${size.height} 3:2 OK, ${bytes.size / 1024} KB, " +
                "${SystemClock.elapsedRealtime() - t0} ms\n$where")
    }

    private fun newStillFile(): File {
        val dir = if (Config.SAVE_COPY_ON_PHONE) {
            context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir
        } else {
            context.cacheDir
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        return File(dir, "IMG_$stamp.jpg")
    }

    private fun fail(requestId: Int, t: Throwable) {
        Log.e(TAG, "capture $requestId failed", t)
        server.sendError(requestId, t.message ?: t.javaClass.simpleName)
        onStill("still #$requestId FAILED: ${t.message}")
    }

    // ---------------------------------------------------------------- preview stream

    private inner class PreviewAnalyzer : ImageAnalysis.Analyzer {
        private var srcBitmap: Bitmap? = null
        private val dst = createBitmap(Config.PREVIEW_W, Config.PREVIEW_H)
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val jpegOut = ByteArrayOutputStream(64 * 1024)

        private var seq = 0
        private var nextDueNs = 0L

        private var statStartMs = 0L
        private var statFrames = 0
        private var statBytes = 0L

        /**
         * Accumulator pacing. A naive "skip if < 41 ms since the last frame" turns a 30 fps camera
         * into 15 fps; this keeps the long-run average at PREVIEW_FPS.
         */
        private fun accept(tsNs: Long): Boolean {
            val interval = 1_000_000_000L / Config.PREVIEW_FPS
            if (nextDueNs == 0L || tsNs - nextDueNs > 2 * interval) nextDueNs = tsNs
            if (tsNs + interval / 2 < nextDueNs) return false
            nextDueNs += interval
            return true
        }

        override fun analyze(image: ImageProxy) {
            image.use { image ->
                if (!server.hasClient) { statStartMs = 0; return } // nobody listening: no encoding work
                if (!accept(image.imageInfo.timestamp)) return

                val plane = image.planes[0]
                val stridePx = plane.rowStride / 4
                var src = srcBitmap
                if (src == null || src.width != stridePx || src.height != image.height) {
                    src?.recycle()
                    src = createBitmap(stridePx, image.height)
                    srcBitmap = src
                }
                plane.buffer.rewind()
                src.copyPixelsFromBuffer(plane.buffer)

                val rot = image.imageInfo.rotationDegrees
                val rect = FrameGeometry.exact32Source(image.cropRect, image.width, image.height, rot)
                FrameGeometry.renderPreview(src, rect, rot, dst, paint)

                jpegOut.reset()
                dst.compress(Bitmap.CompressFormat.JPEG, Config.PREVIEW_JPEG_QUALITY, jpegOut)
                val bytes = jpegOut.toByteArray()
                server.sendPreview(bytes, seq++)

                val now = SystemClock.elapsedRealtime()
                if (statStartMs == 0L) { statStartMs = now; statFrames = 0; statBytes = 0 }
                statFrames++
                statBytes += bytes.size
                if (now - statStartMs >= 1000) {
                    onPreviewStats(statFrames * 1000.0 / (now - statStartMs), (statBytes / statFrames / 1024).toInt())
                    statStartMs = now; statFrames = 0; statBytes = 0
                }
            }
        }
    }

    private companion object { const val TAG = "CameraEngine" }
}