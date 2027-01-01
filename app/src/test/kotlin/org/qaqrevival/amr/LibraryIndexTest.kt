package org.qaqrevival.amr

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.qaqrevival.amr.library.LibraryIndex
import org.qaqrevival.amr.library.ModFile
import org.qaqrevival.amr.library.ModInfo
import org.qaqrevival.amr.library.ModLibrary
import java.io.File
import kotlin.io.path.createTempDirectory

class LibraryIndexTest {
    @Test fun theLibraryOpensFromOneFileAndNoticesFoldersThatChanged() = runBlocking {
        val dir = createTempDirectory("amr-index").toFile()
        val file = File(dir, "library.json")
        fun library() = ModLibrary(File(dir, "library"), File(dir, "parts.json"), LibraryIndex(file, quiet = 400))
        val first = library()
        first.load()
        assertTrue(file.isFile)
        fun info(id: String) = ModInfo(id, id, parts = listOf("art:$id"), file = ModFile("x.ab", "chararts/$id.ab", sha1 = id))
        for (id in listOf("a", "b", "c")) first.add(info(id))
        first.choose(listOf("a", "b"))
        assertFalse("a change does not leave an old index behind", file.isFile)
        withTimeout(3000) { while (!file.isFile) delay(20) }

        // One version goes and one appears while the app is closed.
        first.dir("b").deleteRecursively()
        val copy = File(first.dir("c").parentFile, "d")
        first.dir("c").copyRecursively(copy)
        File(copy, "version.json").apply { writeText(readText().replace("\"id\":\"c\"", "\"id\":\"d\"")) }

        val second = library()
        second.load()
        assertEquals(setOf("a", "b", "c"), second.mods.value.map { it.id }.toSet())
        assertEquals(2, second.verify())
        assertEquals(setOf("a", "c", "d"), second.mods.value.map { it.id }.toSet())
        assertEquals(listOf("a"), second.chosen().map { it.id })
        assertEquals(0, second.verify())
        withTimeout(3000) { while (!file.isFile) delay(20) }
        assertEquals(setOf("a", "c", "d"), library().also { it.load() }.mods.value.map { it.id }.toSet())
        dir.deleteRecursively()
        Unit
    }
}
