package com.tankobun.app.logic

import com.tankobun.core.model.SourceChapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiSourceDownloadLogicTest {
    private fun chapter(sourceId: Long, number: Float, url: String = "chapter-$number", volume: String? = null) =
        SourceChapter(
            sourceId = sourceId,
            mangaUrl = "manga-$sourceId",
            url = url,
            name = "Chapter $number",
            chapterNumber = number,
            scanlator = null,
            uploadedAtEpochMillis = null,
            volume = volume,
        )

    @Test
    fun unionsUnevenChapterRangesAndAssignsEveryChapterOnce() {
        val plan = planMultiSourceDownloads(
            listOf(
                MultiSourceChapterPool("A", "Source A", 0.99, listOf(chapter(1, 1f), chapter(1, 2f), chapter(1, 3f))),
                MultiSourceChapterPool("B", "Source B", 0.95, listOf(chapter(2, 1f), chapter(2, 2f))),
                MultiSourceChapterPool("C", "Source C", 0.90, listOf(chapter(3, 2f), chapter(3, 3f), chapter(3, 4f))),
            ),
        )

        assertEquals(4, plan.chapterCount)
        assertEquals(4, plan.assignments.size)
        assertEquals(setOf(1f, 2f, 3f, 4f), plan.assignments.map { it.chapter.chapterNumber }.toSet())
        assertEquals(1, plan.assignments.count { it.chapter.chapterNumber == 1f })
        assertEquals(1, plan.assignments.count { it.chapter.chapterNumber == 2f })
        assertEquals(1, plan.assignments.count { it.chapter.chapterNumber == 3f })
        assertEquals("Source C", plan.assignments.single { it.chapter.chapterNumber == 4f }.sourceName)
    }

    @Test
    fun sharedChaptersAreSpreadAcrossAvailableSources() {
        val plan = planMultiSourceDownloads(
            listOf(
                MultiSourceChapterPool("A", "Source A", 1.0, (1..6).map { chapter(1, it.toFloat()) }),
                MultiSourceChapterPool("B", "Source B", 0.9, (1..6).map { chapter(2, it.toFloat()) }),
                MultiSourceChapterPool("C", "Source C", 0.8, (1..6).map { chapter(3, it.toFloat()) }),
            ),
        )

        assertEquals(6, plan.assignments.size)
        assertEquals(setOf(2), plan.sourceCounts.values.toSet())
        assertEquals(6, plan.sourceCounts.values.sum())
    }

    @Test
    fun chapterNumberTextPreservesFractionalPrecision() {
        val plan = planMultiSourceDownloads(
            listOf(
                MultiSourceChapterPool(
                    "A", "Source A", 1.0,
                    listOf(chapter(1, 12f).copy(name = "Chapter 12.1", chapterNumberText = "12.1"), chapter(1, 12f).copy(url = "12.2", name = "Chapter 12.2", chapterNumberText = "12.2")),
                ),
                MultiSourceChapterPool(
                    "B", "Source B", 0.9,
                    listOf(chapter(2, 12f).copy(name = "Chapter 12.1", chapterNumberText = "12.1"), chapter(2, 12f).copy(url = "12.2", name = "Chapter 12.2", chapterNumberText = "12.2")),
                ),
            ),
        )

        assertEquals(2, plan.chapterCount)
        assertEquals(2, plan.assignments.size)
    }

    @Test
    fun volumesRemainDistinctAndSpecialChaptersAreOnlyMergedByTitle() {
        val one = chapter(1, 1f, "one", "1")
        val two = chapter(2, 1f, "two", "2")
        val extraA = chapter(1, 0f, "extra-a").copy(name = "Extra story")
        val extraB = chapter(2, 0f, "extra-b").copy(name = "Extra story")
        val plan = planMultiSourceDownloads(
            listOf(
                MultiSourceChapterPool("A", "A", 1.0, listOf(one, two, extraA)),
                MultiSourceChapterPool("B", "B", 1.0, listOf(chapter(3, 1f, "one", "1"), chapter(3, 1f, "two", "2"), extraB)),
            ),
        )

        assertEquals(3, plan.chapterCount)
        assertEquals(3, plan.assignments.size)
        assertTrue(plan.assignments.any { it.chapter.url == "one" })
        assertTrue(plan.assignments.any { it.chapter.url == "two" })
    }

    @Test
    fun zeroNumberMetadataDoesNotCollapseUnnumberedChaptersTogether() {
        val a1 = chapter(1, 0f, "a1").copy(name = "Unknown special A", chapterNumberText = "0")
        val a2 = chapter(1, 0f, "a2").copy(name = "Unknown special B", chapterNumberText = "0")
        val b1 = chapter(2, 0f, "b1").copy(name = "Unknown special A", chapterNumberText = "0")
        val b2 = chapter(2, 0f, "b2").copy(name = "Unknown special B", chapterNumberText = "0")
        val plan = planMultiSourceDownloads(
            listOf(
                MultiSourceChapterPool("A", "A", 1.0, listOf(a1, a2)),
                MultiSourceChapterPool("B", "B", 1.0, listOf(b1, b2)),
            ),
        )
        assertEquals(2, plan.chapterCount)
        assertEquals(2, plan.assignments.size)
    }

    @Test
    fun contradictoryMetadataIsNotMatchedToAnotherProvidersNumber() {
        val a = chapter(1, 12f).copy(name = "Chapter 12.1", chapterNumberText = "12")
        val b = chapter(2, 12f).copy(name = "Chapter 12.2", chapterNumberText = "12")
        val plan = planMultiSourceDownloads(
            listOf(
                MultiSourceChapterPool("A", "A", 1.0, listOf(a)),
                MultiSourceChapterPool("B", "B", 1.0, listOf(b)),
            ),
        )
        assertEquals(2, plan.chapterCount)
        assertEquals(2, plan.assignments.size)
    }
}
