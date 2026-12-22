package com.tankobun.app.download

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Keeps a readable offline image while reducing unnecessarily large source files.
 * Very tall webtoon strips keep their native dimensions; PDF export slices those strips
 * into page-sized segments rather than shrinking the whole strip until its text is tiny.
 */
internal object DownloadedImageOptimizer {
    data class Result(
        val bytes: ByteArray,
        val extension: String,
    )

    private const val MAX_EDGE = 2400
    private const val JPEG_QUALITY = 83
    private const val MINIMUM_SAVING_RATIO = 0.97

    fun optimize(bytes: ByteArray, originalExtension: String): Result {
        val fallbackExtension = originalExtension
            .lowercase(Locale.ROOT)
            .takeIf { it.matches(Regex("[a-z0-9]{1,8}")) }
            ?: "jpg"

        if (bytes.isEmpty() || fallbackExtension == "tknovel" || fallbackExtension == "svg") {
            return Result(bytes, fallbackExtension)
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return Result(bytes, fallbackExtension)
        }

        // Keep tall webtoon strips intact here. They are split into readable slices in PDFs.
        val isTallStrip = bounds.outHeight.toFloat() / bounds.outWidth.toFloat() > 2.4f
        var sampleSize = 1
        if (!isTallStrip) {
            val largestEdge = maxOf(bounds.outWidth, bounds.outHeight)
            while (largestEdge / (sampleSize * 2) >= MAX_EDGE) sampleSize *= 2
        }

        val decoded = try {
            BitmapFactory.decodeByteArray(
                bytes,
                0,
                bytes.size,
                BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                },
            )
        } catch (_: OutOfMemoryError) {
            null
        } ?: return Result(bytes, fallbackExtension)

        var resized: Bitmap? = null
        var flattened: Bitmap? = null
        return try {
            val scale = if (isTallStrip) 1f else minOf(
                1f,
                MAX_EDGE.toFloat() / maxOf(decoded.width, decoded.height).toFloat(),
            )
            val targetWidth = (decoded.width * scale).toInt().coerceAtLeast(1)
            val targetHeight = (decoded.height * scale).toInt().coerceAtLeast(1)
            val source = if (targetWidth != decoded.width || targetHeight != decoded.height) {
                Bitmap.createScaledBitmap(decoded, targetWidth, targetHeight, true).also { resized = it }
            } else {
                decoded
            }

            // JPEG has no alpha channel. Flatten transparent source pages on white.
            flattened = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            Canvas(flattened!!).apply {
                drawColor(Color.WHITE)
                drawBitmap(source, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            }

            val output = ByteArrayOutputStream()
            val saved = flattened!!.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
            val compressed = if (saved) output.toByteArray() else ByteArray(0)
            if (compressed.isNotEmpty() && compressed.size < bytes.size * MINIMUM_SAVING_RATIO) {
                Result(compressed, "jpg")
            } else {
                Result(bytes, fallbackExtension)
            }
        } catch (_: OutOfMemoryError) {
            Result(bytes, fallbackExtension)
        } finally {
            flattened?.recycle()
            resized?.recycle()
            decoded.recycle()
        }
    }
}
