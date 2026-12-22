package com.tankobun.app.logic

import com.tankobun.core.model.ChapterGroupPreference
import com.tankobun.core.model.SourceChapter
import java.math.BigDecimal
import java.text.Normalizer
import java.util.Locale

internal data class MultiSourceChapterPool(
    val sourceKey: String,
    val sourceName: String,
    val matchScore: Double,
    val chapters: List<SourceChapter>,
)

internal data class MultiSourceChapterAssignment(
    val chapter: SourceChapter,
    val sourceKey: String,
    val sourceName: String,
)

internal data class MultiSourceDownloadPlan(
    val assignments: List<MultiSourceChapterAssignment>,
    val chapterCount: Int,
    val sourceCounts: Map<String, Int>,
    val sourceNames: Map<String, String>,
)

/**
 * Builds the union of chapters available from the selected sources, then assigns each
 * chapter to exactly one source. Numeric chapter identity is shared across sources;
 * unknown/special names are only merged when their normalized titles match exactly.
 *
 * A source with a missing chapter is simply absent from that chapter's candidate list,
 * so other providers can still supply it.
 */
internal fun planMultiSourceDownloads(pools: List<MultiSourceChapterPool>): MultiSourceDownloadPlan {
    data class Candidate(val pool: MultiSourceChapterPool, val chapter: SourceChapter)

    val uniquePools = pools.distinctBy { it.sourceKey }
    val groups = linkedMapOf<String, MutableList<Candidate>>()

    uniquePools.forEach { pool ->
        // Resolve alternate scanlator editions within each provider before comparing
        // chapter lists between providers.
        val selectedChapters = selectChapterGroups(
            pool.chapters,
            ChapterGroupPreference(oneVersionPerChapter = true),
        ).chapters

        selectedChapters.forEach { chapter ->
            val identity = chapter.multiSourceIdentity()
                ?: "provider-only:${pool.sourceKey}:${chapter.url}"
            val candidates = groups.getOrPut(identity) { mutableListOf() }
            if (candidates.none { it.pool.sourceKey == pool.sourceKey }) {
                candidates += Candidate(pool, chapter)
            }
        }
    }

    val sourceCounts = uniquePools.associate { it.sourceKey to 0 }.toMutableMap()
    val sourceNames = uniquePools.associate { it.sourceKey to it.sourceName }
    val assignments = mutableListOf<MultiSourceChapterAssignment>()

    val orderedGroups = groups.entries.sortedWith(
        compareBy<Map.Entry<String, MutableList<Candidate>>>(
            { entry -> entry.value.minOfOrNull { it.chapter.multiSourceSortNumber() ?: Double.POSITIVE_INFINITY } ?: Double.POSITIVE_INFINITY },
            { entry -> entry.key },
        ),
    )

    orderedGroups.forEach { (_, candidates) ->
        val selected = candidates.minWithOrNull(
            compareBy<Candidate> { sourceCounts[it.pool.sourceKey] ?: 0 }
                .thenByDescending { it.pool.matchScore }
                .thenBy { it.pool.sourceKey },
        ) ?: return@forEach

        assignments += MultiSourceChapterAssignment(
            chapter = selected.chapter,
            sourceKey = selected.pool.sourceKey,
            sourceName = selected.pool.sourceName,
        )
        sourceCounts[selected.pool.sourceKey] = (sourceCounts[selected.pool.sourceKey] ?: 0) + 1
    }

    return MultiSourceDownloadPlan(
        assignments = assignments,
        chapterCount = groups.size,
        sourceCounts = sourceCounts.filterValues { it > 0 },
        sourceNames = sourceNames,
    )
}

private fun SourceChapter.multiSourceIdentity(): String? {
    val titleNumber = namedChapterNumber.find(name)?.groupValues?.getOrNull(1)?.let(::canonicalChapterNumber)
    val metadataNumber = chapterNumberText
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let(::canonicalChapterNumber)
        ?: chapterNumber.takeIf { it.isFinite() && it > 0f }
            ?.toString()
            ?.let(::canonicalChapterNumber)

    // When a source's numeric metadata contradicts its own title, do not silently map it
    // to another provider's chapter. Keep it unique to this source instead.
    if (metadataNumber != null && titleNumber != null && metadataNumber != titleNumber) {
        return null
    }

    val number = metadataNumber ?: titleNumber
    val volumeKey = chapterVolumeKey()
    if (number != null && !specialChapter.containsMatchIn(name)) {
        return "number:$volumeKey:$number"
    }

    val normalizedTitle = Normalizer.normalize(name, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .replace(nonAlphaNumeric, " ")
        .trim()
        .replace(whitespace, " ")
    if (normalizedTitle.isBlank()) return null
    return "title:$volumeKey:$normalizedTitle"
}

private fun SourceChapter.multiSourceSortNumber(): Double? {
    val raw = chapterNumberText?.trim()?.takeIf { it.isNotEmpty() }
    val fromMetadata = raw?.let(::numericPart)?.toDoubleOrNull()
        ?: chapterNumber.takeIf { it.isFinite() && it > 0f }?.toDouble()
    return fromMetadata ?: namedChapterNumber.find(name)?.groupValues?.getOrNull(1)?.let(::numericPart)?.toDoubleOrNull()
}

private fun canonicalChapterNumber(value: String): String? {
    val cleaned = value.trim().lowercase(Locale.ROOT)
    val match = chapterNumberPattern.matchEntire(cleaned) ?: return null
    val parsed = match.groupValues[1].toBigDecimalOrNull() ?: return null
    if (parsed.signum() <= 0) return null
    val numeric = parsed.stripTrailingZeros().toPlainString()
    return numeric + match.groupValues[2]
}

private fun numericPart(value: String): String? =
    chapterNumberPattern.matchEntire(value.trim().lowercase(Locale.ROOT))?.groupValues?.get(1)

private val chapterNumberPattern = Regex("^([0-9]+(?:\\.[0-9]+)*)([a-z]?)$")
private val namedChapterNumber = Regex(
    "(?i)\\b(?:chapter|chap|ch|cap[ií]tulo|cap)[.\\s#-]*([0-9]+(?:\\.[0-9]+)*(?:[a-z])?)",
)
private val specialChapter = Regex(
    "(?i)(?:\\b(?:extra|special|especial|omake|bonus|prologue|epilogue|oneshot|part|parte|pt)\\b|side\\s+story|one[ -]shot|番外|前編|後編|卷)",
)
private val nonAlphaNumeric = Regex("[^\\p{L}\\p{N}]+")
private val whitespace = Regex("\\s+")
