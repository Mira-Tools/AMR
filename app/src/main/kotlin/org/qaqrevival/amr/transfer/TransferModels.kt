package org.qaqrevival.amr.transfer

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import org.qaqrevival.amr.library.LibraryMod

/** Where the exchange with a computer or another phone stands. */
enum class TransferPhase { CLOSED, OPEN, NO_NETWORK, NEEDS_PERMISSION, FAILED }

/** A file that was sent to this phone. */
data class ReceivedFile(val id: String, val name: String, val size: Long, val done: Long = 0) {
    val complete: Boolean get() = done >= size
}

/** @param addresses this phone's in the local network, the most likely one first. */
data class TransferState(
    val phase: TransferPhase = TransferPhase.CLOSED,
    val addresses: List<String> = emptyList(),
    val port: Int = 0,
    val key: String = "",
    val sent: Long = 0,
    val active: Int = 0,
    val received: List<ReceivedFile> = emptyList(),
    val error: String = "",
) {
    /** What a browser opens. The key is behind the `#`, which is never sent as part of an address. */
    fun link(address: String): String = "http://$address:$port/#$key"
}

@Serializable
data class HelloReply(
    val protocol: Int, val app: String, val device: String, val mods: Int,
    /** The selected client and its resource version, when it was read. */
    val game: String = "", val gameVersion: String = "",
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class RemoteMod(
    val id: String,
    val name: String,
    val author: String = "",
    val note: String = "",
    val tags: List<String> = emptyList(),
    val link: String = "",
    /** Game path of the bundle; empty while it is not known. */
    val bundle: String = "",
    /** The parts it has, as `kind:subject`; empty for a file that has none. */
    val parts: List<String> = emptyList(),
    @EncodeDefault val file: String = "",
    @EncodeDefault val size: Long = 0,
    @EncodeDefault val sha1: String = "",
    /** The file holds the listed parts only. */
    val cut: Boolean = false,
    val source: String = "",
    val sourceSize: Long = 0,
    val platform: Int = 0,
    /** Resource version of the game it was last measured against. */
    val gameVersion: String = "",
    val importedAt: Long = 0,
    val batch: String = "",
    val inUse: Boolean = false,
    val previews: Int = 0,
) {
    companion object {
        fun of(mod: LibraryMod) = mod.info.let { info ->
            RemoteMod(info.id, info.name, info.author, info.note, info.labels, info.link, info.file.logical.orEmpty(), info.parts,
                info.file.path, info.file.size, info.file.sha1, info.cut, info.from?.sha1.orEmpty(), info.from?.size ?: 0, info.file.platform,
                info.file.deltaVersion.orEmpty(), info.importedAt, info.batch, mod.inUse, info.previews.size)
        }
    }
}

@Serializable
data class LibraryReply(val mods: List<RemoteMod>)

@Serializable
data class Received(val id: String, val size: Long)

@Serializable
data class TicketRequest(val ids: List<String> = emptyList())

@Serializable
data class TicketReply(val path: String)
