package org.qaqrevival.amr

import org.junit.Assert.*
import org.junit.Test
import org.qaqrevival.amr.core.AppSettings
import org.qaqrevival.amr.core.ArtworkQuality
import org.qaqrevival.amr.core.QualityScope

class ArtworkQualityTest {
    @Test fun nestedSwitchesNeverOverwriteChildExceptions() {
        val master = QualityScope()
        val operator = QualityScope(setOf("char_1016_agoat2", "char_180_amgoat"))
        val file = "chararts/char_1016_agoat2.ab"
        val outfit = QualityScope(logical = file)
        val default = outfit.copy(part = "art:char_1016_agoat2_1")
        val elite = outfit.copy(part = "art:char_1016_agoat2_2")
        val other = QualityScope(logical = "skinpack/char_003_kalts.ab")
        assertFalse(AppSettings().quality.any)
        var settings = AppSettings().quality.with(master, true)
        for (scope in listOf(master, operator, outfit, default, elite, other)) assertTrue(settings.active(scope))
        settings = settings.with(elite, false)
        assertTrue(settings.active(default))
        assertFalse(settings.active(elite))
        settings = settings.with(operator, false).with(master, false)
        assertFalse(settings.active(other))
        assertFalse(settings.active(elite) || settings.heldOff(elite))
        assertTrue(settings.heldOff(other))
        settings = settings.with(master, true)
        assertTrue(settings.active(other))
        assertFalse(settings.active(default))
        assertFalse(settings.permits("arts/dynchars/char_180_amgoat_1.ab"))
        settings = settings.with(operator, true).with(outfit, false).with(outfit, true)
        assertTrue(settings.active(default))
        assertFalse(settings.active(elite))
        assertEquals(setOf(elite.part), settings.excluded(file))
        assertTrue(settings.with(elite, true).active(elite))
    }

    @Test fun whatIsSwitchedOnByItselfDoesNotAskTheMasterSwitch() {
        val master = QualityScope()
        val file = "chararts/char_1016_agoat2.ab"
        val part = QualityScope(logical = file, part = "art:char_1016_agoat2_2")
        val operator = QualityScope(setOf("char_003_kalts"))
        val kalts = "skinpack/char_003_kalts.ab"
        var settings = ArtworkQuality().with(part, true).with(operator, true)
        for (on in listOf(false, true, false)) {
            settings = settings.with(master, on)
            assertTrue(settings.any && settings.active(part) && settings.permits(file) && settings.permits(kalts))
            assertEquals(on, settings.permits("chararts/char_002_amiya.ab"))
            assertEquals(on, settings.active(QualityScope(logical = file)))
            assertEquals(listOf(part) to operator.operators, settings.ownParts to settings.enabledOperators)
            // Only that part of the file, unless everything is on.
            assertEquals(if (on) emptySet<String>() else setOf("*", "+${part.part}"), settings.excluded(file))
        }
        // One part of an operator that is on can be left out, and goes with it again afterwards.
        val one = QualityScope(logical = kalts, part = "battle:x")
        settings = settings.with(one, false)
        assertEquals(setOf("battle:x"), settings.excluded(kalts))
        assertEquals(settings.with(operator, true), settings.with(one, true).with(one, false))
        // Switched off it is forgotten: nothing is left to say against the master switch.
        settings = settings.with(one, true).with(part, false).with(operator, false)
        assertEquals(ArtworkQuality(), settings)
    }

    @Test fun storyAliasAndFormAreOwnedByTheirOperator() {
        val scope = QualityScope(setOf("char_003_kalts"))
        assertFalse("a model takes its time; it is asked for", ArtworkQuality().enabled)
        val settings = ArtworkQuality(enabled = true).with(scope, false)
        assertTrue(scope.matches("avg/characters/char_003_kaltsn07_1.ab"))
        assertFalse(settings.permits("avg/characters/char_003_kaltsn07_1.ab"))
        assertFalse(settings.permits("skinpack/char_003_kalts.ab"))
        assertTrue(settings.permits("chararts/char_003_kalts2.ab"))
    }
}
