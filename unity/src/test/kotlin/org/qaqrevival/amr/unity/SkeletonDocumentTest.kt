package org.qaqrevival.amr.unity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.qaqrevival.amr.unity.spine.SkeletonBinary
import org.qaqrevival.amr.unity.spine.SkeletonJson

class SkeletonDocumentTest {
    @Test fun setupCanFollowAnimationsAndNamesKeepTheirOrder() {
        val text = """
            {"animations":{
              "idle \"A\"":{"bones":{"root":{"rotate":[{"time":0,"angle":0},{"time":1.5,"angle":30}]}}},
              "挥手":{"events":[{"time":3}]}
            },"export":{"ignored":[{"nested":"}"}]},"bones":[{"name":"root"}],"skeleton":{"spine":"3.8.99"}}
        """.trimIndent()
        val data = SkeletonJson(null).read("\uFEFF$text")
        assertEquals(listOf("idle \"A\"", "挥手"), data.animations.map { it.name })
        assertEquals(listOf(1.5f, 3f), data.animations.map { it.duration })
    }

    @Test fun laterAnimationsStillGetVersionValidation() {
        val text = """{"skeleton":{"spine":"4.3.17"},"bones":[],"animations":{"first":{},"bad":{"physics":{}}}}"""
        assertThrows(SkeletonBinary.UnsupportedVersion::class.java) { SkeletonJson(null).read(text) }
    }
}
