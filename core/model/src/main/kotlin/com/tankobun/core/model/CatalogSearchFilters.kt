package com.tankobun.core.model

data class PublicationYears(val from: Int? = null, val to: Int? = null) {
    init {
        require(from != null || to != null)
        require(from == null || from in 1679..2262)
        require(to == null || to in 1679..2262)
        require(from == null || to == null || from <= to)
    }

    fun contains(year: Int?): Boolean = year != null && (from == null || year >= from) && (to == null || year <= to)
}

data class ChapterRange(val from: Int? = null, val to: Int? = null) {
    init {
        require(from != null || to != null)
        require(from == null || from >= 0)
        require(to == null || to >= 0)
        // AniList uses strict comparisons; reserve room for the inclusive upper-bound conversion.
        require(from == null || from < Int.MAX_VALUE)
        require(to == null || to < Int.MAX_VALUE)
        require(from == null || to == null || from <= to)
    }

    fun contains(chapters: Int?): Boolean =
        chapters != null && (from == null || chapters >= from) && (to == null || chapters <= to)
}

/** Alternatives within a field; intersections between fields. Empty selections impose no restriction. */
data class CatalogSearchFilters(
    val formats: Set<String> = emptySet(),
    val statuses: Set<String> = emptySet(),
    val countries: Set<String> = emptySet(),
    val years: PublicationYears? = null,
    val chapters: ChapterRange? = null,
) {
    val isActive: Boolean get() =
        formats.isNotEmpty() || statuses.isNotEmpty() || countries.isNotEmpty() || years != null || chapters != null

    fun matches(media: AnilistMedia): Boolean =
        (formats.isEmpty() || media.format in formats) &&
            (statuses.isEmpty() || media.status in statuses) &&
            (countries.isEmpty() || media.countryOfOrigin in countries) &&
            (years == null || years.contains(media.startDateYear)) &&
            (chapters == null || chapters.contains(media.chapters))
}
