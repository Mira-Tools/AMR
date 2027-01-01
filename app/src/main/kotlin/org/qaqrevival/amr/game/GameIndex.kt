package org.qaqrevival.amr.game

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import org.qaqrevival.amr.privileged.GameFs
import org.qaqrevival.amr.privileged.RemoteEntry
import org.qaqrevival.amr.privileged.readSized
import org.qaqrevival.amr.unity.ark.LogicalPath
import java.util.zip.ZipFile

/**
 * One bundle listed by `hot_update_list.json`.
 *
 * @param stored its file name under `Bundles/`. A file downloaded before names carried a content
 *   tag keeps the old name on disk while the list already names it with the tag;
 *   `persistent_res_list.json` records the name it is stored under.
 * @param storedMd5 checksum that list gives for the stored file, which can be a version behind [md5].
 */
data class AbInfo(
    val name: String, val md5: String, val size: Long, val stored: String = name, val storedMd5: String = md5,
    /** Installed byte count only when both game lists identify the same content revision. */
    val sameRevisionSize: Long? = null,
    /** The game's revision tag survives checklist edits, unlike md5 and abSize. */
    val revision: String? = null,
    val pendingDownload: Boolean = false,
) {
    /** Whether [digest] is a checksum the game itself has on record for this bundle. */
    fun lists(digest: String): Boolean = digest.equals(md5, true) || digest.equals(storedMd5, true)

    val logical: String get() = LogicalPath.of(name)
}

internal data class ListFiles(val hot: RemoteEntry, val stored: RemoteEntry?)

