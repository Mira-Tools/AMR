package org.qaqrevival.amr.unity.merge

import org.qaqrevival.amr.unity.bundle.BundleInput
import java.io.File

/**
 * Tells which files were left with nodes of two versions when mods were laid over them object by object.
 * Reads a few blocks of each file. One instance serves one thread.
 */
class NodeLeftovers {
    class Original internal constructor(internal val table: BundleTable)

    private val scratch = BundleInput.Scratch()

    /** The game's own file; null when it is not one that has parts. */
    fun original(file: File): Original? = BundleTable.open(file, scratch)?.let(::Original)
    fun original(bytes: ByteArray): Original? = BundleTable.of(bytes)?.let(::Original)

    /**
     * @param parts the parts that are taken from [mod]; null when it is taken for all it changes.
     * @param delta the objects [mod] is known to change, if it was measured.
     */
    fun found(original: Original, mod: File, parts: Set<String>?, delta: Collection<Long>?): Boolean =
        PrefabSwap.leavesNodes(original.table, parts, delta?.toHashSet()) { BundleTable.open(mod, scratch) }
}
