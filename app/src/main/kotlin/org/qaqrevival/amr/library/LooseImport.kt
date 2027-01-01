package org.qaqrevival.amr.library

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import org.qaqrevival.amr.R
import org.qaqrevival.amr.core.bundleWorkLock
import org.qaqrevival.amr.core.reason
import org.qaqrevival.amr.engine.GameSession
import org.qaqrevival.amr.engine.Progress
import org.qaqrevival.amr.unity.ark.LogicalPath
import org.qaqrevival.amr.unity.audio.SoundFile
import org.qaqrevival.amr.unity.bundle.BundleFile
import org.qaqrevival.amr.unity.io.FormatReason
import org.qaqrevival.amr.unity.io.UnityFormatException
import org.qaqrevival.amr.unity.merge.BundleMerger
import org.qaqrevival.amr.unity.merge.EmipPackage
import org.qaqrevival.amr.unity.merge.LooseArtwork
import org.qaqrevival.amr.unity.merge.ModelPatch
import org.qaqrevival.amr.unity.merge.SoundPatch
import org.qaqrevival.amr.unity.spine.SpineAtlas
import org.qaqrevival.amr.work.TargetQuestion
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext

/**
 * Pictures, models, recordings and object packages without a bundle around them. Each is put into
 * a copy of the game's own bundle it belongs to, found by the names the game uses, and that copy
 * is then kept like an imported bundle.
 */
