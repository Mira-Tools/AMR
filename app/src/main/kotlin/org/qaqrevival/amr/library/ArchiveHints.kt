package org.qaqrevival.amr.library

import java.io.File
import java.io.InputStream

/** Use only passwords supplied with this import. Never walk outside the picked files. */
internal object ArchiveHints {
    private const val MAX_NOTE = 32 * 1024
    private val label = Regex("""(?i)(?:解[压壓](?:密)?[码碼]|密[码碼]|口令|(?<![a-z])(?:password|passcode|pwd))[\s_:=：为為是\-]+(?:["“]([^"”\r\n]{1,128})["”]|([^\s,，;；。】\])）]{1,128}))""")
    private val shortName = Regex("""(?i)^(?:readme.*|password|pwd|解[压壓].*|密[码碼]|必[读讀]|[说說]明)(?:\.txt|\.md)?$""")
    fun note(name: String): Boolean = name.endsWith(".txt", true) || name.endsWith(".md", true) || shortName.matches(name)

    private fun parse(text: String): List<String> = label.findAll(text)
        .map { it.groupValues[1].ifBlank { it.groupValues[2] } }.take(6).toList()

    private fun read(input: InputStream, name: String, stem: String): List<String> {
        val data = input.upTo(MAX_NOTE + 1)
        val size = data.size
        if (size > MAX_NOTE) return emptyList()
        val utf = String(data, 0, size, Charsets.UTF_8)
        val text = when {
            size >= 2 && ((data[0].toInt() == -1 && data[1].toInt() == -2) || (data[0].toInt() == -2 && data[1].toInt() == -1)) -> String(data, 0, size, Charsets.UTF_16)
            '\uFFFD' in utf -> String(data, 0, size, charset("GB18030"))
            else -> utf
        }.removePrefix("\uFEFF").trim()
        if ('\u0000' in text) return emptyList()
        val marked = parse(text)
        if (marked.isNotEmpty()) return marked
        // A dedicated password note or matching sidecar can just be a single value.
        if ((shortName.matches(name) || name.substringBeforeLast('.').equals(stem, true)) &&
            text.length in 1..128 && text.none { it.isWhitespace() } && !text.contains("://")) return listOf(text)
        return emptyList()
    }

    private fun insideZip(archive: ArchiveInput, stem: String): List<String> = buildList {
        ZipDirectory.end(archive)?.comment?.let { addAll(parse(ZipDirectory.text(it))) }
        ZipReader(archive).use { zip ->
            var notes = 0
            for (entry in zip.entries) {
                if (size >= 8) break
                val name = zip.name(entry).substringAfterLast('/').substringAfterLast('\\')
                entry.comment?.let { addAll(parse(it)) }
                addAll(parse(name.substringBeforeLast('.')))
                if (!zip.encrypted(entry) && entry.size in 1..MAX_NOTE.toLong() && note(name) && notes++ < 8) {
                    runCatching { zip.open(entry, null).use { read(it, name, stem) } }.getOrNull()?.let { addAll(it) }
                }
            }
        }
    }

    fun supplied(archive: ArchiveInput, sidecars: List<File>): Sequence<String> = sequence {
        val stem = archive.name.substringBeforeLast('.')
        yieldAll(parse(stem))
        if (archive.type == ArchiveType.ZIP) {
            yieldAll(runCatching { insideZip(archive, stem) }.getOrDefault(emptyList()))
        }
        for (note in sidecars) {
            if (note.length() !in 1..MAX_NOTE.toLong()) continue
            yieldAll(runCatching { note.inputStream().use { read(it, note.name, stem) } }.getOrDefault(emptyList()))
        }
    }.distinct().take(8)
}