/** What the game says it has: the resource version and every bundle with its checksum. */
class GameIndex(
    val versionId: String,
    val manifestName: String?,
    private val byLogical: Map<String, AbInfo>,
    /** Read-only metadata, deliberately kept out of mod matching and apply targets. */
    val dataFiles: Map<String, AbInfo> = emptyMap(),
) {
    internal var files: ListFiles? = null
        private set
    private var differentRows: Set<String> = emptySet()

    /** Only skip a write when both lists already agree with this exact output. */
    internal fun agrees(key: String, md5: String, size: Long): Boolean {
        val info = byLogical[key] ?: return false
        return key !in differentRows && info.size == size && info.md5.equals(md5, true)
    }

    val size: Int get() = byLogical.size
    val all: Collection<AbInfo> get() = byLogical.values
    internal val logicalPaths: Set<String> get() = byLogical.keys

    private val byFileName: Map<String, List<AbInfo>> by lazy {
        byLogical.entries.groupBy({ it.key.substringAfterLast('/') }, { it.value })
    }

    fun resolve(logical: String): AbInfo? = byLogical[logical] ?: byLogical[LogicalPath.of(logical).lowercase()]

    /** Only a populated list can establish absence. APK-only and undownloaded bundles still count. */
    fun excludes(logical: String?): Boolean = logical != null && size > 0 && resolve(logical) == null

    fun withFileName(fileName: String): List<AbInfo> = byFileName[LogicalPath.of(fileName).lowercase()].orEmpty()

    private fun operatorFolder(path: String): String? = when (val folder = path.substringBeforeLast('/', "").substringAfterLast('/')) {
        "chararts", "skinpack", "charpack", "npcpack", "dynchars" -> folder
        else -> null
    }

    /** A wrapper directory can be discarded. A vanished skinpack must never
     * become a same-named chararts bundle just because it is the last candidate. */
    fun match(relativePath: String, bound: String? = null): AbInfo? {
        val normalized = LogicalPath.of(relativePath).lowercase()
        val folder = bound?.let { operatorFolder(LogicalPath.of(it).lowercase()) } ?: operatorFolder(normalized)
        var suffix = normalized
        while (true) {
            byLogical[suffix]?.let { return it.takeIf { folder == null || folder == operatorFolder(suffix) } }
            val slash = suffix.indexOf('/')
            if (slash < 0) break
            suffix = suffix.substring(slash + 1)
        }
        val names = withFileName(suffix)
        val candidates = if (folder == null) names else names.filter { operatorFolder(it.logical.lowercase()) == folder }
        if (candidates.size == 1) return candidates.single()
        if (candidates.isEmpty()) return null
        val segments = normalized.split('/')
        val scored = candidates.map { info ->
            val other = info.logical.lowercase().split('/')
            var common = 0
            while (common < minOf(segments.size, other.size) && segments[segments.size - 1 - common] == other[other.size - 1 - common]) common++
            info to common
        }.sortedByDescending { it.second }
        return if (scored.size > 1 && scored[0].second == scored[1].second) null else scored.first().first
    }

    companion object {
        val json = Json { ignoreUnknownKeys = true; isLenient = true }

        internal fun load(fs: GameFs, files: ListFiles): GameIndex {
            fun read(file: RemoteEntry) = readList(fs.readBytes(file.path).decodeToString().removePrefix("\uFEFF"))
            return fromLists(read(files.hot), files) { files.stored?.let(::read) }
        }

        private fun readList(text: String): ResourceList = try {
            compactList(text) ?: json.decodeFromString(ResourceList.serializer(), text)
        } catch (_: SerializationException) {
            // Keep accepting older lists containing non-object rows or unparseable optional sizes.
            val root = json.parseToJsonElement(text).jsonObject
            fun JsonObject.field(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
            ResourceList(root.field("versionId"), root.field("manifestName"),
                root["abInfos"]?.jsonArray.orEmpty().mapNotNull { element ->
                    val row = element as? JsonObject ?: return@mapNotNull null
                    ResourceRow(row.field("name"), row.field("md5"), (row["abSize"] as? JsonPrimitive)?.longOrNull, row.field("hash"))
                })
        }

        /**
         * @param persistent text of `persistent_res_list.json`, which tells what downloaded
         *   bundles are called on disk; without it every bundle is taken to be stored under its listed name.
         */
        fun parse(text: String, persistent: String? = null): GameIndex =
            fromLists(readList(text.removePrefix("\uFEFF")), null) {
                persistent?.let { readList(it.removePrefix("\uFEFF")) }
            }

        private fun fromLists(root: ResourceList, files: ListFiles?, persistent: () -> ResourceList?): GameIndex {
            val different = hashSetOf<String>()
            val version = root.versionId.orEmpty()
            val manifest = root.manifestName
            val entries = HashMap<String, AbInfo>(root.abInfos.size * 4 / 3 + 1)
            root.abInfos.forEach { item ->
                val name = item?.name ?: return@forEach
                if (!name.endsWith(".ab", true) && !name.endsWith(".bin", true) && name != manifest) return@forEach
                val info = AbInfo(name, item.md5.orEmpty(), item.abSize ?: 0L, revision = item.hash?.takeIf { it.isNotBlank() })
                val key = info.logical.lowercase()
                if (entries.put(key, info) != null) different += key
            }
            val stored = runCatching { persistent()?.abInfos }.getOrNull()
            if (stored != null) {
                stored.forEach { item ->
                    val name = item?.name ?: return@forEach
                    val key = LogicalPath.of(name).lowercase()
                    val listed = entries[key] ?: return@forEach
                    val comparable = listed.revision != null && !item.hash.isNullOrBlank()
                    val sameRevision = comparable && listed.revision == item.hash
                    // A new distribution tag can still describe identical installed bytes.
                    // Compare real list fields before falling back to the hot list's MD5.
                    val sameFile = listed.size > 0 && listed.size == item.abSize &&
                        listed.md5.isNotBlank() && listed.md5.equals(item.md5, true)
                    if (!sameFile) different += key
                    val pending = comparable && !sameRevision && !sameFile
                    val storedMd5 = item.md5 ?: listed.md5
                    val sameRevisionSize = if (sameRevision && (key.startsWith("skinpack/") || key.startsWith("chararts/"))) item.abSize else null
                    if (name == listed.stored && storedMd5 == listed.storedMd5 && sameRevisionSize == listed.sameRevisionSize && pending == listed.pendingDownload) return@forEach
                    entries[key] = listed.copy(
                        stored = name,
                        storedMd5 = storedMd5,
                        sameRevisionSize = sameRevisionSize,
                        pendingDownload = pending,
                    )
                }
            }
            val data = entries.filterKeys { !it.endsWith(".ab") }
            data.keys.forEach(entries::remove)
            return GameIndex(version, manifest, entries, data).also {
                it.differentRows = different
                if (files?.stored == null || stored != null) it.files = files
            }
        }
    }
}

/** Reads original bundles: the downloaded copy first, then the one shipped in the APK. */
class OriginalSource private constructor(
    private val fs: GameFs, private val paths: GamePaths, private val apkPath: String?,
    private val entries: Lazy<Set<String>?>,
) {
    constructor(fs: GameFs, paths: GamePaths, apkPath: String?) : this(fs, paths, apkPath, lazy {
        apkPath ?: return@lazy emptySet()
        runCatching {
            ZipFile(apkPath).use { zip ->
                zip.entries().asSequence().map { it.name }.filter { it.startsWith(paths.apkBundlePrefix) }.toSet()
            }
        }.getOrNull()
    })

    /** Reuse only the immutable APK directory. Always use the current access provider for downloads. */
    internal fun reconnect(next: GameFs): OriginalSource =
        if (entries.isInitialized() && entries.value == null) OriginalSource(next, paths, apkPath)
        else OriginalSource(next, paths, apkPath, entries)

    private val apkEntries: Set<String> get() = entries.value.orEmpty()

    fun persistentPath(info: AbInfo): String = paths.bundle(info.stored)

    fun read(info: AbInfo): ByteArray? {
        val path = persistentPath(info)
        if (fs.exists(path)) return fs.readBytes(path)
        return readFromApk(info.name)
    }

    /** Whether the game has [info] at all: downloaded, or shipped in the APK. Language packs not downloaded are neither. */
    fun has(info: AbInfo): Boolean = fs.exists(persistentPath(info)) || apkEntries.contains(paths.apkBundlePrefix + info.name)

    fun available(infos: List<AbInfo>): List<AbInfo> {
        val downloaded = fs.statMany(infos.map(::persistentPath))
        return infos.filterIndexed { i, info -> downloaded[i] != null || paths.apkBundlePrefix + info.name in apkEntries }
    }

    /** A download shadows the APK entry. Checking the directory never inflates a bundle. */
    fun apkOnly(info: AbInfo): Boolean =
        paths.apkBundlePrefix + info.name in apkEntries && !fs.exists(persistentPath(info))

    fun readFromApk(physical: String): ByteArray? {
        return shipped(apkPath ?: return null, paths, physical)
    }

    companion object {
        /** A bundle as the client's package [apk] carries it. Anyone may read that, without access to the game's data. */
        fun shipped(apk: String, paths: GamePaths, physical: String): ByteArray? = runCatching {
            ZipFile(apk).use { zip ->
                val entry = zip.getEntry(paths.apkBundlePrefix + physical) ?: return@use null
                zip.getInputStream(entry).use { it.readSized(entry.size) }
            }
        }.getOrNull()
    }
}
