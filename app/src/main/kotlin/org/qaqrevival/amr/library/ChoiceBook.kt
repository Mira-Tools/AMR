package org.qaqrevival.amr.library

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import org.qaqrevival.amr.core.AppJson
import org.qaqrevival.amr.core.newId
import org.qaqrevival.amr.core.readDurably
import org.qaqrevival.amr.core.writeDurably
import java.io.File
import java.time.ZoneId

/** A small state kept in one file. One that cannot be read is set aside, not written over. */
class SavedState<T : Any>(private val file: File, private val serializer: KSerializer<T>, private val empty: T) {
    private val lock = Mutex()
    private val state = MutableStateFlow(empty)
    private var loaded = false
    val value: StateFlow<T> = state.asStateFlow()

    private fun read(): T = file.readDurably { AppJson.decodeFromString(serializer, it.readBytes().decodeToString()) } ?: run {
        if (file.isFile) runCatching { file.copyTo(File(file.parentFile, file.name + ".damaged"), overwrite = true) }
        empty
    }

    suspend fun load(): T = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!loaded) {
                state.value = read()
                loaded = true
            }
            state.value
        }
    }

    suspend fun update(change: (T) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!loaded) {
                state.value = read()
                loaded = true
            }
            val next = change(state.value)
            if (next != state.value) {
                file.writeDurably { it.write(AppJson.encodeToString(serializer, next).toByteArray()) }
                state.value = next
            }
            next
        }
    }
}

/**
 * What goes with the choices of [ModLibrary]: named sets of them, rotations, the last changes and
 * when each version was last in use. Kept beside them in internal storage, a file each.
 */
class ChoiceBook(dir: File, private val clock: () -> Long = System::currentTimeMillis, private val zone: () -> ZoneId = ZoneId::systemDefault) {
    val presets = SavedState(File(dir, "presets.json"), PresetList.serializer(), PresetList())
    val rotations = SavedState(File(dir, "rotations.json"), RotationList.serializer(), RotationList())
    val history = SavedState(File(dir, "history.json"), ChangeHistory.serializer(), ChangeHistory())
    val usage = SavedState(File(dir, "usage.json"), UsageLog.serializer(), UsageLog())

    @Volatile private var fresh: String? = null

    /** Reads everything, once the library is known. */
    suspend fun load(mods: List<LibraryMod>) {
        presets.load()
        rotations.load()
        history.load()
        noteUse(emptySet(), mods)
    }

    /** Notes the change of the choices from [before], the ids in use until then, to those of [mods]. */
    suspend fun record(cause: ChangeCause, before: Set<String>, mods: List<LibraryMod>) {
        val old = history.load()
        val next = history.update { it.plus(cause, before, mods, newId(), clock(), zone()) }
        if (next !== old) fresh = next.entries.firstOrNull()?.id
        noteUse(before, mods)
    }

    /** After part of the last change was put back because the game did not take it. */
    suspend fun settle(mods: List<LibraryMod>) {
        history.update { it.settled(mods) }
        noteUse(emptySet(), mods)
    }

    /** The change that was made since this was last asked, to offer undoing it once. */
    fun takeFresh(): String? = fresh?.takeIf { id -> history.value.value.entries.any { it.id == id } }.also { fresh = null }

    private suspend fun noteUse(before: Set<String>, mods: List<LibraryMod>) {
        val now = clock()
        val known = mods.mapTo(HashSet()) { it.id }
        usage.update { log ->
            val last = HashMap(log.last)
            // An empty library may only be one that could not be read.
            if (known.isNotEmpty()) last.keys.retainAll(known)
            for (mod in mods) if (mod.inUse || mod.id in before) last[mod.id] = now
            UsageLog(log.since.takeIf { it > 0 } ?: now, last)
        }
    }

    // ---- presets ---------------------------------------------------------------------------------

    /** Keeps [name] apart from the names there are, as `name 2`. */
    private fun PresetList.free(name: String, except: String? = null): String {
        val base = name.trim().take(60)
        val taken = presets.filter { it.id != except }.mapTo(HashSet()) { it.name }
        return generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }.first { it !in taken }
    }

    suspend fun addPresets(added: List<Preset>): List<Preset> {
        val saved = ArrayList<Preset>()
        presets.update { list ->
            saved.clear()
            added.fold(list) { all, preset ->
                val named = preset.copy(name = all.free(preset.name))
                saved += named
                PresetList(all.presets + named)
            }
        }
        return saved
    }

    suspend fun createPreset(name: String, only: Boolean, items: List<PresetItem>): Preset =
        addPresets(listOf(Preset(newId(), name, only = only, items = items, createdAt = clock(), updatedAt = clock()))).single()

    suspend fun changePreset(id: String, change: (Preset) -> Preset) {
        presets.update { list ->
            PresetList(list.presets.map { preset ->
                if (preset.id != id) return@map preset
                val next = change(preset)
                if (next == preset) preset else next.copy(id = id, name = if (next.name.isBlank()) preset.name else list.free(next.name, id), updatedAt = clock())
            })
        }
    }

    suspend fun deletePreset(id: String) {
        presets.update { list -> PresetList(list.presets.filter { it.id != id }) }
        rotations.update { list ->
            RotationList(list.pools.map { pool -> if (pool.part == RotationPool.PRESETS) pool.copy(choices = pool.choices.filter { it.pick != id }) else pool })
        }
    }

    /** Moves a preset by [step] places in the list. */
    suspend fun movePreset(id: String, step: Int) {
        presets.update { list ->
            val from = list.presets.indexOfFirst { it.id == id }
            if (from < 0) return@update list
            val moved = list.presets.toMutableList()
            val preset = moved.removeAt(from)
            moved.add((from + step).coerceIn(0, moved.size), preset)
            PresetList(moved)
        }
    }

    // ---- rotations -------------------------------------------------------------------------------

    /** Saves [pool] for its part; without choices the part has no rotation any more. */
    suspend fun setRotation(pool: RotationPool) {
        rotations.update { list ->
            val at = list.pools.indexOfFirst { it.part == pool.part }
            RotationList(when {
                pool.choices.isEmpty() -> list.pools.filter { it.part != pool.part }
                at < 0 -> list.pools + pool.copy(changedAt = clock())
                else -> list.pools.toMutableList().apply { this[at] = pool }
            })
        }
    }

    suspend fun drawn(draws: List<Draw>) {
        val picks = draws.associate { it.pool.part to it.pick }
        rotations.update { list -> RotationList(list.pools.map { pool -> picks[pool.part]?.let { pool.copy(last = it, changedAt = clock()) } ?: pool }) }
    }
}
