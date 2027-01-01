package org.qaqrevival.amr.library

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.qaqrevival.amr.core.newId
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater

/** A part as one text, the way the saved choices name it: `chararts/char_002_amiya.ab|art:char_002_amiya_2`. */
val PartRef.token: String get() = "$logical|$key"

fun partOf(token: String): PartRef? {
    val at = token.indexOf('|')
    return if (at <= 0 || at == token.lastIndex) null else PartRef(token.substring(0, at), token.substring(at + 1))
}

/**
 * What a preset has for some parts: a version, or the game's own when [original]. Versions tied to
 * several parts are one entry. The name, the author and the hashes stand in for a version this
 * library does not have, or no longer has.
 */
@Serializable
data class PresetItem(
    val parts: List<String>,
    val original: Boolean = false,
    /** The version's id in the library the preset was made in. */
    val version: String = "",
    val name: String = "",
    val author: String = "",
    val link: String = "",
    /** SHA-1 of the version's own file, which AMR cut out of the bundle it was imported from. */
    val file: String = "",
    /** SHA-1 of that bundle as it was imported, the same on every device. */
    val source: String = "",
)

/** A named set of choices. With [only] it changes the parts it lists and leaves the others alone. */
@Serializable
data class Preset(
    val id: String,
    val name: String,
    val note: String = "",
    val only: Boolean = false,
    val items: List<PresetItem> = emptyList(),
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
) {
    val parts: Int get() = items.sumOf { it.parts.size }

    companion object {
        /** The preset that is always there: every part has the game's own. */
        const val ORIGINAL = "original"
    }
}

@Serializable
data class PresetList(val presets: List<Preset> = emptyList())

/** What an entry of a preset is in this library: a version, the game's own (null and not [missing]), or nothing. */
class PresetEntry(val item: PresetItem, val mod: LibraryMod?) {
    val missing: Boolean get() = !item.original && mod == null
}

/** What using a preset changes. [ready] when the game has it already, as far as this library can. */
class PresetPlan(val entries: List<PresetEntry>, val use: List<String>, val drop: List<String>) {
    val missing: List<PresetEntry> = entries.filter { it.missing }
    val ready: Boolean get() = use.isEmpty() && drop.isEmpty()
}

/** Finds the versions presets name. Made once for a list of presets, since each looks up all of its entries. */
class PresetLookup(private val mods: List<LibraryMod>) {
    private val byId = mods.associateBy { it.id }
    private val byHash = HashMap<String, MutableList<LibraryMod>>()

    init {
        for (mod in mods) for (hash in setOfNotNull(mod.info.file.sha1, mod.info.from?.sha1)) {
            if (hash.isNotEmpty()) byHash.getOrPut(hash) { ArrayList(1) } += mod
        }
    }

    fun find(item: PresetItem): LibraryMod? {
        val parts = item.parts.toSet()
        fun LibraryMod.fits() = info.slots.any { it.token in parts }
        byId[item.version]?.takeIf { it.fits() || item.file.isNotEmpty() && it.info.file.sha1 == item.file }?.let { return it }
        for (hash in listOf(item.file, item.source)) {
            val found = byHash[hash.ifEmpty { continue }].orEmpty().filter { it.fits() }
            if (found.isNotEmpty()) return found.firstOrNull { it.inUse } ?: found.first()
        }
        return null
    }

    fun plan(preset: Preset): PresetPlan {
        val entries = preset.items.map { PresetEntry(it, if (it.original) null else find(it)) }
        val wanted = entries.mapNotNull { it.mod?.takeIf(LibraryMod::canUse)?.id }.distinct()
        val target = if (preset.only) {
            val cleared = entries.filter { it.item.original }.flatMapTo(HashSet()) { it.item.parts }
            val dropped = mods.filter { mod -> mod.inUse && mod.info.slots.any { it.token in cleared } }.map { it.id }
            choose(mods, wanted, dropped)
        } else choose(mods, wanted, mods.filter { it.inUse }.map { it.id })
        val now = mods.filter { it.inUse }.mapTo(HashSet()) { it.id }
        return PresetPlan(entries, target.filter { it !in now }, now.filter { it !in target })
    }
}

/** The entries for [mods], which are in use now or were picked. */
fun presetItems(mods: List<LibraryMod>): List<PresetItem> = mods.map { mod ->
    val info = mod.info
    PresetItem(
        parts = info.slots.map { it.token }, version = info.id, name = info.name, author = info.author, link = info.link,
        file = info.file.sha1, source = info.from?.sha1.orEmpty(),
    )
}.filter { it.parts.isNotEmpty() }

/**
 * The entries of a preset for [mods] only: what is in use of them, and the game's own for the
 * other parts they have versions of. Using the preset then sets those parts back as well.
 */
fun partialItems(mods: List<LibraryMod>): List<PresetItem> {
    val used = presetItems(mods.filter { it.inUse })
    val held = used.flatMapTo(HashSet()) { it.parts }
    return used + partSlots(mods).filter { it.active.isEmpty() && it.ref.token !in held }.map { PresetItem(listOf(it.ref.token), original = true) }
}

