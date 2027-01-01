package org.qaqrevival.amr.engine

import kotlinx.serialization.Serializable

/** How a version fares when it is laid over the game's current file. */
@Serializable
enum class Health {
    FITS,

    /** The game has this content already; using it changes nothing. */
    SAME,

    /** The current game does not have the file it is for. */
    GONE,

    /** The game's own file is not downloaded, or cannot be told from a replaced one, so nothing was tried. */
    UNKNOWN,

    /** It could not be built with the current file. */
    BROKEN,
    ;

    val problem: Boolean get() = this == GONE || this == BROKEN
}

@Serializable
data class HealthResult(val id: String, val health: Health, val detail: String = "")

/** @param complete false when it was stopped before every version was tried. */
@Serializable
data class HealthReport(val version: String, val server: String, val time: Long, val results: List<HealthResult>, val complete: Boolean = true)
