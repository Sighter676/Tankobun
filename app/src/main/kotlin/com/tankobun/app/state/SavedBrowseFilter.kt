package com.tankobun.app.state

import com.tankobun.core.model.CatalogSearchFilters

/**
 * A named, local preset for the AniList browse screen.
 * Filter values are stored as stable AniList names/keys, not translated labels.
 */
data class SavedBrowseFilter(
    val id: String,
    val name: String,
    val searchQuery: String = "",
    val genres: Set<String> = emptySet(),
    val tags: Set<String> = emptySet(),
    val excludedTags: Set<String> = emptySet(),
    val selection: CatalogSearchFilters = CatalogSearchFilters(),
    val staffName: String? = null,
    val sort: String = "SEARCH_MATCH",
)
