package org.qaqrevival.amr.unity.merge

import org.qaqrevival.amr.unity.assets.BundleContents
import org.qaqrevival.amr.unity.assets.BundleInspector
import org.qaqrevival.amr.unity.assets.IndexedBundle
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.io.UnityFormatException
import java.io.File

/** One source throughout inspection, comparison, cover generation and splitting.
 * Never hand the sparse directory to an ordinary bundle reader or writer. */
class ImportBundle private constructor(private val source: BundleFile, private val index: IndexedBundle?) {
    constructor(bundle: BundleFile) : this(bundle, null)

    val resident: BundleFile? get() = source.takeIf { index == null }
    /** The file was renamed; nothing in it has changed. */
    fun moved(file: File) { index?.file = file }
    fun full() = index?.full() ?: source
    fun summary() = BundleInspector.summarize(source, index?.assets)
    fun parts() = if (index == null) BundleParts.inspect(source) else BundleParts.read(index.assets)
    fun delta(original: BundleFile, codec: TextureCodec) = BundleMerger.delta(original, source, codec, index)
    fun cutter() = BundleMerger.Cutter(source, consume = true, index)
    fun contents() = if (index == null) BundleContents.read(source)
        else BundleContents.read(listOf(index.assets), emptyMap(), index = index)

    companion object {
        fun open(file: File): ImportBundle {
            val index = try {
                IndexedBundle.open(file, review = true, largeOnly = true)
            } catch (_: UnityFormatException) { null }
            if (index == null) return ImportBundle(BundleFile.read(file))
            return ImportBundle(index.bundle, index)
        }
    }
}
