package com.tankobun.app.logic

import com.tankobun.core.model.CatalogSearchFilters

/**
 * Long-pressing a tag narrows results to Korean-origin titles, where AniList
 * lists many webtoons in the general MANGA catalogue.
 */
internal fun browseTagSearchFilters(webtoonFocus: Boolean): CatalogSearchFilters =
    if (webtoonFocus) CatalogSearchFilters(countries = setOf("KR")) else CatalogSearchFilters()
