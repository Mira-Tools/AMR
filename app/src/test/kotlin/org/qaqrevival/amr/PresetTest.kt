package org.qaqrevival.amr

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.qaqrevival.amr.library.ChangeCause
import org.qaqrevival.amr.library.ChangeHistory
import org.qaqrevival.amr.library.ChangeKind
import org.qaqrevival.amr.library.ChoiceBook
import org.qaqrevival.amr.library.Draw
import org.qaqrevival.amr.library.ImportedFile
import org.qaqrevival.amr.library.LibraryMod
import org.qaqrevival.amr.library.ModFile
import org.qaqrevival.amr.library.ModInfo
import org.qaqrevival.amr.library.ModQuery
import org.qaqrevival.amr.library.Preset
import org.qaqrevival.amr.library.PresetExchange
import org.qaqrevival.amr.library.PresetFormatException
import org.qaqrevival.amr.library.PresetItem
import org.qaqrevival.amr.library.PresetLookup
import org.qaqrevival.amr.library.RotateAt
import org.qaqrevival.amr.library.RotationChoice
import org.qaqrevival.amr.library.RotationPool
import org.qaqrevival.amr.library.TimeRule
import org.qaqrevival.amr.library.changesTo
import org.qaqrevival.amr.library.drawRotation
import org.qaqrevival.amr.library.partialItems
import org.qaqrevival.amr.library.presetItems
import org.qaqrevival.amr.library.rotationChanges
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.io.path.createTempDirectory
import kotlin.random.Random

/** One version of [part] of an operator's file. The letter stands for its content. */
private fun version(id: String, part: String, used: Boolean = false, batch: String = "", sha: String = id.padEnd(40, '0')) = LibraryMod(
    ModInfo(id, "MOD $id", batch = batch, parts = listOf(part), cut = true, from = ImportedFile(sha.reversed(), "", 1),
        file = ModFile("x.ab", "chararts/char_002_amiya.ab", sha1 = sha)), used)

private const val ART = "art:char_002_amiya_2"
private const val BATTLE = "battle:char_002_amiya"
private fun token(part: String) = "chararts/char_002_amiya.ab|$part"

class PresetTest {
    private val library = listOf(version("a1", ART, used = true), version("a2", ART), version("b1", BATTLE, used = true), version("b2", BATTLE))

    @Test fun aPresetSetsEverythingOrOnlyItsParts() {
        val art = presetItems(listOf(library[1]))
        val all = PresetLookup(library).plan(Preset("p", "all", items = art))
        assertEquals(listOf("a2"), all.use)
        assertEquals(setOf("a1", "b1"), all.drop.toSet())
        val only = PresetLookup(library).plan(Preset("p", "only", only = true, items = art))
        assertEquals(listOf("a2"), only.use)
        assertEquals(listOf("a1"), only.drop)
        // The game's own for a part is a choice too.
        val back = PresetLookup(library).plan(Preset("p", "back", only = true, items = listOf(PresetItem(listOf(token(BATTLE)), original = true))))
        assertEquals(emptyList<String>() to listOf("b1"), back.use to back.drop)
        assertTrue(PresetLookup(library).plan(Preset("p", "now", items = presetItems(library.filter { it.inUse }))).ready)
    }

    @Test fun aPartialPresetAlsoSavesPartsLeftOriginal() {
        val items = partialItems(library.map { if (it.id == "b1") it.copy(inUse = false) else it })
        assertEquals(listOf(token(ART), token(BATTLE)), items.map { it.parts.single() })
        assertEquals(listOf(false, true), items.map { it.original })
    }

    @Test fun aSharedPresetFindsTheSameContentAndSaysWhatIsMissing() {
        val preset = Preset("p", "夏日 & <set>", note = "一起用", only = true, items = presetItems(library.take(1)) +
            presetItems(listOf(version("zz", BATTLE, sha = "f".repeat(40)))) + PresetItem(listOf(token(BATTLE)), original = true))
        // Another library: the same bundle under another id, once as cut and once only by its source.
        val there = listOf(version("other", ART, sha = library[0].info.file.sha1))
        for (text in listOf(PresetExchange.file(listOf(preset), "AMR", "now"), "看看这个 " + PresetExchange.code(listOf(preset)) + " 不错")) {
            val read = PresetExchange.read(text).single()
            assertEquals(preset.name, read.name)
            assertTrue(read.only)
            assertEquals("一起用", read.note)
            val plan = PresetLookup(there).plan(read)
            assertEquals("other", plan.entries[0].mod?.id)
            assertEquals("MOD zz", plan.missing.single().item.name)
            assertTrue(plan.entries[2].item.original && !plan.entries[2].missing)
        }
        val bySource = listOf(version("other", ART, sha = "1".repeat(40)).let { it.copy(info = it.info.copy(from = library[0].info.from)) })
        assertEquals("other", PresetLookup(bySource).find(PresetExchange.read(PresetExchange.code(listOf(preset))).single().items[0])?.id)
    }

