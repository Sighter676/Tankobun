package com.tankobun.app.download

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.tankobun.app.DownloadCompressionLevel
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Compresses downloaded manga images according to the user's selected quality profile.
 * Long webtoon images are resized by width (not by their huge total height), preserving
 * their complete vertical sequence while reducing pixels and JPEG data size.
 */
internal object DownloadedImageOptimizer {
    data class Result(
        val bytes: ByteArray,
        val extension: String,
    )

    fun optimize(
        bytes: ByteArray,
        originalExtension: String,
        level: DownloadCompressionLevel = DownloadCompressionLevel.BALANCED,
    ): Result {
        val fallbackExtension = originalExtension
            .lowercase(Locale.ROOT)
            .takeIf { it.matches(Regex("[a-z0-9]{1,8}")) }
            ?: "jpg"

        if (
            bytes.isEmpty() ||
            level == DownloadCompressionLevel.ORIGINAL ||
            fallbackExtension in setOf("tknovel", "svg", "gif")
        ) {
            return Result(bytes, fallbackExtension)
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return Result(bytes, fallbackExtension)
        }

        val isTallStrip = bounds.outHeight.toFloat() / bounds.outWidth.toFloat() > 2.4f
        val limitingDimension = if (isTallStrip) bounds.outWidth else maxOf(bounds.outWidth, bounds.outHeight)
        var sampleSize = 1
        while (limitingDimension / (sampleSize * 2) >= level.maxDimensionPx) {
            sampleSize *= 2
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
            // Tall strips are capped by width only, so the full vertical sequence remains intact.
            val decodedLimitingDimension = if (isTallStrip) decoded.width else maxOf(decoded.width, decoded.height)
            val scale = minOf(1f, level.maxDimensionPx.toFloat() / decodedLimitingDimension.toFloat())
            val targetWidth = (decoded.width * scale).toInt().coerceAtLeast(1)
            val targetHeight = (decoded.height * scale).toInt().coerceAtLeast(1)
            val source = if (targetWidth != decoded.width || targetHeight != decoded.height) {
                Bitmap.createScaledBitmap(decoded, targetWidth, targetHeight, true).also { resized = it }
            } else {
                decoded
            }

            // JPEG has no alpha channel. Flatten transparent manga pages on white.
            flattened = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            Canvas(flattened!!).apply {
                drawColor(Color.WHITE)
                drawBitmap(source, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            }

            val output = ByteArrayOutputStream()
            val saved = flattened!!.compress(Bitmap.CompressFormat.JPEG, level.jpegQuality, output)
            val compressed = if (saved) output.toByteArray() else ByteArray(0)

            // Never replace an image with a larger file. Any actual saving is accepted.
            if (compressed.isNotEmpty() && compressed.size < bytes.size) {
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
