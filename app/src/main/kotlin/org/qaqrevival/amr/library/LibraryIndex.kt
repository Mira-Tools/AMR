package org.qaqrevival.amr.library

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import org.qaqrevival.amr.core.AppJson
import org.qaqrevival.amr.core.writeAtomically
import java.io.File

/**
 * The records of all versions in one file of internal storage. Shared storage answers slowly, and
 * a library of a thousand versions is as many folders to list and files to open at every start.
 *
 * It is only there while it is right: the first change of a session deletes it, and it is written
 * again once nothing has changed for a moment. So an app that is killed in between starts from the
 * folders. They are compared with it after the start in any case.
 */
@OptIn(ExperimentalSerializationApi::class)
internal class LibraryIndex(private val file: File, private val quiet: Long = 3000) {
    /** @param path the version's folder under the library's root; [modified] and [length] are those of its record. */
    @Serializable
    class Entry(val path: String, val modified: Long, val length: Long, val info: ModInfo)

    @Serializable
    private class Content(val root: String, val entries: List<Entry>)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var saving: Job? = null
    @Volatile private var stale = false

    fun read(root: File): List<Entry>? = runCatching {
        if (!file.isFile) return null
        file.inputStream().buffered().use { AppJson.decodeFromStream(Content.serializer(), it) }.takeIf { it.root == root.path }?.entries
    }.getOrNull()

    @Synchronized
    fun write(root: File, entries: List<Entry>) {
        file.writeAtomically { AppJson.encodeToStream(Content.serializer(), Content(root.path, entries), it) }
        stale = false
    }

    fun forget() {
        file.delete()
    }

    /** Something is about to change; [entries] is asked for the state after the last change. */
    @Synchronized
    fun changing(root: File, entries: () -> List<Entry>) {
        if (!stale) {
            stale = true
            file.delete()
        }
        saving?.cancel()
        saving = scope.launch {
            delay(quiet)
            // Whole before the next change, or not at all.
            synchronized(this@LibraryIndex) { if (isActive) runCatching { write(root, entries()) }.onFailure { file.delete() } }
        }
    }
}
