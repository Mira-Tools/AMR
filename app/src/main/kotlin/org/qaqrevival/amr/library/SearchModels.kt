package org.qaqrevival.amr.library

/**
 * What was typed into the search of the library. Words narrow the result one after the other, one
 * with a `-` before it leaves its matches out, and `作者:`, `标签:`, `备注:` and `来源:` (or their
 * English names) look in that field alone. A quoted phrase is one word.
 */
class ModQuery private constructor(private val terms: List<Term>) {
    private class Term(val field: Field?, val text: String, val without: Boolean)

    enum class Field(vararg val names: String) {
        AUTHOR("作者", "author"),
        TAG("标签", "標籤", "tag"),
        NOTE("备注", "備註", "note"),
        SOURCE("来源", "來源", "source"),
    }

    val isEmpty: Boolean get() = terms.isEmpty()

    /** @param extra other texts the version is known by: its operators, stories and parts. */
    fun matches(info: ModInfo, extra: List<String>): Boolean = terms.all { term ->
        val found = when (term.field) {
            Field.AUTHOR -> has(info.author, term.text)
            Field.TAG -> info.labels.any { has(it, term.text) }
            Field.NOTE -> has(info.note, term.text)
            Field.SOURCE -> has(info.source, term.text) || has(info.link, term.text)
            null -> has(info.name, term.text) || has(info.author, term.text) || info.labels.any { has(it, term.text) } ||
                has(info.note, term.text) || info.file.logical?.let { has(it, term.text) } == true || extra.any { has(it, term.text) }
        }
        found != term.without
    }

    private fun has(text: String, part: String) = text.contains(part, ignoreCase = true)

    companion object {
        private val word = Regex("""(-?)(?:([^\s"：:]+)[：:])?(?:"([^"]*)"|(\S+))""")

        fun of(text: String): ModQuery = ModQuery(word.findAll(text.trim()).mapNotNull { match ->
            val (minus, name, phrase, plain) = match.destructured
            val value = phrase.ifEmpty { plain }.trim('"')
            val field = Field.entries.firstOrNull { field -> field.names.any { it.equals(name, true) } }
            // A colon after anything else is part of the word.
            val whole = if (field == null && name.isNotEmpty()) match.value.removePrefix("-").replace("\"", "") else value
            // A field's name alone, still being typed, asks for nothing yet.
            if (whole.isEmpty() || field == null && Field.entries.any { f -> f.names.any { whole.equals("$it:", true) || whole.equals("$it：", true) } }) null
            else Term(field, whole, minus.isNotEmpty())
        }.toList())
    }
}
