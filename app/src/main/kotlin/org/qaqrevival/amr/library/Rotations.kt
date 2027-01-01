package org.qaqrevival.amr.library

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.random.Random

/** Moves the rotations of [book] on over the versions of [library]. */
class Rotations(
    private val library: ModLibrary, private val book: ChoiceBook,
    private val random: Random = Random.Default, private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * What the pools that are due at [trigger] change, or the one of [part] whatever it waits for;
     * null when nothing does. Pools that go together with [part] move along.
     */
    suspend fun draw(trigger: RotateAt, part: String? = null): Pair<List<String>, List<String>>? {
        val pools = book.rotations.load().pools
        val now = clock()
        val due = if (part == null) pools.filter { it.due(trigger, now) } else {
            val asked = pools.firstOrNull { it.part == part && it.choices.size > 1 } ?: return null
            listOf(asked) + if (asked.together) pools.filter { it !== asked && it.on && it.together && it.part != RotationPool.PRESETS } else emptyList()
        }
        if (due.isEmpty()) return null
        val mods = library.mods.value
        val presets = book.presets.load().presets
        val byId = mods.associateBy { it.id }
        val lookup by lazy(LazyThreadSafetyMode.NONE) { PresetLookup(mods) }
        val at = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), ZoneId.systemDefault())
        val asked = part?.let { due.first() }
        var draws = drawRotation(due, at, random,
            current = { pool ->
                if (pool.part == RotationPool.PRESETS) pool.last?.takeIf { id -> presets.firstOrNull { it.id == id }?.let { lookup.plan(it).ready } == true }
                else mods.firstOrNull { mod -> mod.inUse && mod.info.slots.any { it.token == pool.part } }?.id ?: RotationPool.ORIGINAL
            },
            batch = { pick -> byId[pick]?.info?.batch?.ifEmpty { null } },
            usable = { pool, pick ->
                if (pool.part == RotationPool.PRESETS) pick == Preset.ORIGINAL || presets.any { it.id == pick }
                else pick == RotationPool.ORIGINAL || byId[pick]?.canUse == true
            },
        )
        // Asked for one part, the others only follow it to its import; they do not turn by themselves.
        if (asked != null) {
            val batch = draws.firstOrNull { it.pool === asked }?.let { byId[it.pick]?.info?.batch }.orEmpty()
            draws = draws.filter { it.pool === asked || batch.isNotEmpty() && byId[it.pick]?.info?.batch == batch }
        }
        if (draws.isEmpty()) return null
        book.drawn(draws)
        return rotationChanges(draws, mods, presets).takeIf { it.first.isNotEmpty() || it.second.isNotEmpty() }
    }
}