internal class LooseImport(
    private val importer: ModImporter, private val unit: Staged, private val base: File,
    private val game: GameSession?, private val progress: Progress, private val session: ModImporter.Session,
) {
    private fun t(id: Int, vararg args: Any) = importer.t(id, *args)

    private suspend inline fun guarded(label: String, block: () -> Unit) {
        coroutineContext.ensureActive()
        try {
            block()
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            importer.warn(label, e)
            session.failures += t(R.string.item_detail, label, importer.texts.reason(e))
        }
    }

    suspend fun run(files: List<File>) {
        val packages = files.filter { it.extension.equals(LooseFiles.EMIP, true) }
        val sounds = files.filter(LooseFiles::isSound)
        val atlases = files.filter(LooseFiles::isAtlas)
        val pictures = files.filter { it.extension.equals("png", true) }
        if (packages.isEmpty() && sounds.isEmpty() && atlases.isEmpty() && pictures.isEmpty()) return
        val game = game ?: throw IOException(t(R.string.png_needs_game))
        for (file in packages) guarded(file.name) { emip(file, game) }
        if (sounds.isNotEmpty()) sounds(sounds, files, game)
        val used = HashSet<File>()
        for (atlas in atlases) guarded(atlas.name) { used += model(atlas, files, game) }
        artwork(files.filter { it !in used }, game)
    }

    // ---- choosing among places ---------------------------------------------------------------------

    /** Names of the folders around [file], the pack's own name and the ids of operators any of them names. */
    private fun surroundings(file: File): Set<String> {
        val names = file.parentFile!!.relativeTo(base).invariantSeparatorsPath.split('/').filter { it.isNotEmpty() } + unit.sourceName.substringBeforeLast('.') +
            unit.root.nameWithoutExtension + unit.inner.split('/').filter { it.isNotEmpty() }.map { it.substringBeforeLast('.') }
        val lower = names.map { it.lowercase() }
        return lower.toSet() + lower.flatMap { LogicalPath.characterIds(it) } +
            names.flatMap { name -> importer.operators.filter { it.name.length > 1 && it.name in name || it.en.length > 2 && it.en.equals(name, true) }.map { it.id.lowercase() } }
    }

    /** How many folders on the way to the asset the user's folders name too. */
    private fun closeness(around: Set<String>, asset: GameNames.Asset) = asset.folders.count { folder ->
        folder in around
    }

    private suspend fun ask(files: List<String>, options: List<String>, several: Boolean, own: Boolean = false): List<String> {
        progress.update(t(R.string.import_review_waiting), 0, 0)
        return session.choose(TargetQuestion(files, options, several, own)).sorted().mapNotNull(options::getOrNull)
    }

    // ---- pictures ------------------------------------------------------------------------------------

    private suspend fun artwork(files: List<File>, game: GameSession) {
        val pages = LinkedHashMap<String, MutableList<LooseArtwork.Input>>()
        val names = HashMap<String, LinkedHashMap<String, File>>()
        fun add(logical: String, input: LooseArtwork.Input, file: File) {
            pages.getOrPut(logical) { mutableListOf() } += input
            names.getOrPut(logical) { LinkedHashMap() }[input.key] = file
        }
        // Pictures of operators have names of their own that tell stage, crop and direction apart.
        val layouts = HashMap<String, Set<String>>()
        val rest = ArrayList<File>()
        for (folder in files.groupBy { it.parentFile }.values) {
            val groups = folder.filter { LoosePng.key(it) != null }.groupBy { LoosePng.key(it)!! }
            rest += folder.filter { it.extension.equals("png", true) && LoosePng.key(it) == null }
            for ((key, group) in groups) {
                progress.update(t(R.string.import_step_analyze, key), 0, 0)
                val logical = LooseArtwork.candidates(key).filter { game.index.resolve(it) != null }.filter { path ->
                    key in layouts.getOrPut(path) {
                        runCatching { LooseArtwork.available(BundleFile.read(importer.original(game, path)) { _, flags -> flags and 4 == 0 }, path) }
                            .getOrElse { if (it is CancellationException) throw it else emptySet() }
                    }
                }.singleOrNull()
                val png = group.filter { it.extension.equals("png", true) }
                if (logical != null) guarded(key) { add(logical, LoosePng.group(key, group, importer.pixels), png.single(LoosePng::isColor)) }
                else rest += png
            }
        }
        named(rest, game, ::add)
        for ((logical, inputs) in pages) {
            val shown = names.getValue(logical)
            guarded(shown.values.joinToString { it.name }) {
                bundleWorkLock.withLock {
                    val prepared = BundleMerger.prepareArtwork(BundleFile.read(importer.original(game, logical)), logical, inputs, importer.codec) { key, reason ->
                        val file = shown.remove(key)
                        importer.warn(file?.name ?: key, reason)
                        session.failures += t(R.string.item_detail, file?.name ?: key, importer.texts.reason(reason))
                    }
                    if (shown.isEmpty()) return@withLock
                    val label = shown.values.joinToString { it.name }
                    if (prepared == null) session.duplicates += t(R.string.warning_no_change, label)
                    else importer.store(unit, label, shown.values.first(), logical, prepared.bytes, game, session,
                        textures = prepared.textures.takeIf { prepared.transferable })
                }
            }
        }
    }

    /** Pictures under the names of the game's own textures and sprites: story portraits and pictures, name cards, backgrounds, enemies. */
    private suspend fun named(files: List<File>, game: GameSession, add: (String, LooseArtwork.Input, File) -> Unit) {
        val colours = files.filter { !LooseArtwork.isMask(it.nameWithoutExtension) }
        if (colours.isEmpty()) return
        progress.update(t(R.string.import_step_scan, ""), 0, 0)
        val assets = session.names.find(game, colours.flatMapTo(HashSet()) { variants(it.nameWithoutExtension) }).groupBy { it.stem }
        val unknown = ArrayList<File>()
        var matched = 0
        for (file in colours) guarded(file.name) {
            val name = file.nameWithoutExtension
            val found = variants(name).firstNotNullOfOrNull { assets[it] }.orEmpty().distinctBy { it.bundle }
            val installed = game.originals.available(found.mapNotNull { game.index.resolve(it.bundle) }).mapTo(HashSet()) { it.logical.lowercase() }
            val present = found.filter { it.bundle in installed }
            if (present.isEmpty()) {
                if (found.isNotEmpty()) throw IOException(t(R.string.import_original_missing, found.first().bundle))
                unknown += file
                return@guarded
            }
            val around = surroundings(file)
            val best = present.maxOf { closeness(around, it) }
            val close = present.filter { closeness(around, it) == best }.map { it.bundle }
            val targets = when {
                close.size == 1 -> close
                close.size <= MOST_OPTIONS -> ask(listOf(file.name), close, several = false)
                else -> throw IOException(t(R.string.import_ambiguous, name, close.first().substringBeforeLast('/').substringAfterLast('/')))
            }
            if (targets.isEmpty()) {
                session.failures += t(R.string.item_detail, file.name, t(R.string.import_left_out))
                return@guarded
            }
            matched++
            val mask = files.filter { it.parentFile == file.parentFile && it != file && LooseArtwork.isMask(it.nameWithoutExtension) &&
                LooseArtwork.unmasked(it.nameWithoutExtension) == LooseArtwork.unmasked(name) }
            for (logical in targets) add(logical, LooseArtwork.Input(name, { importer.pixels(file) }, mask.singleOrNull()?.let { { importer.pixels(it) } }, named = true), file)
        }
        // Next to pictures the game knows, one it does not is what the pack looks like.
        if (matched == 0 && session.count == 0 || unknown.any { LoosePng.key(it) != null }) for (file in unknown) {
            if (matched > 0 && LoosePng.key(file) == null) continue
            session.failures += t(R.string.png_target, file.nameWithoutExtension)
        }
    }

    /** The names an asset may have that holds a texture called [name], the likeliest first. */
    private fun variants(name: String): List<String> {
        val lower = name.lowercase()
        // `avg_4178_alanna_1#3$1` is a face of the portrait `avg_4178_alanna_1`; page two of a model ends in `_2`.
        val portrait = lower.substringBefore('$')
        return listOf(lower, portrait, portrait.substringBefore('#'), lower.replace(PAGE, "")).distinct()
    }

    // ---- models --------------------------------------------------------------------------------------

    /** Returns the pictures taken for the model; none when it is the game's own and only its pictures may differ. */
    private suspend fun model(atlas: File, files: List<File>, game: GameSession): Set<File> {
        val siblings = files.filter { it.parentFile == atlas.parentFile }
        val stem = atlas.name.replace(ATLAS, "")
        progress.update(t(R.string.import_step_analyze, atlas.name), 0, 0)
        val skeleton = siblings.filter { it.name.replace(SKELETON, "").equals(stem, true) && SKELETON.containsMatchIn(it.name) }.singleOrNull()
            ?: throw IOException(t(R.string.import_no_skeleton, stem))
        if (maxOf(skeleton.length(), atlas.length()) > 32L * 1024 * 1024) throw UnityFormatException("Spine data too large", reason = FormatReason.MEMORY)
        val text = atlas.readBytes()
        val taken = HashSet<File>()
        fun picture(name: String): File? = siblings.firstOrNull { it.name.equals("$name.png", true) }
        val pages = SpineAtlas.parse(text.decodeToString().removePrefix("\uFEFF")).pages.map { page ->
            val name = page.name.substringBeforeLast('.')
            val colour = picture(name) ?: throw IOException(t(R.string.import_no_page, "$name.png"))
            val mask = listOf("[alpha]", "[alphe]", "_alpha").firstNotNullOfOrNull { picture(name + it) }
            taken += listOfNotNull(colour, mask)
            Pair({ importer.pixels(colour) }, mask?.let { { importer.pixels(it) } })
        }
        // The two sides of a battle model are called the same in the game; exports keep them in folders of their own.
        val side = atlas.parentFile!!.name.lowercase().let { folder ->
            when {
                folder == "front" || "正面" in folder -> "front_"
                folder == "back" || "背面" in folder -> "back_"
                else -> ""
            }
        }
        val key = if (side.isNotEmpty() && listOf("front_", "back_", "build_").none { stem.startsWith(it, true) }) side + stem else stem
        val patch = ModelPatch(key, skeleton.readBytes(), text, pages)
        val bare = LooseArtwork.normalize(stem)
        val fixed = LooseArtwork.candidates(bare).filter { game.index.resolve(it) != null }
        val named = session.names.find(game, variants(stem).toSet() + variants(bare)).map { it.bundle }.distinct()
        val around = surroundings(atlas)
        val candidates = (if (bare.startsWith("dyn_") || fixed.isEmpty()) named else fixed + named).distinct()
            .sortedByDescending { path -> path.removeSuffix(".ab").split('/').count { it in around } }.take(6)
        var last: Exception = IOException(t(R.string.png_target, stem))
        for (logical in candidates) try {
            bundleWorkLock.withLock {
                val built = patch.apply(BundleFile.read(importer.original(game, logical)), logical, importer.codec) ?: return emptySet()
                importer.store(unit, "$stem.skel", skeleton, logical, built.bytes, game, session)
            }
            return taken + siblings.filter { it == skeleton || it == atlas }
        } catch (e: UnityFormatException) {
            // Another bundle may hold the model by this name.
            if (e.reason != FormatReason.NO_TARGET) throw e
            last = e
        }
        throw last
    }

    // ---- recordings -----------------------------------------------------------------------------------

    private class Clip(val name: String, val file: File)

    private suspend fun sounds(sounds: List<File>, files: List<File>, game: GameSession) {
        progress.update(t(R.string.import_step_scan, ""), 0, 0)
        val clips = sounds.map { file ->
            val stem = file.nameWithoutExtension.lowercase()
            // Voice lines are numbered: `001.wav` is the clip `CN_001`.
            Clip(if (stem.toIntOrNull() != null) "cn_" + stem.padStart(3, '0') else stem, file)
        }
        val assets = session.names.find(game, clips.mapTo(HashSet()) { it.name }).filter { "/audio/" in it.path.lowercase() }.groupBy { it.stem }
        val installed = game.originals.available(assets.values.flatten().mapTo(HashSet()) { it.bundle }.mapNotNull(game.index::resolve))
            .mapTo(HashSet()) { it.logical.lowercase() }
        val plan = LinkedHashMap<String, LinkedHashMap<String, File>>()
        for ((folder, group) in clips.groupBy { it.file.parentFile!! }) guarded(folder.name.ifEmpty { unit.sourceName }) {
            val (lines, others) = group.partition { clip -> assets[clip.name].orEmpty().any { ContentTypes.classify(it.bundle) == ContentTypes.VOICE } }
            if (lines.isNotEmpty()) for (bundle in voice(folder, lines, files, assets, installed)) {
                val target = plan.getOrPut(bundle) { LinkedHashMap() }
                for (clip in lines) target.putIfAbsent(clip.name, clip.file)
            }
            for (clip in others) guarded(clip.file.name) {
                val found = assets[clip.name].orEmpty().distinctBy { it.bundle }
                val present = found.filter { it.bundle in installed }
                if (present.isEmpty()) throw if (found.isEmpty()) IOException(t(R.string.import_no_sound, clip.file.nameWithoutExtension))
                    else IOException(t(R.string.import_original_missing, found.first().bundle))
                val around = surroundings(clip.file)
                val best = present.maxOf { closeness(around, it) }
                val close = present.filter { closeness(around, it) == best }.map { it.bundle }
                val chosen = if (close.size == 1) close else ask(listOf(clip.file.name), close.take(MOST_OPTIONS), several = false)
                if (chosen.isEmpty()) session.failures += t(R.string.item_detail, clip.file.name, t(R.string.import_left_out))
                for (bundle in chosen) plan.getOrPut(bundle) { LinkedHashMap() }.putIfAbsent(clip.name, clip.file)
            }
        }
        for ((logical, recordings) in plan) guarded(logical.substringAfterLast('/')) {
            progress.update(t(R.string.import_step_analyze, logical.substringAfterLast('/')), 0, 0)
            val read = HashMap<String, SoundFile>()
            for ((name, file) in recordings) guarded(file.name) {
                if (file.length() > 128L * 1024 * 1024) throw UnityFormatException("Sound too large", reason = FormatReason.MEMORY)
                read[name] = SoundFile.read(file.readBytes())
            }
            if (read.isNotEmpty()) keep(logical, read, recordings.values.first(), game)
        }
    }

    private suspend fun keep(logical: String, sounds: Map<String, SoundFile>, file: File, game: GameSession) = bundleWorkLock.withLock {
        val (bytes, _) = SoundPatch.apply(BundleFile.read(importer.original(game, logical)), sounds)
            ?: throw UnityFormatException("No clip of these names in $logical", reason = FormatReason.NO_TARGET)
        importer.store(unit, logical.substringAfterLast('/'), file, logical, bytes, game, session)
    }

    /** The voice bundles a folder of numbered lines is for: one operator, in each of the languages chosen. */
    private suspend fun voice(
        folder: File, lines: List<Clip>, files: List<File>, assets: Map<String, List<GameNames.Asset>>, installed: Set<String>,
    ): List<String> {
        // Converted packs say it in a file: `character = char_…`, `voice_group = voice_cn`.
        val ini = files.filter { it.name.equals("mod.ini", true) && folder.path.startsWith(it.parentFile!!.path) }
            .maxByOrNull { it.path.length }?.takeIf { it.length() < 256 * 1024 }?.readText().orEmpty()
        val around = surroundings(lines.first().file) + listOfNotNull(CHARACTER.find(ini)?.groupValues?.get(1)?.lowercase())
        val language = VOICE_GROUP.find(ini)?.groupValues?.get(1)?.lowercase() ?: around.firstOrNull { it == "voice" || it.startsWith("voice_") }
        val counts = HashMap<String, Int>()
        for (line in lines) for (asset in assets[line.name].orEmpty().distinctBy { it.bundle })
            if (ContentTypes.classify(asset.bundle) == ContentTypes.VOICE) counts.merge(asset.bundle, 1, Int::plus)
        val ids = around.filter { it.startsWith("char_") }
        val named = counts.keys.filter { bundle -> val stem = stem(bundle); ids.any { stem == it } }
            .ifEmpty { counts.keys.filter { bundle -> val stem = stem(bundle); ids.any { stem.startsWith(it + "_") } || stem in around } }
        if (named.isEmpty()) throw IOException(t(R.string.import_no_operator, lines.first().file.name))
        val present = named.filter { it in installed }
        if (present.isEmpty()) throw IOException(t(R.string.import_original_missing, named.first()))
        // Of several forms the one that has the most of these lines.
        val most = present.maxOf { counts.getValue(it) }
        val options = present.filter { counts.getValue(it) == most }.sorted()
        options.filter { ContentTypes.voiceFolder(it) == language }.takeIf { it.size == 1 }?.let { return it }
        return if (options.size == 1) options else ask(listOf(unit.sourceName), options, several = true)
    }

    private fun stem(bundle: String) = bundle.substringAfterLast('/').removeSuffix(".ab")

    /** True once the recordings of [found] are kept for the languages the user chose instead of its own. */
    suspend fun forAnotherLanguage(found: ModImporter.Found, logical: String): Boolean {
        val game = game ?: return false
        val options = languages(game, logical)
        val chosen = ask(listOf(found.file.name, logical), options, several = true, own = true)
        if (chosen.isEmpty()) return false
        val all = bundleWorkLock.withLock { SoundPatch.clips(BundleFile.read(found.file)) }
        // What is still in the game's own format is the original recording of the other language.
        val replaced = all.filterValues { !org.qaqrevival.amr.unity.audio.Fsb5.isFsb5(it) }.ifEmpty { all }
        val sounds = replaced.mapNotNull { (name, data) -> runCatching { name to SoundFile.read(data) }.getOrNull() }.toMap()
        if (sounds.isEmpty()) return false
        for (target in chosen) guarded(target) { keep(target, sounds, found.file, game) }
        return true
    }

    // ---- packages ---------------------------------------------------------------------------------------

    private suspend fun emip(file: File, game: GameSession) {
        progress.update(t(R.string.import_step_analyze, file.name), 0, 0)
        val content = EmipPackage.read(file)
        val about = listOf(content.author.trim().let { if (it.isEmpty()) "" else "Author: $it" }, content.description.trim()).filter { it.isNotEmpty() }.joinToString("\n")
        for (target in content.targets) {
            val label = target.path.replace('\\', '/').substringAfterLast('/')
            guarded(label) {
                val info = game.index.match(target.path) ?: throw UnityFormatException("No game file for $label", reason = FormatReason.NO_TARGET)
                bundleWorkLock.withLock {
                    val bytes = content.apply(BundleFile.read(importer.original(game, info.logical)), target)
                    if (bytes == null) session.duplicates += t(R.string.warning_no_change, label)
                    else importer.store(unit, "${file.name} / $label", file, info.logical, bytes, game, session, description = about)
                }
            }
        }
    }

    companion object {
        /** More places than this are not a question anyone can answer. */
        private const val MOST_OPTIONS = 8
        private val PAGE = Regex("""_\d+$""")
        private val ATLAS = Regex("""(?i)\.atlas(\.(txt|bytes))?$""")
        private val SKELETON = Regex("""(?i)\.(skel|json)(\.(txt|bytes))?$""")
        private val CHARACTER = Regex("""(?im)^[\s\uFEFF]*character\s*=\s*(char_\d+_[0-9a-z_]+)""")
        private val VOICE_GROUP = Regex("""(?im)^[\s\uFEFF]*voice_group\s*=\s*([0-9a-z_]+)""")

        /** Voice bundles of the same operator this phone has, when it does not have [logical]; empty otherwise. */
        fun languages(game: GameSession, logical: String): List<String> {
            if (ContentTypes.classify(logical) != ContentTypes.VOICE) return emptyList()
            val info = game.index.resolve(logical)
            if (info != null && game.originals.has(info)) return emptyList()
            val folder = ContentTypes.voiceFolder(logical) ?: return emptyList()
            val name = logical.lowercase().substringAfterLast('/')
            val siblings = game.index.withFileName(name).filter { ContentTypes.voiceFolder(it.logical).let { other -> other != null && other != folder } }
            return game.originals.available(siblings).map { it.logical.lowercase() }.sorted()
        }
    }
}
