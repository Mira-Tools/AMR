package org.qaqrevival.amr.work

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.qaqrevival.amr.core.WhileRunning

/**
 * The game reads its files while it runs, so they are changed only when it is closed. This is
 * where a change waits for that: it is asked once whether to close the game or to wait for the
 * player to, unless the settings say which.
 */
class GameGate(
    private val running: suspend () -> Boolean, private val mode: () -> WhileRunning, private val poll: Long = 4000,
    private val waiting: () -> Unit = {},
) {
    private val turn = Mutex()
    private val _state = MutableStateFlow(GateState.OPEN)
    val state: StateFlow<GateState> = _state.asStateFlow()

    /** true: close the game now; false: wait. */
    private val answers = Channel<Boolean>(Channel.CONFLATED)

    /** What the user said within [poll], if anything. */
    private suspend fun heard(): Boolean? = withTimeoutOrNull(poll) { answers.receive() }

    /** Returns once files may be changed, and whether a game that still runs is to be closed for it. */
    suspend fun pass(): Boolean = turn.withLock {
        if (mode() == WhileRunning.CLOSE) return@withLock true
        if (!running()) return@withLock false
        // One given to an earlier question does not count.
        answers.tryReceive()
        try {
            if (mode() == WhileRunning.ASK) {
                _state.value = GateState.ASKING
                // The question goes away with the game it is about.
                while (true) {
                    val said = heard()
                    if (said == true) return@withLock true
                    if (said == false) break
                    if (!running()) return@withLock false
                }
            }
            _state.value = GateState.WAITING
            waiting()
            var close = false
            while (!close && running()) close = heard() == true
            close
        } finally {
            _state.value = GateState.OPEN
        }
    }

    fun answer(now: Boolean) {
        answers.trySend(now)
    }
}
