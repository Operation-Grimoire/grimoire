package io.grimoire.app.data.library

import androidx.room.Room
import io.grimoire.app.data.local.AppDatabase
import io.grimoire.app.data.local.entity.CategoryEntity
import io.grimoire.app.data.local.entity.NovelEntity
import io.grimoire.app.testing.AndroidJvmTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CreateCategoryAndMoveTest : AndroidJvmTest() {
    @Test fun creatingCategoryOrdersAfterHiddenOnesAndMovesBookIntoIt() = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val unlocked = MutableStateFlow(false)
            val access = LibraryAccess(db, unlocked)
            val defaultId = db.categoryDao().upsert(CategoryEntity(name = "Default", order = 0, isDefault = true))
            val hiddenId = db.categoryDao().upsert(CategoryEntity(name = "Private", order = 4, isHidden = true))
            val bookId = db.novelDao().upsert(
                NovelEntity(sourceId = 1L, url = "/books/glass-harbor", title = "The Glass Harbor", favorite = true),
            )
            assertTrue(defaultId > 0L)

            assertNull(access.createCategoryAndMove(setOf(bookId), "   "))
            assertEquals(2, db.categoryDao().getAllOnce().size)

            val createdId = access.createCategoryAndMove(setOf(bookId), "  Sofa reads  ")
            assertNotNull(createdId)
            val created = db.categoryDao().getAllOnce().first { it.id == createdId }
            assertEquals("Sofa reads", created.name)
            assertEquals(5, created.order)
            assertFalse(created.isHidden)
            assertEquals(createdId, db.novelDao().getById(bookId)?.categoryId)
            assertTrue(db.categoryDao().getAllOnce().first { it.id == hiddenId }.isHidden)
        } finally {
            db.close()
        }
    }

    @Test fun lockedHiddenBookDoesNotCreateOrphanCategoryUntilUnlocked() = runBlocking(Dispatchers.IO) {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val unlocked = MutableStateFlow(false)
            val access = LibraryAccess(db, unlocked)
            val hiddenId = db.categoryDao().upsert(CategoryEntity(name = "Private", order = 1, isHidden = true))
            val bookId = db.novelDao().upsert(
                NovelEntity(
                    sourceId = 1L,
                    url = "/books/hidden-harbor",
                    title = "Hidden Harbor",
                    favorite = true,
                    categoryId = hiddenId,
                ),
            )

            assertNull(access.createCategoryAndMove(setOf(bookId), "Should Not Exist"))
            assertEquals(1, db.categoryDao().getAllOnce().size)
            assertEquals(hiddenId, db.novelDao().getById(bookId)?.categoryId)

            unlocked.value = true
            val createdId = access.createCategoryAndMove(setOf(bookId), "Evening")
            assertNotNull(createdId)
            assertEquals(createdId, db.novelDao().getById(bookId)?.categoryId)
        } finally {
            db.close()
        }
    }
}
