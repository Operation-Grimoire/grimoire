package io.grimoire.app.ui.screen.library

import io.grimoire.app.data.local.entity.CategoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReorderCategoriesTest {
    private val all = listOf(
        CategoryEntity(1, "Default", order = 0, isDefault = true),
        CategoryEntity(2, "Hidden A", order = 1, isHidden = true),
        CategoryEntity(3, "Reading", order = 2),
        CategoryEntity(4, "Hidden B", order = 3, isHidden = true),
        CategoryEntity(5, "Finished", order = 4),
    )
    @Test fun hidingRequiresAnUnlockedPinAndOnlyNonDefaultShelvesCanChange() {
        assertEquals(null, visibilityAction(all.first(), hasPin = true, unlocked = true))
        val shelf = all.first { !it.isHidden && !it.isDefault }
        assertEquals(VisibilityAction.SET_PIN, visibilityAction(shelf, hasPin = false, unlocked = true))
        assertEquals(VisibilityAction.UNLOCK, visibilityAction(shelf, hasPin = true, unlocked = false))
        assertEquals(VisibilityAction.TOGGLE, visibilityAction(shelf, hasPin = true, unlocked = true))
        val hidden = all.first { it.isHidden }
        assertEquals(null, visibilityAction(hidden, hasPin = true, unlocked = false))
        assertEquals(VisibilityAction.TOGGLE, visibilityAction(hidden, hasPin = true, unlocked = true))
    }

    @Test fun eyesShowCurrentVisibility() {
        assertEquals("visibility", all[2].visibilityIcon().name)
        assertEquals("visibility_off", all[1].visibilityIcon().name)
    }

    @Test fun relockingDropsUndoOnlyForHiddenShelves() {
        val hidden = DeletedCategory(all[1], listOf(7))
        val visible = DeletedCategory(all[2], listOf(8))
        assertTrue(hidden.visibleWhen(unlocked = true))
        assertTrue(!hidden.visibleWhen(unlocked = false))
        assertTrue(visible.visibleWhen(unlocked = false))
    }

    private val listed = all.filter { !it.isHidden }.map { it.id }

    /** What the table holds once the changed rows are saved. */
    private fun saved(before: List<CategoryEntity>, changed: List<CategoryEntity>): List<CategoryEntity> =
        before.map { row -> changed.firstOrNull { it.id == row.id } ?: row }.sortedBy { it.order }

    @Test fun `moving while locked keeps hidden categories in place without shared orders`() {
        val changed = reorderCategories(all, listed, from = 0, to = 2)
        val after = saved(all, changed)

        assertEquals(listOf(3L, 2L, 5L, 4L, 1L), after.map { it.id })
        assertEquals(listOf(0, 1, 2, 3, 4), after.map { it.order })
        assertTrue(changed.none { it.isHidden })
    }

    @Test fun `moving while unlocked reorders the whole list`() {
        val after = saved(all, reorderCategories(all, all.map { it.id }, from = 4, to = 1))
        assertEquals(listOf(1L, 5L, 2L, 3L, 4L), after.map { it.id })
        assertEquals(listOf(0, 1, 2, 3, 4), after.map { it.order })
    }

    @Test fun `a move repairs orders that already collide`() {
        val collided = listOf(all[0], all[2].copy(order = 1), all[1], all[4].copy(order = 2), all[3])
        val after = saved(collided, reorderCategories(collided, listed, from = 1, to = 2))
        assertEquals(listOf(1L, 5L, 2L, 3L, 4L), after.map { it.id })
        assertEquals(listOf(0, 1, 2, 3, 4), after.map { it.order })
    }

    @Test fun `a list that is out of date does not lose or repeat a category`() {
        // 5 was deleted and 6 added since the list was shown.
        val now = all.dropLast(1) + CategoryEntity(6, "New", order = 5)
        val after = saved(now, reorderCategories(now, listed, from = 0, to = 1))
        assertEquals(listOf(3L, 2L, 1L, 4L, 6L), after.map { it.id })
        assertEquals(listOf(0, 1, 2, 3, 4), after.map { it.order })
    }

    @Test fun `no move changes nothing`() {
        assertTrue(reorderCategories(all, listed, 1, 1).isEmpty())
        assertTrue(reorderCategories(all, listed, 0, 3).isEmpty())
        assertTrue(reorderCategories(all, listed, -1, 0).isEmpty())
    }
}
