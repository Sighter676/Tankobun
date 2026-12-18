package com.tankobun.app.logic

import com.tankobun.core.model.SourceChapter
import org.junit.Assert.assertEquals
import org.junit.Test

class ChapterCountResolverTest {
    @Test
    fun duplicateTranslationsForTheSameChapterCountOnce() {
        val chapters = (1..200).map(::chapter) +
            (1..200).map { chapter(it).copy(url = "alternate-$it", scanlator = "another group") }
        assertEquals(200, ChapterCountResolver.countFromChapters(chapters))
    }

    @Test
    fun oneInflatedProviderDoesNotOverrideTheCatalogReference() {
        assertEquals(200, ChapterCountResolver.resolve(listOf(400), 200))
    }

    @Test
    fun twoInflatedProvidersStillNeedMoreAgreementToOverrideTheReference() {
        assertEquals(200, ChapterCountResolver.resolve(listOf(400, 402), 200))
    }

    @Test
    fun broadProviderAgreementCanOverrideOutdatedCatalogMetadata() {
        assertEquals(402, ChapterCountResolver.resolve(listOf(400, 402, 404), 200))
    }

    @Test
    fun largestCountIsNotChosenWhenProvidersDisagreeWithoutMetadata() {
        assertEquals(199, ChapterCountResolver.resolve(listOf(198, 200, 400), null))
    }

    @Test
    fun oneUncorroboratedSourceIsNotPublishedAsAnAccurateTotal() {
        assertEquals(null, ChapterCountResolver.resolve(listOf(400), null))
    }

    @Test
    fun chapterNumbersCanBeRecoveredFromLabelsAndUnnumberedExtrasAreIgnored() {
        val chapters = listOf(
            chapter(-1).copy(chapterNumberText = "Chapter 1"),
            chapter(-1).copy(url = "two", chapterNumberText = "Ch. 2.5"),
            chapter(-1).copy(url = "bonus", name = "Special extra"),
        )
        assertEquals(2, ChapterCountResolver.countFromChapters(chapters))
    }

    private fun chapter(number: Int) = SourceChapter(
        sourceId = 1L,
        mangaUrl = "series",
        url = "chapter-$number",
        name = "Chapter $number",
        chapterNumber = number.toFloat(),
        scanlator = null,
        uploadedAtEpochMillis = null,
    )
}