class PresetFormatException : Exception()

/**
 * Presets as a file or a line of text that AMR and Mira both read. The form is described in
 * `docs/preset-exchange.md`; it names parts and contents, never a place in either library.
 */
@OptIn(ExperimentalSerializationApi::class)
object PresetExchange {
    const val FORMAT = "arknights-preset"
    private const val VERSION = 1

    /** Starts a line of text; what follows is the file, deflated, in base64 for addresses. */
    private const val CODE = "AKP1."
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_PRESETS = 50
    private const val MAX_ITEMS = 5000
    private val code = Regex(Regex.escape(CODE) + "([A-Za-z0-9_-]{8,})")
    private val part = Regex("""[^|\\:*?"<>\u0000-\u001F]{1,200}\.ab\|(?:\*|[a-z]{2,16}:[^|\\/\u0000-\u001F]{1,120})""")
    private val sha1 = Regex("[0-9a-f]{40}")

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
        prettyPrint = true
    }
    private val compact = Json(json) { prettyPrint = false }

    @Serializable
    private data class Entry(
        val parts: List<String>, val original: Boolean = false, val name: String = "", val author: String = "",
        val link: String = "", val file: String = "", val source: String = "",
    )

    @Serializable
    private data class Saved(val name: String, val note: String = "", val only: Boolean = false, val items: List<Entry> = emptyList())

    @Serializable
    private data class Document(
        @EncodeDefault val format: String = FORMAT, @EncodeDefault val version: Int = VERSION,
        val app: String = "", val time: String = "", val presets: List<Saved> = emptyList(),
    )

    private fun document(presets: List<Preset>, app: String, time: String) = Document(app = app, time = time, presets = presets.map { preset ->
        Saved(preset.name, preset.note, preset.only, preset.items.map { Entry(it.parts, it.original, it.name, it.author, it.link, it.file, it.source) })
    })

    fun file(presets: List<Preset>, app: String, time: String): String =
        json.encodeToString(Document.serializer(), document(presets, app, time))

    fun code(presets: List<Preset>): String {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        deflater.setInput(compact.encodeToString(Document.serializer(), document(presets, "", "")).toByteArray())
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
        deflater.end()
        return CODE + Base64.getUrlEncoder().withoutPadding().encodeToString(out.toByteArray())
    }

    /** Reads the file, or the first code found anywhere in [text], as presets of this library's own. */
    fun read(text: String, now: Long = System.currentTimeMillis()): List<Preset> = try {
        val body = code.find(text)?.let { inflate(it.groupValues[1]) } ?: text.trim().removePrefix("\uFEFF")
        if (body.length > MAX_BYTES) throw PresetFormatException()
        val document = json.decodeFromString(Document.serializer(), body)
        if (document.format != FORMAT || document.version < 1 || document.presets.isEmpty() || document.presets.size > MAX_PRESETS) throw PresetFormatException()
        document.presets.map { saved ->
            if (saved.items.size > MAX_ITEMS) throw PresetFormatException()
            Preset(newId(), line(saved.name, 60).ifEmpty { throw PresetFormatException() }, saved.note.trim().take(1000), saved.only,
                saved.items.mapNotNull(::item), now, now)
        }
    } catch (e: PresetFormatException) {
        throw e
    } catch (_: Exception) {
        throw PresetFormatException()
    }

    private fun item(entry: Entry): PresetItem? {
        val parts = entry.parts.map { it.trim() }.filter(part::matches).map { token -> token.substringBefore('|').lowercase() + "|" + token.substringAfter('|') }.distinct()
        if (parts.isEmpty()) return null
        if (entry.original) return PresetItem(parts, original = true)
        fun hash(value: String) = value.lowercase().takeIf(sha1::matches).orEmpty()
        return PresetItem(parts, name = line(entry.name, 120), author = line(entry.author, 60),
            link = pageLink(entry.link).orEmpty(), file = hash(entry.file), source = hash(entry.source))
    }

    private fun line(text: String, limit: Int) = text.filter { it >= ' ' }.trim().take(limit)

    private fun inflate(text: String): String {
        val inflater = Inflater(true)
        try {
            inflater.setInput(Base64.getUrlDecoder().decode(text))
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (!inflater.finished()) {
                val n = inflater.inflate(buffer)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) throw PresetFormatException()
                out.write(buffer, 0, n)
                if (out.size() > MAX_BYTES) throw PresetFormatException()
            }
            return out.toString("UTF-8")
        } finally {
            inflater.end()
        }
    }
}

/** The address of a web page, or null for anything else someone may have put in its place. */
fun pageLink(text: String): String? {
    val link = text.trim()
    if (link.length > 500 || !link.startsWith("https://", true) && !link.startsWith("http://", true)) return null
    return link.takeIf { runCatching { !java.net.URI(it).host.isNullOrEmpty() }.getOrDefault(false) }
}
