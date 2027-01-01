package org.qaqrevival.amr.library

import kotlinx.serialization.Serializable
import java.time.LocalDateTime
import kotlin.random.Random

/** When a rotation moves on by itself. */
@Serializable
enum class RotateAt {
    /** Every time the game is started from here. */
    LAUNCH,

    /** Once enough hours have passed, the next time the game's files can be changed. */
    HOURS,

    /** Only when asked to. */
    MANUAL,
}

/** The hours and weekdays (1 for Monday) one choice is for. [from] after [to] goes over midnight; no days means all. */
@Serializable
data class TimeRule(val from: Int = 0, val to: Int = 24, val days: Set<Int> = emptySet()) {
    val always: Boolean get() = (from == 0 && to == 24 || from == to) && (days.isEmpty() || days.size == 7)

    fun allows(now: LocalDateTime): Boolean {
        val hour = now.hour
        val over = from > to
        val within = from == to || if (over) hour >= from || hour < to else hour in from until to
        // After midnight it is still the evening the rule began on.
        val day = if (over && hour < to) now.minusDays(1).dayOfWeek.value else now.dayOfWeek.value
        return within && (days.isEmpty() || day in days)
    }
}

/** @param pick a version's id, [RotationPool.ORIGINAL] for the game's own, or a preset's id in the pool of presets. */
@Serializable
data class RotationChoice(val pick: String, val rule: TimeRule? = null)

/** The versions one part takes in turn. */
@Serializable
data class RotationPool(
    /** The part, as [token]; [PRESETS] for the pool whose choices are whole presets. */
    val part: String,
    val choices: List<RotationChoice>,
    val on: Boolean = true,
    val at: RotateAt = RotateAt.LAUNCH,
    val hours: Int = 24,
    /** Follows the other parts to the same import, where this pool has a version of it. */
    val together: Boolean = true,
    /** What was drawn last, and when. */
    val last: String? = null,
    val changedAt: Long = 0,
) {
    val picks: List<String> get() = choices.map { it.pick }

    fun due(trigger: RotateAt, now: Long): Boolean = on && choices.size > 1 && when (at) {
        RotateAt.LAUNCH -> trigger == RotateAt.LAUNCH
        RotateAt.HOURS -> now - changedAt >= hours * 3_600_000L
        RotateAt.MANUAL -> false
    }

    /** Without the choices that were deleted since. */
    fun among(mods: Set<String>, presets: Set<String>): RotationPool = copy(choices = choices.filter {
        if (part == PRESETS) it.pick == Preset.ORIGINAL || it.pick in presets else it.pick == ORIGINAL || it.pick in mods
    })

    companion object {
        const val ORIGINAL = ""
        const val PRESETS = "presets"
        val HOURS = listOf(6, 12, 24, 48, 72, 168)
    }
}

@Serializable
data class RotationList(val pools: List<RotationPool> = emptyList())

/** What a pool moves on to. */
class Draw(val pool: RotationPool, val pick: String)

/**
 * Draws for [pools], never what a pool has now while it has anything else. Pools that go [together]
 * take versions of one import where they can, which counts for more than not repeating.
 *
 * @param current what the pool's part has now, by pick; null when it is none of its choices.
 * @param batch the import a pick belongs to, null for one without.
 * @param usable whether a pick can be used at all: its version is still there.
 */
fun drawRotation(
    pools: List<RotationPool>, now: LocalDateTime, random: Random,
    current: (RotationPool) -> String?, batch: (String) -> String?, usable: (RotationPool, String) -> Boolean,
): List<Draw> {
    val leading = LinkedHashSet<String>()
    return pools.mapNotNull { pool ->
        val open = pool.choices.filter { usable(pool, it.pick) && it.rule?.allows(now) != false }.map { it.pick }
        if (open.isEmpty()) return@mapNotNull null
        val has = current(pool)
        val related = if (pool.together) open.filter { batch(it)?.let(leading::contains) == true } else emptyList()
        val from = related.ifEmpty { open }.let { list -> (list - setOfNotNull(has)).ifEmpty { list } }
        val pick = from[random.nextInt(from.size)]
        if (pool.together) batch(pick)?.let(leading::add)
        Draw(pool, pick)
    }
}

/** The choices of all parts after [draws]: what to use and what to drop from what [mods] have now. */
fun rotationChanges(draws: List<Draw>, mods: List<LibraryMod>, presets: List<Preset>): Pair<List<String>, List<String>> {
    var state = mods
    fun set(next: Set<String>) {
        state = state.map { mod -> (mod.id in next).let { if (mod.inUse == it) mod else mod.copy(inUse = it) } }
    }
    // A preset is laid first, so a part with a rotation of its own keeps it.
    for (draw in draws.sortedByDescending { it.pool.part == RotationPool.PRESETS }) {
        if (draw.pool.part == RotationPool.PRESETS) {
            val preset = presets.firstOrNull { it.id == draw.pick } ?: if (draw.pick == Preset.ORIGINAL) Preset(Preset.ORIGINAL, "") else continue
            val plan = PresetLookup(state).plan(preset)
            set(choose(state, plan.use, plan.drop))
        } else {
            val holders = state.filter { mod -> mod.inUse && mod.info.slots.any { it.token == draw.pool.part } }.map { it.id }
            val pick = draw.pick.takeIf { it != RotationPool.ORIGINAL }
            set(choose(state, listOfNotNull(pick), holders - setOfNotNull(pick)))
        }
    }
    val target = state.filter { it.inUse }.map { it.id }
    return changesTo(target, mods)
}
