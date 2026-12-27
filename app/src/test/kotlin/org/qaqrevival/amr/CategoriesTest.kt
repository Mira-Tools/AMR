package org.qaqrevival.amr

import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.PreferencesSerializer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.qaqrevival.amr.catalog.Operator
import org.qaqrevival.amr.core.OperatorClicks
import org.qaqrevival.amr.library.ContentTypes
import org.qaqrevival.amr.library.FileKind
import org.qaqrevival.amr.library.LibraryMod
import org.qaqrevival.amr.library.ModFile
import org.qaqrevival.amr.library.ModInfo
import org.qaqrevival.amr.ui.Category
import org.qaqrevival.amr.ui.CategoryCount
import org.qaqrevival.amr.ui.categoryCount
import org.qaqrevival.amr.ui.modsByOperator
import org.qaqrevival.amr.ui.pages.operatorOrder
import org.qaqrevival.amr.ui.subjectOf
import org.qaqrevival.amr.ui.subjectsOf

class CategoriesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun countsSurviveReopeningAndDoNotFollowTheLastClick() = runBlocking {
        suspend fun withStore(block: suspend (OperatorClicks) -> Unit) {
            val job = Job()
            // Android's File.renameTo fallback cannot replace an existing file on Windows.
            val store = PreferenceDataStoreFactory.create(
                storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) { temp.root.resolve("clicks.preferences_pb").toOkioPath() },
                scope = CoroutineScope(Dispatchers.IO + job),
            )
            try {
                block(OperatorClicks(store))
            } finally {
                job.cancelAndJoin()
            }
        }
        withStore {
            it.record("b")
            it.record("b")
            it.record("a")
        }
        withStore { assertEquals(mapOf("b" to 2, "a" to 1), it.counts.first()) }
    }

    @Test fun operatorsRankByTotalModsThenClicksBeforeFavoritesAndRarity() {
        val operators = listOf(Operator("a", "A", rarity = 6), Operator("b", "B"), Operator("c", "C"), Operator("d", "D"))
        val mods = listOf("a", "b", "c", "c").mapIndexed { index, id ->
            LibraryMod(ModInfo("$index", id, characters = listOf(id), file = ModFile("$index.ab")))
        }
        val order = operatorOrder(modsByOperator(mods), mapOf("b" to 5, "a" to 1, "d" to 20), setOf("a"))
        assertEquals(listOf("c", "b", "a", "d"), operators.sortedWith(order).map { it.id })
    }

    @Test
    fun staleOperatorIdsDoNotHideResources() {
        val path = "skinpack/char_99999_unknown.ab"
        val mod = LibraryMod(ModInfo("old", "Old", characters = listOf("char_99999_unknown"), file = ModFile(path, logical = path)))
        val known = setOf("char_002_amiya")
        assertEquals(CategoryCount(0, 0), categoryCount(listOf(mod), Category.OPERATORS, known))
        assertEquals(CategoryCount(1, 1), categoryCount(listOf(mod), Category.OTHER, known))
        assertEquals(path, subjectsOf(listOf(mod), Category.OTHER, known).single().logical)
    }

    @Test
    fun aVersionOfSeveralOperatorsCountsOnce() {
        val path = "avg/characters/avg_002_amiya_1.ab"
        val mods = listOf(LibraryMod(ModInfo("shared", "Shared", characters = listOf("char_002_amiya", "char_002_amiya", "char_103_angel", "unknown"), file = ModFile(path, logical = path))))
        assertEquals(CategoryCount(2, 1), categoryCount(mods, Category.OPERATORS, setOf("char_002_amiya", "char_103_angel")))
        assertEquals(CategoryCount(1, 1), categoryCount(mods, Category.STORY, emptySet()))
        assertEquals(path, subjectOf(mods, path)?.logical)
    }

    @Test
    fun resourcesWithoutAKnownOperatorRemainReachable() {
        val path = "skinpack/char_99999_unknown.ab"
        val mod = LibraryMod(ModInfo("unknown", "Unknown", file = ModFile(path, logical = path)))
        assertEquals(path, subjectsOf(listOf(mod), Category.OTHER).single().logical)
        assertTrue(subjectsOf(listOf(mod.copy(info = mod.info.copy(characters = listOf("char_99999_unknown")))), Category.OTHER).isEmpty())
    }

    @Test
    fun legacyRawPortraitKeepsItsKnownGamePathInListsAndDetails() {
        val path = "avg/characters/avg_1037_amiya3_1.ab"
        val mods = listOf(
            LibraryMod(
                ModInfo("legacy", "Portrait", file = ModFile(path, logical = path, kind = FileKind.RAW)),
                inUse = true,
            ),
        )

        val listed = subjectsOf(mods, Category.STORY).single()
        assertEquals(path, listed.key)
        assertEquals(path, listed.logical)
        assertEquals(ContentTypes.STORY, listed.type)
        assertTrue(subjectsOf(mods, Category.OTHER).isEmpty())

        val detail = subjectOf(mods, listed.key)!!
        assertEquals(path, detail.logical)
        assertEquals(ContentTypes.STORY, detail.type)
        assertEquals(1, detail.used)
    }
}
