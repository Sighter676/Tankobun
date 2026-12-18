package com.tankobun.app.backup

import com.tankobun.app.TankobunArtDirection
import com.tankobun.app.TankobunPaletteId
import com.tankobun.app.TankobunThemePreference
import com.tankobun.app.toLegacyThemeMode
import com.tankobun.app.state.SavedBrowseFilter
import com.tankobun.core.model.CatalogSearchFilters
import com.tankobun.core.model.ChapterRange
import com.tankobun.core.model.PublicationYears
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupSettingsJsonTest {
    @Test
    fun savedBrowseFiltersBackupKeepsTagAndNoTagAndAllMetadataBounds() {
        val filter = SavedBrowseFilter(
            id = "saved-filter-1",
            name = "Fantasy 100+ no romance",
            searchQuery = "dragon",
            genres = setOf("Fantasy"),
            tags = setOf("Magic"),
            excludedTags = setOf("Romance"),
            selection = CatalogSearchFilters(
                formats = setOf("MANGA", "ONE_SHOT"),
                statuses = setOf("FINISHED"),
                countries = setOf("JP"),
                years = PublicationYears(from = 2010, to = 2026),
                chapters = ChapterRange(from = 100, to = 300),
            ),
            staffName = "Author Name",
            sort = "POPULARITY_DESC",
        )

        val array = savedBrowseFiltersBackupJson(listOf(filter))
        assertEquals(1, array.length())
        val saved = array.getJSONObject(0)
        assertEquals("saved-filter-1", saved.getString("id"))
        assertEquals("Fantasy 100+ no romance", saved.getString("name"))
        assertEquals("dragon", saved.getString("searchQuery"))
        assertEquals("Fantasy", saved.getJSONArray("genres").getString(0))
        assertEquals("Magic", saved.getJSONArray("tags").getString(0))
        assertEquals("Romance", saved.getJSONArray("excludedTags").getString(0))
        assertEquals("MANGA", saved.getJSONArray("formats").getString(0))
        assertEquals("FINISHED", saved.getJSONArray("statuses").getString(0))
        assertEquals("JP", saved.getJSONArray("countries").getString(0))
        assertEquals(2010, saved.getInt("yearFrom"))
        assertEquals(2026, saved.getInt("yearTo"))
        assertEquals(100, saved.getInt("chapterFrom"))
        assertEquals(300, saved.getInt("chapterTo"))
        assertEquals("Author Name", saved.getString("staffName"))
        assertEquals("POPULARITY_DESC", saved.getString("sort"))
    }

    @Test
    fun savedBrowseFiltersBackupKeepsOnlyMostRecentThirtyFilters() {
        val filters = (1..35).map { index ->
            SavedBrowseFilter(id = "id-$index", name = "Filter $index")
        }

        val saved = savedBrowseFiltersBackupJson(filters)

        assertEquals(30, saved.length())
        assertEquals("id-6", saved.getJSONObject(0).getString("id"))
        assertEquals("id-35", saved.getJSONObject(29).getString("id"))
    }

    @Test
    fun themeBackupKeepsAutomaticModePaletteAndArtDirection() {
        val preference = TankobunThemePreference(
            automatic = false,
            direction = TankobunArtDirection.MOCHI_POP,
            palette = TankobunPaletteId.ACID_AURORA,
        )

        val saved = JSONObject().putThemePreferenceBackup(preference)

        assertFalse(saved.getBoolean("themeAutomatic"))
        assertEquals("MOCHI_POP", saved.getString("themeArtDirection"))
        assertEquals("ACID_AURORA", saved.getString("themePalette"))
        assertEquals(preference.toLegacyThemeMode().name, saved.getString("themeMode"))
    }

    @Test
    fun automaticThemePreferenceIsPreserved() {
        val preference = TankobunThemePreference(automatic = true)
        val saved = JSONObject().putThemePreferenceBackup(preference)

        assertTrue(saved.getBoolean("themeAutomatic"))
        assertEquals("ORIGINAL", saved.getString("themeArtDirection"))
        assertEquals("CHARCOAL_GOLD", saved.getString("themePalette"))
    }
}