    @Test fun foreignTextIsRefusedAndPlacesAreNotTaken() {
        for (text in listOf("", "hello", "{}", """{"format":"arknights-preset","version":1,"presets":[]}""", "AKP1.AAAAAAAAAAAA", """{"format":"other","presets":[{"name":"x"}]}"""))
            assertThrows(PresetFormatException::class.java) { PresetExchange.read(text) }
        val read = PresetExchange.read("""{"format":"arknights-preset","version":1,"future":1,"presets":[{"name":"x","items":[
            {"parts":["..\\..\\a.ab|art:x","chararts/char_002_amiya.ab|art:char_002_amiya_2"],"name":"m","link":"javascript:alert(1)","file":"nothex"},
            {"parts":["no part"],"name":"n"}]}]}""").single()
        val item = read.items.single()
        assertEquals(listOf(token(ART)), item.parts)
        assertEquals("" to "", item.link to item.file)
    }

    @Test fun theSearchTakesWordsExclusionsAndFields() {
        val info = library[0].info.copy(name = "Summer set", author = "Kuro", labels = listOf("高清", "beach"), note = "with the background", link = "https://example.org/x")
        val extra = listOf("阿米娅", "Amiya")
        fun find(text: String) = ModQuery.of(text).matches(info, extra)
        for (text in listOf("summer", "SUMMER amiya", "作者:kuro", "author:KURO set", "标签:高清 -red", "tag：beach", "备注:background", "note:\"the back\"", "来源:example.org", "char_002")) assertTrue(text, find(text))
        for (text in listOf("winter", "summer -amiya", "作者:sora", "标签:red", "-标签:beach", "note:kuro")) assertFalse(text, find(text))
        for (text in listOf("", "  ", "作者:", "标签：")) assertTrue(text, ModQuery.of(text).isEmpty)
        assertFalse(find("https://nowhere"))
    }
}

class RotationTest {
    private val now = LocalDateTime.of(2027, 1, 1, 20, 0) // a Friday
    private fun pool(part: String, vararg picks: String, together: Boolean = true) =
        RotationPool(token(part), picks.map { RotationChoice(it) }, together = together)

    @Test fun neverTheSameTwiceInARowAndEverythingComesUp() {
        val random = Random(7)
        var has = "a"
        val seen = HashSet<String>()
        repeat(200) {
            val pick = drawRotation(listOf(pool(ART, "a", "b", "")), now, random, { has }, { null }, { _, _ -> true }).single().pick
            assertTrue(pick != has)
            has = pick
            seen += pick
        }
        assertEquals(setOf("a", "b", ""), seen)
        // Whatever is left when a version was deleted, even if it is what is there now.
        assertEquals("a", drawRotation(listOf(pool(ART, "a", "b")), now, random, { "a" }, { null }, { _, pick -> pick == "a" }).single().pick)
        assertTrue(drawRotation(listOf(pool(ART, "a", "b")), now, random, { "a" }, { null }, { _, _ -> false }).isEmpty())
    }

    @Test fun partsOfOneImportTurnTogether() {
        val batches = mapOf("a1" to "one", "a2" to "two", "b1" to "one", "b2" to "two", "c1" to "three", "c2" to "four")
        repeat(50) { seed ->
            val draws = drawRotation(listOf(pool(ART, "a1", "a2"), pool(BATTLE, "b1", "b2"), pool("base:char_002_amiya", "c1", "c2")), now, Random(seed), { null }, batches::get) { _, _ -> true }
            assertEquals(batches[draws[0].pick], batches[draws[1].pick])
            assertEquals(3, draws.size)
        }
        val apart = (0 until 50).map { seed ->
            drawRotation(listOf(pool(ART, "a1", "a2", together = false), pool(BATTLE, "b1", "b2", together = false)), now, Random(seed), { null }, batches::get) { _, _ -> true }.map { batches[it.pick] }
        }
        assertTrue(apart.any { it[0] != it[1] })
    }

    @Test fun rulesKeepAChoiceToItsHoursAndDays() {
        val night = TimeRule(18, 6)
        assertTrue(night.allows(now))
        assertTrue(night.allows(now.plusHours(8)))
        assertFalse(night.allows(now.plusHours(12)))
        // Friday night lasts until Saturday morning.
        val friday = TimeRule(18, 6, setOf(5))
        assertTrue(friday.allows(now.plusHours(8)))
        assertFalse(friday.allows(now.plusHours(24)))
        assertTrue(TimeRule().always && TimeRule(9, 9).always)
        val picks = RotationPool(token(ART), listOf(RotationChoice("day", TimeRule(6, 18)), RotationChoice("night", night)))
        assertEquals("night", drawRotation(listOf(picks), now, Random(1), { null }, { null }, { _, _ -> true }).single().pick)
    }

    @Test fun poolsAreDueByStartOrByTime() {
        val hour = 3_600_000L
        val start = pool(ART, "a", "b")
        assertTrue(start.due(RotateAt.LAUNCH, 0))
        assertFalse(start.due(RotateAt.HOURS, 0))
        val timed = start.copy(at = RotateAt.HOURS, hours = 12, changedAt = 100 * hour)
        assertFalse(timed.due(RotateAt.LAUNCH, 111 * hour))
        assertTrue(timed.due(RotateAt.LAUNCH, 112 * hour) && timed.due(RotateAt.HOURS, 112 * hour))
        assertFalse(start.copy(on = false).due(RotateAt.LAUNCH, 0) || start.copy(at = RotateAt.MANUAL).due(RotateAt.LAUNCH, 0) || pool(ART, "a").due(RotateAt.LAUNCH, 0))
    }

