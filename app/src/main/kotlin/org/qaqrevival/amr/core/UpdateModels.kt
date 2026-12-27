package org.qaqrevival.amr.core

data class VersionChanges(
    val version: String,
    val simplified: List<Change>,
    val traditional: List<Change>,
    val english: List<Change>,
)

data class Change(val category: String, val text: String)

/** Shared by the installed app and the desktop preview. No network request on launch. */
object UpdateHistory {
    val versions: List<VersionChanges> by lazy {
        val en = read("en")
        val zh = read("zh")
        val hant = read("zh-Hant")
        en.map { (version, changes) ->
            VersionChanges(version, zh.getValue(version), hant.getValue(version), changes)
        }
    }

    private fun read(language: String): Map<String, List<Change>> {
        val source = checkNotNull(javaClass.getResourceAsStream("/docs/updates/$language.md"))
        return source.bufferedReader().use { it.readText() }.split(Regex("(?m)^## v")).drop(1).associate { section ->
            val changes = section.lineSequence().filter { it.startsWith("- **") }.map { line ->
                val (category, text) = line.removePrefix("- **").split("** ", limit = 2)
                Change(category, text)
            }.toList()
            section.substringBefore('\n').trim() to changes
        }
    }

    // Before version tracking, an upgrade without a known starting point gets the current release only.
    fun since(previous: String?, current: String, upgraded: Boolean): List<VersionChanges> {
        val installed = current.substringBefore('-')
        if (previous == null) return if (upgraded) versions.filter { it.version == installed } else emptyList()
        if (!isNewerVersion(installed, previous)) return emptyList()
        return versions.filter { isNewerVersion(it.version, previous) && !isNewerVersion(it.version, installed) }
    }
}
