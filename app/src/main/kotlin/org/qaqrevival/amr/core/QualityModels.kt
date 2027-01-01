package org.qaqrevival.amr.core

import org.qaqrevival.amr.library.ContentTypes
import org.qaqrevival.amr.catalog.StoryPortraits
import org.qaqrevival.amr.unity.ark.LogicalPath

private fun owners(path: String) = if (path.startsWith("avg/characters/", true))
    LogicalPath.characterIds(path) + setOfNotNull(StoryPortraits.operatorId(path))
else LogicalPath.characterIds(path)

/** An empty scope means the master switch. Store only the user's exceptions, never
 * the effective value inherited from a parent. Part keys are stable across AB updates. */
data class QualityScope(
    val operators: Set<String> = emptySet(),
    val logical: String? = null,
    val part: String? = null,
) {
    val global get() = operators.isEmpty() && logical == null
    val token get() = "${logical?.lowercase()}|${part ?: "*"}"
    fun matches(path: String) = when {
        logical != null -> logical.equals(path, true)
        operators.isNotEmpty() -> owners(path).any { it in operators }
        else -> true
    }
}

/**
 * What is enlarged. The closest word counts: that on a part, then on its bundle, its operator, and the master switch for
 * all that was never spoken of. Only what differs from the level above is kept, so moving that one never rewrites these.
 */
data class ArtworkQuality(
    /** Off until it is asked for: a model takes its time over every page. */
    val enabled: Boolean = false,
    val disabledOperators: Set<String> = emptySet(),
    val disabledParts: Set<String> = emptySet(),
    val enabledOperators: Set<String> = emptySet(),
    val enabledParts: Set<String> = emptySet(),
) {
    /** Anything at all. */
    val any: Boolean get() = enabled || enabledOperators.isNotEmpty() || enabledParts.isNotEmpty()

    /** What was said of [scope] itself; null when it goes with the level above. */
    private fun own(scope: QualityScope): Boolean? = when {
        scope.global -> enabled
        scope.operators.isNotEmpty() -> if (scope.operators.any { it in disabledOperators }) false else true.takeIf { scope.operators.any { it in enabledOperators } }
        else -> if (scope.token in disabledParts) false else true.takeIf { scope.token in enabledParts }
    }

    private fun inherited(scope: QualityScope): Boolean = when {
        scope.logical == null -> enabled
        scope.part != null -> active(QualityScope(logical = scope.logical))
        else -> owners(scope.logical).let { if (it.isEmpty()) enabled else active(QualityScope(operators = it)) }
    }

    fun active(scope: QualityScope): Boolean = own(scope) ?: inherited(scope)

    /** Switched on by itself, whatever the levels above say. */
    fun ownOn(scope: QualityScope): Boolean = !scope.global && own(scope) == true

    /** Off because a level above is, not for its own sake. */
    fun heldOff(scope: QualityScope): Boolean = own(scope) == null && !inherited(scope)

    fun with(scope: QualityScope, on: Boolean): ArtworkQuality {
        if (scope.global) return copy(enabled = on)
        val ids = scope.operators
        val plain = if (ids.isNotEmpty()) copy(disabledOperators = disabledOperators - ids, enabledOperators = enabledOperators - ids)
            else copy(disabledParts = disabledParts - scope.token, enabledParts = enabledParts - scope.token)
        return when {
            plain.inherited(scope) == on -> plain
            ids.isNotEmpty() -> if (on) plain.copy(enabledOperators = plain.enabledOperators + ids) else plain.copy(disabledOperators = plain.disabledOperators + ids)
            else -> if (on) plain.copy(enabledParts = plain.enabledParts + scope.token) else plain.copy(disabledParts = plain.disabledParts + scope.token)
        }
    }

    private fun named(parts: Set<String>, logical: String): List<String> {
        val prefix = logical.lowercase() + "|"
        return parts.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }.filter { it != "*" }
    }

    /** Whether any of the file is enlarged. */
    fun permits(logical: String) = active(QualityScope(logical = logical)) || named(enabledParts, logical).isNotEmpty()

    /** The parts of a file that stay as they are; in the notation of [org.qaqrevival.amr.unity.merge.BundleParts.keeper] all but some. */
    fun excluded(logical: String): Set<String> =
        if (active(QualityScope(logical = logical))) named(disabledParts, logical).toHashSet()
        else named(enabledParts, logical).mapTo(hashSetOf("*")) { "+$it" }

    /** The bundles and parts switched on by themselves. */
    val ownParts: List<QualityScope> get() = enabledParts.sorted().map { token ->
        QualityScope(logical = token.substringBeforeLast('|'), part = token.substringAfterLast('|').takeIf { it != "*" })
    }

    companion object {
        fun supports(path: String) = scalable(path) && ContentTypes.classify(path) in types
        fun supportsMod(path: String) = scalable(path) && ContentTypes.classify(path) !in audio

        /** Icons and half figures are copied into an atlas while the game runs, by the pixel. They keep their size. */
        fun scalable(path: String): Boolean {
            val p = path.lowercase()
            return !p.startsWith("spritepack/") && !p.startsWith("ui/") &&
                (!p.startsWith("arts/ui/") || p.startsWith("arts/ui/namecardskin/") || p.startsWith("arts/ui/homebackground/"))
        }

        private val audio = setOf(ContentTypes.VOICE, ContentTypes.SOUND, ContentTypes.MUSIC)
        private val types = setOf(ContentTypes.ORIGINAL, ContentTypes.SKIN, ContentTypes.DYNAMIC, ContentTypes.CG,
            ContentTypes.STORY, ContentTypes.CHIBI, ContentTypes.ENEMY, ContentTypes.HOME, ContentTypes.NAMECARD, ContentTypes.AVATAR)
    }
}
