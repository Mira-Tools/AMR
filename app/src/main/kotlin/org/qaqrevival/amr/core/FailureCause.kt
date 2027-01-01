package org.qaqrevival.amr.core

import androidx.annotation.StringRes
import org.qaqrevival.amr.R
import org.qaqrevival.amr.unity.io.FormatReason
import org.qaqrevival.amr.unity.io.UnityFormatException

/**
 * Why something failed, in a sentence that also says what can be done. What the libraries and the
 * system say about it is technical and goes to the log only.
 */
enum class FailureCause(@StringRes val text: Int) {
    DAMAGED(R.string.cause_damaged),
    ENCRYPTED(R.string.cause_encrypted),
    PLATFORM(R.string.cause_platform),
    INCOMPATIBLE(R.string.cause_incompatible),
    SPINE(R.string.cause_spine),
    SOUND(R.string.cause_sound),
    MEMORY(R.string.cause_memory),
    NO_TARGET(R.string.cause_no_target),
    SPACE(R.string.cause_space),
    ACCESS(R.string.cause_access),
    ;

    companion object {
        private val connection = listOf(
            "Privileged ", "Cannot read /", "Cannot write /", "Cannot replace /", "File changed while reading", "Incomplete file status",
        )

        /** Null for an error whose message already is such a sentence, or that nothing is known about. */
        fun of(error: Throwable): FailureCause? {
            for (e in generateSequence(error) { it.cause }.take(8)) {
                val message = e.message.orEmpty()
                return when {
                    e is OutOfMemoryError -> MEMORY
                    e is UnityFormatException -> when (e.reason) {
                        FormatReason.DAMAGED -> DAMAGED
                        FormatReason.ENCRYPTED -> ENCRYPTED
                        FormatReason.PLATFORM -> PLATFORM
                        FormatReason.INCOMPATIBLE -> INCOMPATIBLE
                        FormatReason.SPINE -> SPINE
                        FormatReason.SOUND -> SOUND
                        FormatReason.MEMORY -> MEMORY
                        FormatReason.NO_TARGET -> NO_TARGET
                    }
                    "ENOSPC" in message || "No space left" in message -> SPACE
                    connection.any(message::startsWith) -> ACCESS
                    else -> continue
                }
            }
            return null
        }
    }
}

/** What to tell the user about [error]. */
fun Texts.reason(error: Throwable): String =
    FailureCause.of(error)?.let { get(it.text) } ?: error.message ?: error.javaClass.simpleName