    @Test fun aPresetInTurnLeavesPartsWithTheirOwnRotationToThem() {
        val mods = listOf(version("a1", ART, used = true), version("a2", ART), version("b1", BATTLE), version("b2", BATTLE, used = true))
        val preset = Preset("set", "set", items = presetItems(listOf(mods[1], mods[2])))
        val draws = listOf(Draw(pool(ART, "a1", ""), ""), Draw(RotationPool(RotationPool.PRESETS, listOf(RotationChoice("set"), RotationChoice(Preset.ORIGINAL))), "set"))
        val (use, drop) = rotationChanges(draws, mods, listOf(preset))
        assertEquals(listOf("b1"), use)
        assertEquals(setOf("a1", "b2"), drop.toSet())
    }
}

class HistoryTest {
    private val zone = ZoneId.of("Asia/Singapore")
    private val day = 86_400_000L
    private fun mods(vararg used: String) = listOf("a", "b", "c").map { version(it, "art:$it", used = it in used) }

    @Test fun changesCanBeGoneBackBehindAndEveryDayHasItsPoint() {
        var history = ChangeHistory()
        fun change(from: Set<String>, to: List<LibraryMod>, time: Long, kind: ChangeKind = ChangeKind.SWITCH) { history = history.plus(ChangeCause(kind), from, to, "$time", time, zone) }
        change(emptySet(), mods("a"), 10 * day)
        change(setOf("a"), mods("b"), 10 * day + 1000)
        assertEquals(1, history.points.size)
        change(setOf("b"), mods("b", "c"), 11 * day)
        assertEquals(listOf(listOf("b"), emptyList()), history.points.map { it.chosen })
        assertEquals(listOf("b", "c"), history.entries[0].after)
        val (use, drop) = changesTo(history.entries[1].before, mods("b", "c"))
        assertEquals(listOf("a") to listOf("b", "c"), use to drop)
        // Nothing changed is no change.
        val same = history
        change(setOf("b", "c"), mods("b", "c"), 12 * day)
        assertEquals(same, history)
        // Rotations in a row are one step back.
        change(setOf("b", "c"), mods("a"), 12 * day, ChangeKind.ROTATION)
        change(setOf("a"), mods("b"), 12 * day + 1, ChangeKind.ROTATION)
        assertEquals(4, history.entries.size)
        assertEquals(setOf("b", "c"), history.entries[0].before.toSet())
        repeat(30) { i -> change(if (i % 2 == 0) setOf("b") else setOf("a"), mods(if (i % 2 == 0) "a" else "b"), (20 + i) * day) }
        assertEquals(ChangeHistory.MAX_ENTRIES to ChangeHistory.MAX_POINTS, history.entries.size to history.points.size)
    }

    @Test fun whatTheGameRefusedIsNoChange() {
        val history = ChangeHistory().plus(ChangeCause(), setOf("a"), mods("b", "c"), "x", 0, zone)
        assertEquals(emptyList<Any>(), history.settled(mods("a")).entries)
        val partly = history.settled(mods("a", "c")).entries.single()
        assertEquals(listOf("c"), partly.items.map { it.id })
        assertEquals(history, history.settled(mods("b", "c")))
    }

    @Test fun theBookKeepsItAllOnDisk() = runBlocking {
        val dir = createTempDirectory("amr-book").toFile()
        try {
            var time = 1000L
            fun book() = ChoiceBook(dir, { time }, { zone })
            val book = book()
            book.load(mods("a"))
            val first = book.createPreset("日常", false, presetItems(mods("a").filter { it.inUse }))
            val second = book.createPreset("日常", false, emptyList())
            assertEquals("日常 2", second.name)
            book.movePreset(second.id, -1)
            book.changePreset(first.id) { it.copy(name = "日常 2") }
            time = 5000
            book.record(ChangeCause(), setOf("a"), mods("b"))
            assertEquals(book.history.value.value.entries.single().id, book.takeFresh())
            assertEquals(null, book.takeFresh())
            val again = book()
            again.load(mods("b"))
            assertEquals(listOf("日常 2", "日常 2 2"), again.presets.value.value.presets.map { it.name })
            assertEquals(mapOf("a" to 5000L, "b" to 5000L), again.usage.value.value.last)
            assertEquals(1000L, again.usage.value.value.since)
            // For a damaged file the one before it stands in. Without either it is set aside, not lost.
            File(dir, "presets.json").writeText("{")
            assertEquals(listOf("日常 2", "日常"), book().presets.load().presets.map { it.name })
            File(dir, "presets.json.bak").writeText("{")
            assertEquals(0, book().presets.load().presets.size)
            assertTrue(File(dir, "presets.json.damaged").isFile)
        } finally {
            dir.deleteRecursively()
        }
    }
}
