package com.example.szelfiboxapp

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.util.Log
import android.util.Size
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

object FrameGeometry {

    fun normalize(rotationDegrees: Int) = ((rotationDegrees % 360) + 360) % 360

    /**
     * The single source of truth for "what part of the sensor image is the picture".
     * Used by BOTH the preview frames and the stills, so they always show the same region.
     *
     * Takes the region CameraX's ViewPort asked for ([crop], in buffer coordinates) and returns the
     * largest centered sub-rectangle that is EXACTLY 3:2 after rotating upright (3k x 2k pixels).
     * It differs from [crop] by at most a couple of pixels.
     */
    fun exact32Source(crop: Rect, bufW: Int, bufH: Int, rotationDegrees: Int): Rect {
        val c = Rect(crop)
        if (!c.intersect(0, 0, bufW, bufH) || c.isEmpty) c.set(0, 0, bufW, bufH)

        val swap = normalize(rotationDegrees) % 180 != 0
        val dispW = if (swap) c.height() else c.width()
        val dispH = if (swap) c.width() else c.height()
        val k = minOf(dispW / 3, dispH / 2)
        check(k > 0) { "image too small: ${c.width()}x${c.height()}" }

        val outW = 3 * k
        val outH = 2 * k
        val bw = if (swap) outH else outW
        val bh = if (swap) outW else outH
        val left = c.left + (c.width() - bw) / 2
        val top = c.top + (c.height() - bh) / 2
        return Rect(left, top, left + bw, top + bh)
    }

    /** Crops [s] out of [src], rotates upright and scales to fill [dst] exactly (no rounding drift). */
    fun renderPreview(src: Bitmap, s: Rect, rotationDegrees: Int, dst: Bitmap, paint: Paint) {
        val swap = normalize(rotationDegrees) % 180 != 0
        val dispW = if (swap) s.height() else s.width()
        val dispH = if (swap) s.width() else s.height()
        val m = Matrix()
        m.postTranslate(-s.exactCenterX(), -s.exactCenterY())
        m.postRotate(normalize(rotationDegrees).toFloat())
        m.postScale(dst.width.toFloat() / dispW, dst.height.toFloat() / dispH)
        m.postTranslate(dst.width / 2f, dst.height / 2f)
        Canvas(dst).drawBitmap(src, m, paint)
    }
}

object StillProcessor {
    private const val TAG = "Still"

    /**
     * Turns the camera's JPEG into the final exact-3:2, upright, EXIF-orientation-free JPEG at
     * [outFile], then re-opens the file and verifies the size. Returns the final pixel size.
     */
    fun process(jpeg: ByteArray, crop: Rect, rotationDegrees: Int, outFile: File, quality: Int): Size {
        val rot = FrameGeometry.normalize(rotationDegrees)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        val bw = bounds.outWidth
        val bh = bounds.outHeight
        check(bw > 0 && bh > 0) { "camera JPEG is not decodable" }

        // CameraX versions differ on whether in-memory JPEGs are already cropped to the ViewPort.
        // If the decoded image is already ~3:2 (a 4:3 sensor frame never is), don't apply cropRect again.
        val swap = rot % 180 != 0
        val dispW = if (swap) bh else bw
        val dispH = if (swap) bw else bh
        val alreadyCropped = abs(dispW.toDouble() / dispH - 1.5) < 0.01
        val effectiveCrop = if (alreadyCropped) Rect(0, 0, bw, bh) else crop

        val srcRect = FrameGeometry.exact32Source(effectiveCrop, bw, bh, rot)

        @Suppress("DEPRECATION")
        val decoder = BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.size, false)!!
        val region = try {
            decoder.decodeRegion(srcRect, BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            })
        } finally {
            decoder.recycle()
        }

        val upright = if (rot == 0) region else {
            Bitmap.createBitmap(region, 0, 0, region.width, region.height,
                Matrix().apply { postRotate(rot.toFloat()) }, true).also { region.recycle() }
        }
        check(upright.width * 2 == upright.height * 3) {
            "internal error: ${upright.width}x${upright.height} is not 3:2"
        }

        FileOutputStream(outFile).use { upright.compress(Bitmap.CompressFormat.JPEG, quality, it) }
        upright.recycle()

        copyExif(jpeg, outFile)

        // Final guarantee: check the actual file on disk.
        val check = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(outFile.absolutePath, check)
        check(check.outWidth > check.outHeight && check.outWidth * 2 == check.outHeight * 3) {
            "saved file is ${check.outWidth}x${check.outHeight}, not 3:2 landscape"
        }
        return Size(check.outWidth, check.outHeight)
    }

    private fun copyExif(srcJpeg: ByteArray, file: File) {
        try {
            val src = ExifInterface(ByteArrayInputStream(srcJpeg))
            val dst = ExifInterface(file.absolutePath)
            listOf(
                ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL,
                ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL,
                ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER,
                ExifInterface.TAG_FOCAL_LENGTH,
            ).forEach { tag -> src.getAttribute(tag)?.let { dst.setAttribute(tag, it) } }
            dst.setAttribute(ExifInterface.TAG_SOFTWARE, "Cambridge")
            // Pixels are already upright, so orientation must be "normal".
            dst.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            dst.saveAttributes()
        } catch (t: Throwable) {
            Log.w(TAG, "EXIF copy failed (photo is still fine)", t)
        }
    }
}