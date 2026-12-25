package io.grimoire.app.ui.component

import io.grimoire.app.data.local.entity.CategoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CategoryNameTest {
    private val builtIn = CategoryEntity(id = 1, name = "Default", isDefault = true)

    @Test fun `the built-in category is shown in the user's language until it is named`() {
        assertEquals("Ohne Kategorie", builtIn.shownName("Ohne Kategorie"))
        assertEquals("Sin categoría", builtIn.shownName("Sin categoría"))
        // The stored name stays.
        assertEquals("Default", builtIn.name)
    }

    @Test fun `a name somebody chose stays as it is`() {
        // "Reading" is what the first versions called it.
        for (name in listOf("Reading", "default", "Default books", "Uncategorized", "")) {
            assertEquals(name, builtIn.copy(name = name).shownName("Ohne Kategorie"))
        }
        assertEquals("Default", CategoryEntity(id = 2, name = "Default").shownName("Ohne Kategorie"))
    }

    @Test fun `saving the shown word unchanged stores nothing`() {
        val shown = builtIn.shownName("Ohne Kategorie")
        assertNull(changedCategoryName(shown, shown))
        assertNull(changedCategoryName(" $shown ", shown))
        assertNull(changedCategoryName("  ", shown))
        assertEquals("Books", changedCategoryName(" Books ", shown))
        assertEquals("ohne Kategorie", changedCategoryName("ohne Kategorie", shown))
        // A new category starts with an empty field.
        assertEquals("Books", changedCategoryName("Books", ""))
        assertNull(changedCategoryName(" ", ""))
    }
}
