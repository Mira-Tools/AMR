package org.qaqrevival.amr.library

/** Tells the volumes of a split archive by their names: `x.7z.001`, `x.part1.rar`, `x.rar` + `x.r00`, `x.z01` + `x.zip`. */
internal object ArchiveVolumes {
    private enum class Scheme { NUMBERED, RAR_PARTS, RAR_OLD, ZIP }
    private class Place(val scheme: Scheme, val stem: String, val index: Int, val digits: Int = 0)

    private val numbered = Regex("""(.+\.(?:7z|zip|rar|tar|gz|xz|zst|bz2|tgz))\.(\d{3,4})""", RegexOption.IGNORE_CASE)
    private val rarPart = Regex("""(.+)\.part(\d+)\.rar""", RegexOption.IGNORE_CASE)
    private val rarOld = Regex("""(.+)\.([r-z])(\d{2})""", RegexOption.IGNORE_CASE)
    private val zipPart = Regex("""(.+)\.z(\d{2,3})""", RegexOption.IGNORE_CASE)

    /** The last volume of a split zip holds the directory and is called just `.zip`. */
    private const val LAST = Int.MAX_VALUE

    private fun place(name: String): Place? {
        numbered.matchEntire(name)?.let { return Place(Scheme.NUMBERED, it.groupValues[1], it.groupValues[2].toInt() - 1, it.groupValues[2].length) }
        rarPart.matchEntire(name)?.let { return Place(Scheme.RAR_PARTS, it.groupValues[1], it.groupValues[2].toInt() - 1, it.groupValues[2].length) }
        zipPart.matchEntire(name)?.let { return Place(Scheme.ZIP, it.groupValues[1], it.groupValues[2].toInt() - 1, it.groupValues[2].length) }
        rarOld.matchEntire(name)?.let {
            return Place(Scheme.RAR_OLD, it.groupValues[1], (it.groupValues[2].lowercase()[0] - 'r') * 100 + it.groupValues[3].toInt() + 1)
        }
        return when {
            name.endsWith(".rar", true) -> Place(Scheme.RAR_OLD, name.dropLast(4), 0)
            name.endsWith(".zip", true) -> Place(Scheme.ZIP, name.dropLast(4), LAST)
            else -> null
        }
    }

    /** Whether [name] can only be a piece of an archive, never one by itself. */
    fun isPiece(name: String): Boolean = place(name)?.let { it.index != LAST && !(it.scheme == Scheme.RAR_OLD && it.index == 0) } == true

    /** A volume after the first, which a list of archives does not need to show. */
    fun isLater(name: String): Boolean = place(name)?.let { it.index > 0 && it.index != LAST } == true

    /** Whether [names] are one file cut into pieces, rather than volumes that each have a beginning of their own. */
    fun isCut(names: List<String>): Boolean = names.size < 2 || place(names.first())?.scheme == Scheme.NUMBERED

    /** Files in groups that belong together, each in the order of its volumes, at the place of its first file. */
    fun <T> group(files: List<T>, name: (T) -> String): List<List<T>> {
        class Set(val members: MutableList<Pair<Place?, T>>)
        val sets = LinkedHashMap<String, Set>()
        for ((i, file) in files.withIndex()) {
            val place = place(name(file))
            val key = if (place == null) "file:$i" else "${place.scheme}:${place.stem.lowercase()}"
            sets.getOrPut(key) { Set(ArrayList()) }.members += place to file
        }
        return sets.values.flatMap { set ->
            // The same name twice, from two folders, is two archives rather than one.
            if (set.members.distinctBy { it.first?.index }.size != set.members.size) set.members.map { listOf(it.second) }
            else listOf(set.members.sortedBy { it.first?.index ?: 0 }.map { it.second })
        }
    }

    /** What the archive of [names], in order, is called. */
    fun title(names: List<String>): String {
        val place = place(names.first())
        return if (place == null || names.size == 1 && !isPiece(names.first())) names.first() else place.stem.substringAfterLast('/').let {
            if (place.scheme == Scheme.NUMBERED) it else it + if (place.scheme == Scheme.ZIP) ".zip" else ".rar"
        }
    }

    /** The name of the first volume that is not among [names], as far as names can tell. */
    fun missing(names: List<String>): String? {
        val places = names.map { place(it) ?: return null }
        val scheme = places.first().scheme
        val stem = places.first().stem
        fun named(index: Int): String = when (scheme) {
            Scheme.NUMBERED -> "$stem." + (index + 1).toString().padStart(places.first().digits, '0')
            Scheme.RAR_PARTS -> "$stem.part" + (index + 1).toString().padStart(places.first().digits, '0') + ".rar"
            Scheme.RAR_OLD -> if (index == 0) "$stem.rar" else "$stem." + ('r' + (index - 1) / 100) + ((index - 1) % 100).toString().padStart(2, '0')
            Scheme.ZIP -> if (index == LAST) "$stem.zip" else "$stem.z" + (index + 1).toString().padStart(2, '0')
        }
        val numbers = places.map { it.index }.filter { it != LAST }
        for ((expected, index) in numbers.withIndex()) if (expected != index) return named(expected)
        return if (scheme == Scheme.ZIP && places.last().index != LAST) named(LAST) else null
    }

    /** What the volume after [names] would be called, for an archive that says there is one. */
    fun next(names: List<String>): String {
        val place = place(names.last()) ?: return names.last()
        return missing(names) ?: when (place.scheme) {
            Scheme.NUMBERED -> "${place.stem}." + (place.index + 2).toString().padStart(place.digits, '0')
            Scheme.RAR_PARTS -> "${place.stem}.part" + (place.index + 2).toString().padStart(place.digits, '0') + ".rar"
            Scheme.RAR_OLD -> "${place.stem}." + ('r' + place.index / 100) + (place.index % 100).toString().padStart(2, '0')
            Scheme.ZIP -> "${place.stem}.z01"
        }
    }
}
