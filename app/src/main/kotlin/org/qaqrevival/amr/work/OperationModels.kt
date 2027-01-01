package org.qaqrevival.amr.work

/**
 * @param detailed long work (an import) that gets a dialog of its own, which can be put away
 *   while the work goes on.
 * @param canStop the user can end it; [stopping] once that was asked for.
 * @param yields it makes way for anything else that is started, and goes on afterwards.
 */
data class OperationProgress(
    val title: String, val step: String = "", val done: Int = 0, val total: Int = 0, val detailed: Boolean = false,
    val canStop: Boolean = false, val stopping: Boolean = false, val yields: Boolean = false,
) {
    val fraction: Float get() = if (total <= 0) 0f else (done.toFloat() / total).coerceIn(0f, 1f)
    val percent: Int get() = (fraction * 100).toInt()
}

data class OperationResult(
    val title: String,
    val message: String,
    val success: Boolean,
    val details: List<String> = emptyList(),
    /** The change of the choices this was, which can be undone from its message. */
    val undo: String? = null,
)

/** Whether a change can be written now: it is, it is asked how, or it waits for the game to be closed. */
enum class GateState { OPEN, ASKING, WAITING }

data class LockedArchive(val id: Int, val name: String, val wrong: Boolean = false)
data class PasswordRequest(val sessionId: String, val archives: List<LockedArchive>, val imported: Int)

/** Only paths and labels live for the whole batch. Open the two bundles on demand. */
class SimilarImport(
    val id: String, val logical: String, val part: String, val existing: String, val incoming: String,
    val existingLayer: String? = null,
    val load: () -> org.qaqrevival.amr.unity.merge.TextureReview,
) {
    /** Whether the one that is there can make room. The game's own cannot, nor one that is tied to other parts. */
    val replaceable: Boolean get() = existingLayer != null
}

enum class ImportDecision { EXISTING, NEW, BOTH }

class HeldImport(
    val sessionId: String, val files: List<String>, val comparisons: List<SimilarImport> = emptyList(),
) {
    internal val decision = kotlinx.coroutines.CompletableDeferred<Map<String, ImportDecision>>()

    /**
     * The answer [choice] to the page [at], and to every other that has none yet. Where the one that is there cannot go,
     * taking the new one means having both.
     */
    internal fun answerRest(answers: List<ImportDecision?>, at: Int, choice: ImportDecision): List<ImportDecision> = comparisons.indices.map { i ->
        answers[i].takeIf { i != at } ?: if (choice == ImportDecision.NEW && !comparisons[i].replaceable) ImportDecision.BOTH else choice
    }

    // A review can be put away without treating the unseen pages as declined.
    internal fun submit(answers: List<ImportDecision?>): Boolean {
        if (answers.size != comparisons.size || answers.any { it == null }) return false
        return decision.complete(comparisons.indices.associate { comparisons[it].id to checkNotNull(answers[it]) })
    }
}

/**
 * Files of an import that fit several places in the game, until the user says which.
 *
 * @param options game files, as `audio/…/voice_cn/char_002_amiya.ab`.
 * @param several more than one can be taken, as with the languages of a voice.
 * @param own there is a place the file was made for, which it keeps when none is taken.
 */
class TargetQuestion(val files: List<String>, val options: List<String>, val several: Boolean, val own: Boolean = false) {
    internal val answer = kotlinx.coroutines.CompletableDeferred<Set<Int>>()
}

/** Versions an import brought that are not in use yet, until the user says whether to use them all. */
data class UsableImport(val ids: List<String>, val imported: Int = ids.size, val absent: Int = 0)

/** Picked sources waiting to be imported: what each is called, and the name offered for its versions. */
data class ImportRequest(val sources: List<String>, val names: List<String>)
