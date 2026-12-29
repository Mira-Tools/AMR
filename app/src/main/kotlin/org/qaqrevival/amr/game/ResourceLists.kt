package org.qaqrevival.amr.game

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import org.qaqrevival.amr.privileged.GameFs
import org.qaqrevival.amr.unity.ark.LogicalPath
import java.io.IOException

@Serializable
internal class ResourceList(
    val versionId: String? = null,
    val manifestName: String? = null,
    val abInfos: List<ResourceRow?> = emptyList(),
)

@Serializable
internal class ResourceRow(
    val name: String? = null, val md5: String? = null, val abSize: Long? = null, val hash: String? = null,
)

/**
 * Fast path for the client's compact array of flat objects, with name first.
 * Reads collect four fields. Edits only need the name and the exact row boundaries.
 * Return null for any other layout so the general JSON decoder handles it.
 * Neither caller publishes results or opens a writer before the whole scan succeeds.
 */
private inline fun compactRows(
    text: String, rows: MutableList<ResourceRow>? = null, visit: (String, Int, Int) -> Unit,
): JsonObject? {
    val marker = "\"abInfos\":["
    val row = "{\"name\":\""
    val array = text.indexOf(marker)
    if (array <= 0 || text[0] != '{' || text.indexOf('{', 1) in 0 until array ||
        text.indexOf('[') != array + marker.lastIndex || '\\' in text || text.any { it < ' ' }) return null
    var at = array + marker.length
    while (text.startsWith(row, at)) {
        val start = at
        at += row.length
        val end = text.indexOf('"', at)
        if (end < 0) return null
        val name = text.substring(at, end)
        at = end + 1
        var hash: String? = null
        var md5: String? = null
        var size: Long? = null
        while (at < text.length && text[at] == ',') {
            val key = at + 1
            if (key >= text.length || text[key] != '"') return null
            val field = text.indexOf('"', key + 1)
            if (field < 0 || field + 2 >= text.length || text[field + 1] != ':') return null
            at = field + 2
            val quoted = text[at] == '"'
            val value = if (quoted) at + 1 else at
            when (text[at]) {
                '"' -> {
                    val close = text.indexOf('"', value)
                    if (close < 0) return null
                    at = close + 1
                }
                '0' -> at++
                in '1'..'9' -> while (at < text.length && text[at] in '0'..'9') at++
                else -> return null
            }
            if (text.regionMatches(key, "\"name\"", 0, 6)) return null
            if (rows != null) {
                val limit = if (quoted) at - 1 else at
                when {
                    text.regionMatches(key, "\"md5\"", 0, 5) -> md5 = text.substring(value, limit)
                    text.regionMatches(key, "\"hash\"", 0, 6) -> hash = text.substring(value, limit)
                    text.regionMatches(key, "\"abSize\"", 0, 8) -> size = text.substring(value, limit).toLongOrNull()
                }
            }
        }
        if (at >= text.length || text[at] != '}') return null
        at++
        rows?.add(ResourceRow(name, md5, size, hash))
        visit(name, start, at)
        if (at >= text.length) return null
        if (text[at] == ']') break
        if (text[at] != ',') return null
        at++
        if (!text.startsWith(row, at)) return null
    }
    if (at >= text.length || text[at] != ']' || text.indexOf(marker, at) >= 0) return null
    val envelope = text.substring(0, array + marker.length) + text.substring(at)
    return GameIndex.json.parseToJsonElement(envelope).jsonObject.takeIf { it["abInfos"] is JsonArray }
}

internal fun compactList(text: String): ResourceList? {
    val rows = ArrayList<ResourceRow>()
    val root = compactRows(text, rows) { _, _, _ -> } ?: return null
    return ResourceList((root["versionId"] as? JsonPrimitive)?.contentOrNull,
        (root["manifestName"] as? JsonPrimitive)?.contentOrNull, rows)
}

/**
 * Keeps `hot_update_list.json` and `persistent_res_list.json` consistent with replaced bundles,
 * so the client does not treat them as damaged. Only `md5` and `abSize` of exact entries change;
 * every other field is kept as it was.
 */
object CheckLists {
    fun patch(fs: GameFs, paths: GamePaths, changes: Map<String, Pair<String, Long>>, index: GameIndex? = null): Int {
        if (changes.isEmpty()) return 0
        val files = fs.statMany(listOf(paths.hotUpdateList, paths.persistentResList))
        val known = index?.files
        if (known != null && files[0] == known.hot && files[1] == known.stored &&
            changes.all { (key, value) -> index.agrees(key, value.first, value.second) }) return 0
        var patched = 0
        for (entry in files) {
            val file = entry?.path ?: continue
            val text = fs.readBytes(file).toString(Charsets.UTF_8)
            val edits = compactEdits(text, changes)
            if (edits != null) {
                if (edits.isNotEmpty()) {
                    fs.writeAtomic(file) { stream ->
                        val writer = stream.bufferedWriter(Charsets.UTF_8)
                        var start = 0
                        for (edit in edits) {
                            writer.write(text, start, edit.start - start)
                            writer.write(edit.value)
                            start = edit.end
                        }
                        writer.write(text, start, text.length - start)
                        writer.flush()
                    }
                    patched += edits.size
                }
                continue
            }
            val (updated, count) = patchText(text, changes)
            if (count > 0) {
                fs.writeBytes(file, updated.toByteArray(Charsets.UTF_8))
                patched += count
            }
        }
        return patched
    }

    private data class Edit(val start: Int, val end: Int, val value: String)

    private fun updated(item: JsonObject, change: Pair<String, Long>): JsonObject? {
        if ((item["md5"] as? JsonPrimitive)?.contentOrNull.equals(change.first, true) &&
            (item["abSize"] as? JsonPrimitive)?.longOrNull == change.second) return null
        return JsonObject(item.toMutableMap().apply {
            put("md5", JsonPrimitive(change.first))
            put("abSize", JsonPrimitive(change.second))
        })
    }

    private fun compactEdits(text: String, changes: Map<String, Pair<String, Long>>): List<Edit>? {
        val edits = ArrayList<Edit>()
        val header = compactRows(text) { name, start, end ->
            val change = changes[LogicalPath.of(name).lowercase()] ?: return@compactRows
            val item = GameIndex.json.parseToJsonElement(text.substring(start, end)).jsonObject
            updated(item, change)?.let { edits += Edit(start, end, it.toString()) }
        }
        return edits.takeIf { header != null }
    }

    /**
     * [changes] maps logical bundle paths (lower case) to md5 and size. The two lists can name the
     * same bundle differently, with and without its content tag, so entries are matched by logical path.
     */
    fun patchText(text: String, changes: Map<String, Pair<String, Long>>): Pair<String, Int> {
        val bom = if (text.startsWith('\uFEFF')) "\uFEFF" else ""
        val root = GameIndex.json.parseToJsonElement(text.removePrefix(bom)) as? JsonObject ?: throw IOException("Malformed resource list")
        var count = 0
        val rewritten = buildMap<String, JsonElement> {
            for ((key, value) in root) {
                if (key == "abInfos" && value is JsonArray) {
                    put(key, JsonArray(value.map { element ->
                        val item = element as? JsonObject ?: return@map element
                        val name = (item["name"] as? JsonPrimitive)?.contentOrNull ?: return@map element
                        val change = changes[LogicalPath.of(name).lowercase()] ?: return@map element
                        updated(item, change)?.also { count++ } ?: item
                    }))
                } else {
                    put(key, value)
                }
            }
        }
        return if (count == 0) text to 0 else bom + JsonObject(rewritten).toString() to count
    }
}
