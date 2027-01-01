package org.qaqrevival.amr.hd

import androidx.annotation.StringRes
import kotlinx.serialization.Serializable
import org.qaqrevival.amr.R

/** Which model draws the pages. The order is the one the engine numbers them in. */
enum class HdMode(@StringRes val label: Int) {
    QUALITY(R.string.hd_mode_quality),
    FAST(R.string.hd_mode_fast),
}

/** Whose pages to enlarge when asked for more than what is in use. */
enum class HdScope(@StringRes val label: Int) {
    USED(R.string.hd_scope_used),
    FAVORITES(R.string.hd_scope_favorites),
    WITH_MODS(R.string.hd_scope_with_mods),
    ALL(R.string.hd_scope_all),
}

/** Why pages wait although some are to be computed or put in place. */
enum class HdHold(@StringRes val label: Int) {
    CHARGING(R.string.hd_hold_charging),
    COOLING(R.string.hd_hold_cooling),
    GAME(R.string.hd_hold_game),
    ACCESS(R.string.hd_hold_access),
    SPACE(R.string.hd_hold_space),
}

data class HdStatus(
    /** False where the phone or this build has nothing to compute pages with. */
    val available: Boolean = true,
    val running: Boolean = false,
    /** The game file whose pages are being computed. */
    val logical: String = "",
    val page: Int = 0,
    val pages: Int = 0,
    /** Of the page being computed, 0 to 1. */
    val part: Float = 0f,
    /** Files finished since the queue was last empty, and all of them. */
    val done: Int = 0,
    val total: Int = 0,
    val secondsLeft: Long? = null,
    val hold: HdHold? = null,
    /** Files whose pages are ready and only wait to be written. */
    val ready: Int = 0,
) {
    val waiting: Int get() = (total - done).coerceAtLeast(0)
    val fraction: Float
        get() = if (total <= 0) 0f else ((done + if (pages > 0) (page + part) / pages else 0f) / total).coerceIn(0f, 1f)
}

/** What a scope would take. [seconds] is null until a page has been computed on this phone. */
data class HdEstimate(val files: Int, val seconds: Long?, val bytes: Long, val free: Long) {
    val fits: Boolean get() = free <= 0 || bytes < free
}

/** In gigabytes; 0 is no limit. What was computed once should not have to be computed again. */
val HD_CACHE_LIMITS = listOf(0, 1, 2, 4, 8, 16)

/** What is still to be done, kept over restarts. */
@Serializable
data class HdQueueState(
    val server: String = "",
    /** Files to compute, in order; true for those that wait for the charger. */
    val files: Map<String, Boolean> = emptyMap(),
    /** Files whose pages are all there. */
    val ready: Set<String> = emptySet(),
    val done: Int = 0,
    /** Source pixels a second, by model. */
    val speed: Map<String, Double> = emptyMap(),
    /** Pages that brought the model down. They are not tried again with it. */
    val failed: Set<String> = emptySet(),
)

object HdFigures {
    /** Source pixels of the pages to enlarge for each byte of a game file, and bytes it grows by, its backup included.
     * Measured on nine unmodified files of the current game by HdMergeTest. */
    const val PIXELS_PER_BYTE = 1.64
    const val GROWTH = 2.74

    fun estimate(files: Int, size: Long, speed: Double?, free: Long): HdEstimate =
        HdEstimate(files, speed?.takeIf { it > 0 }?.let { (size * PIXELS_PER_BYTE / it).toLong() }, (size * GROWTH).toLong(), free)
}
