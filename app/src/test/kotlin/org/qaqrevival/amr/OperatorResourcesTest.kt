package org.qaqrevival.amr

import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.qaqrevival.amr.catalog.Operator
import org.qaqrevival.amr.catalog.indexOperators
import org.qaqrevival.amr.core.AppJson
import org.qaqrevival.amr.viewer.gameBundlePatterns
import org.qaqrevival.amr.viewer.OperatorFiles
import java.io.File

class OperatorResourcesTest {
    @Test
    fun viewerPrefilterRespectsOwnersFormsAndVoiceOrder() {
        val id = "char_002_amiya"
        val voice = "audio/sound_beta_2/voice/$id.ab"
        val chinese = "audio/sound_beta_2/voice_cn/$id.ab"
        val special = "avg/characters/npc_alt.ab"
        val skin = "skinpack/char_1037_amiya3.ab"
        val art = "chararts/$id.ab"
        val paths = setOf(voice, special, chinese, skin, art, "avg/characters/avg_002_amiya_1.ab",
            "skinpack/char_1037_amiya30.ab", "audio/sound_beta_2/effect/$id.ab")
        val owners = mapOf("npc_alt" to id, "avg_002_amiya_1" to "char_002_other")
        assertEquals(listOf(art, skin, special, chinese, voice),
            OperatorFiles(paths, owners).forOperator(id, setOf(id, "char_1037_amiya3")))
    }

    @Test
    fun indexedAliasesAgreeWithTheViewerAndDoNotMatchSimilarNumbers() {
        val paths = setOf(
            "avg/characters/avgnew_char_1013_spchen_1.ab", "avg/characters/char_1013_chen2_2.ab",
            "avg/characters/avg_1013_spchen9_2.ab", "avg/characters/avg_1011_wizard_1.ab",
            "avg/characters/avg_1011_purgatory_1.ab", "chararts/char_1013_chen2.ab",
            "audio/voice_cn/pack/voice_jp/char_1013_chen2.ab", "audio/pack/voice_cn/char_1013_chen2.ab",
        )
        val index = OperatorFiles(paths, emptyMap())
        for (id in listOf("char_1013_chen2", "char_1011_lava2", "char_1011_wizard")) {
            val patterns = gameBundlePatterns(setOf(id))
            val expected = paths.filter { path -> patterns.any { it.matches(path) } }
                .sortedWith(compareBy({ path -> patterns.indexOfFirst { it.matches(path) } }, { it }))
            assertEquals(expected, index.forOperator(id, setOf(id)))
        }
    }

    @Test
    fun amiyasFormsUseOneOwnerAndAllTheirGameFiles() {
        val operators = AppJson.parseToJsonElement(File("src/main/assets/catalog/operators.json").readText())
            .jsonObject.getValue("operators").jsonArray.map { AppJson.decodeFromJsonElement<Operator>(it) }
        val index = indexOperators(operators)
        val amiya = index.getValue("char_002_amiya")
        assertEquals(amiya, index["char_1001_amiya2"])
        assertEquals(amiya, index["char_1037_amiya3"])
        assertEquals("char_1012_skadi2", index.getValue("char_1012_skadi2").id)

        val patterns = gameBundlePatterns(amiya.resourceIds)
        for (path in listOf(
            "chararts/char_002_amiya.ab", "chararts/char_1001_amiya2.ab", "skinpack/char_1037_amiya3.ab",
            "arts/dynchars/char_1037_amiya3_sale#13.ab", "avg/characters/avg_1037_amiya3_1.ab",
            "audio/sound_beta_2/voice_cn/char_1001_amiya2.ab", "audio/sound_beta_2/voice_jp/char_1037_amiya3.ab",
        )) assertTrue(path, patterns.any { it.matches(path) })
        assertFalse(patterns.any { it.matches("avg/characters/avg_1037_amiya30_1.ab") })
        assertFalse(patterns.any { it.matches("avg/characters/avg_npc_001.ab") })
    }
}
