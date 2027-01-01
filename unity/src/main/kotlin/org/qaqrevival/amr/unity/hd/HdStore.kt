package org.qaqrevival.amr.unity.hd

import org.qaqrevival.amr.unity.assets.PackedPage
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * The enlarged pages, by what they were made from. A name or a game version is no part of the key: after an
 * update nearly every page is found again, and so it is for previews and when versions are switched back and forth.
 * @param models the model wanted now, then others whose pages will do until it has made its own.
 * @param limit bytes to keep at most; the pages not used for the longest time go first.
 */
class HdStore(private val root: File, private val models: () -> List<String>, private val limit: () -> Long) : HdPages {
    fun model(): String = models().firstOrNull().orEmpty()

    fun key(job: HdJob, model: String = model()): String =
        MessageDigest.getInstance("SHA-256").digest("${job.digest}|$model|${HdCompute.VERSION}".toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun file(key: String) = File(root, "${key.take(2)}/$key")

    /** Whether the page is there from the model wanted now. */
    fun has(job: HdJob): Boolean = file(key(job)).isFile

    /** Tells ready pages from missing ones without reading them. Only for a survey: the pages are empty. */
    fun survey() = HdPages { job -> if (has(job)) nothing else null }
    private val nothing = PackedPage(0, 0, 0, ByteArray(0), 0, null)

    override fun lookup(job: HdJob): PackedPage? = models().firstNotNullOfOrNull { model ->
        val file = file(key(job, model))
        read(file)?.takeIf { it.width == job.width && it.height == job.height && (it.mask != null) == job.split }?.also {
            // Marks it as used. Once a day is enough to tell what may go.
            val now = System.currentTimeMillis()
            if (now - file.lastModified() > DAY) file.setLastModified(now)
        }
    }

    private fun read(file: File): PackedPage? {
        if (!file.isFile) return null
        val page = runCatching {
            DataInputStream(file.inputStream().buffered()).use { input ->
                if (input.readInt() != MAGIC) return@use null
                val head = IntArray(7) { input.readInt() }
                val (width, height, format, levels, maskFormat) = head
                if (head[5].toLong() + head[6] + HEAD != file.length()) return@use null
                val color = ByteArray(head[5]).also(input::readFully)
                val mask = if (head[6] == 0) null else ByteArray(head[6]).also(input::readFully)
                PackedPage(width, height, format, color, maskFormat, mask, levels)
            }
        }.getOrNull()
        if (page == null) file.delete()
        return page
    }

    /** Written beside its place first, so no reader ever sees half a page. */
    fun put(key: String, page: PackedPage) {
        val target = file(key)
        val folder = checkNotNull(target.parentFile)
        folder.mkdirs()
        val temp = File(folder, ".$key.${Thread.currentThread().threadId()}")
        try {
            DataOutputStream(FileOutputStream(temp).buffered()).use { out ->
                out.writeInt(MAGIC)
                for (n in intArrayOf(page.width, page.height, page.format, page.levels, page.maskFormat, page.color.size, page.mask?.size ?: 0)) out.writeInt(n)
                out.write(page.color)
                page.mask?.let(out::write)
            }
            if (!temp.renameTo(target)) throw java.io.IOException("Cannot write $target")
        } finally {
            temp.delete()
        }
    }

    private fun files() = root.listFiles().orEmpty().filter { it.isDirectory }.flatMap { it.listFiles().orEmpty().toList() }

    fun size(): Long = files().sumOf { it.length() }

    /** Makes room up to the limit and clears what a killed run left. Pages touched since [since] stay in any case. */
    fun trim(since: Long = Long.MAX_VALUE): Long {
        val (temporary, pages) = files().partition { it.name.startsWith(".") }
        for (file in temporary) if (System.currentTimeMillis() - file.lastModified() > DAY) file.delete()
        var total = pages.sumOf { it.length() }
        val most = limit()
        var freed = 0L
        for (file in pages.sortedBy { it.lastModified() }) {
            if (total <= most || file.lastModified() >= since) break
            val size = file.length()
            if (file.delete()) {
                total -= size
                freed += size
            }
        }
        return freed
    }

    fun clear() {
        root.listFiles().orEmpty().forEach { it.deleteRecursively() }
    }

    private companion object {
        const val MAGIC = 0x414D5248
        const val HEAD = 32L
        const val DAY = 24L * 60 * 60 * 1000
    }
}
