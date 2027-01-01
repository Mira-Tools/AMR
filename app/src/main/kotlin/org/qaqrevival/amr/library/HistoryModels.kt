package org.qaqrevival.amr.library

import kotlinx.serialization.Serializable

/** What changed which versions the game uses. */
@Serializable
enum class ChangeKind { SWITCH, PRESET, ROTATION, RESTORE, UNDO }

/** @param label the preset's name, for a change by one. */
data class ChangeCause(val kind: ChangeKind = ChangeKind.SWITCH, val label: String = "")

@Serializable
data class ChangeItem(val id: String, val name: String, val parts: List<String>, val used: Boolean)

/** One change of the choices. [before] and [after] are all versions in use, so any point can be gone back to. */
@Serializable
data class ChangeEntry(
    val id: String,
    val time: Long,
    val kind: ChangeKind,
    val label: String = "",
    val before: List<String>,
    val after: List<String>,
    /** The versions that were switched, for display; names stay readable after a version is deleted. */
    val items: List<ChangeItem>,
    val count: Int = items.size,
)

/** The choices as they were before the first change of a day. */
@Serializable
data class RestorePoint(val time: Long, val chosen: List<String>)

@Serializable
data class ChangeHistory(val entries: List<ChangeEntry> = emptyList(), val points: List<RestorePoint> = emptyList()) {

    /** With the change from [before] to what [mods] have now, newest first. Rotations in a row are one entry. */
    fun plus(cause: ChangeCause, before: Set<String>, mods: List<LibraryMod>, id: String, time: Long, zone: java.time.ZoneId): ChangeHistory {
        val after = mods.filter { it.inUse }.mapTo(LinkedHashSet()) { it.id }
        if (after == before) return this
        fun day(at: Long) = java.time.Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
        val newest = points.firstOrNull()
        val kept = if (newest != null && (day(newest.time) == day(time) || newest.chosen.toSet() == before)) points
            else (listOf(RestorePoint(time, before.toList())) + points).take(MAX_POINTS)
        val last = entries.firstOrNull()?.takeIf { cause.kind == ChangeKind.ROTATION && it.kind == ChangeKind.ROTATION }
        val start = last?.before?.toSet() ?: before
        val rest = if (last != null) entries.drop(1) else entries
        if (start == after) return copy(entries = rest, points = kept)
        val entry = entry(cause, start, after, mods, last?.id ?: id, time)
        return copy(entries = (listOf(entry) + rest).take(MAX_ENTRIES), points = kept)
    }

    /** The newest change as it turned out: what the game did not take was put back and does not count. */
    fun settled(mods: List<LibraryMod>): ChangeHistory {
        val last = entries.firstOrNull() ?: return this
        val now = mods.filter { it.inUse }.mapTo(LinkedHashSet()) { it.id }
        val known = mods.mapTo(HashSet()) { it.id }
        if (now == last.after.filterTo(HashSet()) { it in known }) return this
        val before = last.before.toSet()
        if (now == before) return copy(entries = entries.drop(1))
        return copy(entries = listOf(entry(ChangeCause(last.kind, last.label), before, now, mods, last.id, last.time)) + entries.drop(1))
    }

    private fun entry(cause: ChangeCause, before: Set<String>, after: Set<String>, mods: List<LibraryMod>, id: String, time: Long): ChangeEntry {
        val switched = mods.filter { (it.id in before) != (it.id in after) }.sortedByDescending { it.id in after }
        return ChangeEntry(id, time, cause.kind, cause.label, before.toList(), after.toList(),
            switched.take(MAX_ITEMS).map { ChangeItem(it.id, it.info.name, it.info.slots.map(PartRef::token), it.id in after) }, switched.size)
    }

    companion object {
        const val MAX_ENTRIES = 20
        const val MAX_POINTS = 14
        private const val MAX_ITEMS = 60
    }
}

/** What to use and what to drop so that exactly the versions [target] are in use, as far as they are still here. */
fun changesTo(target: Collection<String>, mods: List<LibraryMod>): Pair<List<String>, List<String>> {
    val wanted = target.toSet()
    return mods.filter { it.id in wanted && !it.inUse && it.canUse }.map { it.id } to mods.filter { it.inUse && it.id !in wanted }.map { it.id }
}

/** When each version was last in use. [since] is when that began to be noted. */
@Serializable
data class UsageLog(val since: Long = 0, val last: Map<String, Long> = emptyMap())
