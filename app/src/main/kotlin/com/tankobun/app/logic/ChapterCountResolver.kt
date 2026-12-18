package com.tankobun.app.logic

import com.tankobun.core.model.SourceChapter
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Compares independently matched source chapter lists. It never selects the largest
 * count by default: duplicate translations are collapsed and isolated high totals
 * are treated as outliers against the catalog reference and peer sources.
 */
internal object ChapterCountResolver {
    private val labelledNumber = Regex(
        """(?i)\b(?:chapter|chap\.?|ch\.?|episode|ep\.?)\s*#?\s*(-?\d+(?:[.,]\d+)?)""",
    )
    private val plainNumber = Regex("""^\s*(-?\d+(?:[.,]\d+)?)\s*$""")

    fun countFromChapters(chapters: List<SourceChapter>): Int? {
        if (chapters.isEmpty()) return null
        val uniqueNumbers = chapters.mapNotNull(::chapterNumberKey).toSet()
        return uniqueNumbers.size.takeIf { it > 0 }
    }

    fun resolve(providerCounts: Collection<Int>, metadataCount: Int?): Int? {
        var counts = providerCounts.filter { it in 1..MAX_REASONABLE_CHAPTERS }
        val metadata = metadataCount?.takeIf { it in 1..MAX_REASONABLE_CHAPTERS }
        if (counts.isEmpty()) return metadata

        if (metadata != null) {
            val highOutliers = counts.filter {
                it > metadata * HIGH_OUTLIER_RATIO && it - metadata > HIGH_OUTLIER_MIN_DELTA
            }
            // Three matching independent providers can correct stale catalog metadata.
            // One or two isolated larger lists cannot.
            if (highOutliers.isNotEmpty() && highOutliers.size < MIN_PROVIDERS_TO_OVERRIDE_LARGE_REFERENCE) {
                counts = counts - highOutliers.toSet()
                if (counts.isEmpty()) return metadata
            }
        }

        data class Point(val count: Int, val fromProvider: Boolean)
        val points = counts.map { Point(it, true) } + listOfNotNull(metadata?.let { Point(it, false) })
        if (points.size == 1) return metadata

        val clusters = points.map { center ->
            points.filter { abs(it.count - center.count) <= tolerance(center.count) }
        }
        val best = clusters.maxWithOrNull(
            compareBy<List<Point>> { it.size }
                .thenBy { cluster -> cluster.count { it.fromProvider } }
                .thenBy { cluster -> cluster.any { !it.fromProvider } }
                .thenBy { cluster -> -median(cluster.map { it.count }) },
        ) ?: return metadata ?: counts.minOrNull()

        val providerSupport = best.count { it.fromProvider }
        val includesCatalogReference = best.any { !it.fromProvider }
        // Without metadata, require agreement from at least two independent source packages.
        // A lone source can be incomplete, duplicated, or badly numbered.
        if (providerSupport < 2 && !includesCatalogReference) return metadata
        return median(best.map { it.count })
    }

    private fun chapterNumberKey(chapter: SourceChapter): Long? {
        val numeric = chapter.chapterNumber.toDouble().takeIf { it.isFinite() && it >= 0.0 }
            ?: parseNumber(chapter.chapterNumberText)
            ?: parseNumber(chapter.name)
            ?: return null
        if (!numeric.isFinite() || numeric < 0.0 || numeric > MAX_REASONABLE_CHAPTERS.toDouble()) return null
        return (numeric * NUMBER_PRECISION).roundToInt().toLong()
    }

    private fun parseNumber(value: String?): Double? {
        if (value.isNullOrBlank()) return null
        val token = labelledNumber.find(value)?.groupValues?.getOrNull(1)
            ?: plainNumber.matchEntire(value)?.groupValues?.getOrNull(1)
        return token?.replace(',', '.')?.toDoubleOrNull()
    }

    private fun tolerance(value: Int): Int =
        max(MIN_CLUSTER_DISTANCE, (value * CLUSTER_RATIO).roundToInt())

    private fun median(values: Collection<Int>): Int {
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle]
        else ((sorted[middle - 1].toLong() + sorted[middle].toLong()) / 2L).toInt()
    }

    private const val MAX_REASONABLE_CHAPTERS = 5000
    private const val MIN_CLUSTER_DISTANCE = 8
    private const val CLUSTER_RATIO = 0.18
    private const val HIGH_OUTLIER_RATIO = 1.65
    private const val HIGH_OUTLIER_MIN_DELTA = 20
    private const val MIN_PROVIDERS_TO_OVERRIDE_LARGE_REFERENCE = 3
    private const val NUMBER_PRECISION = 1000.0
}
