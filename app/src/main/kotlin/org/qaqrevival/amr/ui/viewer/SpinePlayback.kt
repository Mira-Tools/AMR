package org.qaqrevival.amr.ui.viewer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.qaqrevival.amr.unity.spine.SpineAnimator
import org.qaqrevival.amr.unity.spine.SpineMesh
import org.qaqrevival.amr.ui.LocalAmr
import org.qaqrevival.amr.viewer.LoadedSpine
import org.qaqrevival.amr.viewer.startAnimation

/**
 * One skeleton being played: which animation, where in it, and whether time runs. Stages draw it
 * (the one on the page and the one over the whole screen share it); the controls change it.
 */
@Stable
class SpinePlayback(val spine: LoadedSpine, looping: Boolean = false) {
    val animator = SpineAnimator(spine.data)
    /** The frame on screen. The next one is put together in [next], off the main thread. */
    var mesh = SpineMesh()
        private set
    private var next = SpineMesh()
    /** Where [next] stands, while it waits to be shown. */
    private var ahead: Step? = null
    private val lock = Any()

    private class Step(val time: Float, val playing: Boolean)
    internal var displayed by mutableStateOf(spine)
        private set

    /** Swap only the atlas. Remap UVs even when paused, without seeking or restarting the pose. */
    internal fun display(model: LoadedSpine): Unit = synchronized(lock) {
        if (displayed === model) return
        require(model.data === spine.data)
        displayed = model
        ahead = null
        mesh.build(animator.skeleton, model.widths, model.heights)
        frame++
    }
    // The card and full-screen stage share the same camera or sampled pose bounds.
    internal var bounds by mutableStateOf(spine.initialBounds)

    var animation by mutableStateOf(startAnimation(spine))
        private set
    var playing by mutableStateOf(true)
        private set
    var looping by mutableStateOf(looping)
        private set

    /** Seconds into the animation, within one loop. */
    var time by mutableFloatStateOf(0f)
        private set
    val duration: Float get() = animator.current?.duration ?: 0f

    /** Counts the frames built, so stages redraw when it changes. */
    var frame by mutableLongStateOf(0L)
        private set
    private var dirty by mutableStateOf(true)
    internal val needsFrame: Boolean get() = playing || dirty

    /** Skins to choose between, empty for nearly every skeleton of this game. */
    val skins: List<String> = spine.data.namedSkins.takeIf { it.size > 1 || spine.data.defaultSkin?.isEmpty == false }.orEmpty()
    var skin by mutableStateOf(spine.data.startSkin(spine.entry.defaultSkin))
        private set

    init {
        spine.entry.mix?.let { animator.mixDuration = it }
        if (skin != null) animator.setSkin(skin)
        animator.play(animation, loop = looping, crossfade = false)
    }

    /** @param name null for the skeleton without one of its skins. */
    fun wear(name: String?): Unit = synchronized(lock) {
        ahead = null
        skin = name
        animator.setSkin(name)
        dirty = true
    }

    fun play(name: String): Unit = synchronized(lock) {
        ahead = null
        animation = name
        animator.play(name, loop = looping, crossfade = frame > 0)
        time = 0f
        playing = true
        dirty = true
    }

    /** Keep the visible position when changing modes; enabling repeat at the end starts it again. */
    fun updateLooping(value: Boolean): Unit = synchronized(lock) {
        if (looping == value) return
        ahead = null
        val restart = value && duration > 0f && time >= duration
        looping = value
        animator.play(animation, loop = value, crossfade = false)
        animator.seek(if (restart) 0f else time)
        time = animator.time
        if (restart) playing = true
        dirty = true
    }

    fun pause() { playing = false }

    fun resume(): Unit = synchronized(lock) {
        if (duration > 0f && time >= duration) {
            ahead = null
            animator.seek(0f)
            time = 0f
            dirty = true
        }
        playing = true
    }

    fun toggle() { if (playing) pause() else resume() }

    /** Shows the pose [seconds] into the animation. */
    fun seek(seconds: Float): Unit = synchronized(lock) {
        ahead = null
        val d = duration
        val t = if (d > 0f) seconds.coerceIn(0f, d) else 0f
        animator.seek(t)
        time = t
        if (!looping && t >= d) playing = false
        dirty = true
    }

    /** Moves the animation on by [delta] and poses it into [target]. */
    private fun step(delta: Float, target: SpineMesh): Step {
        var at = time
        var goes = playing
        if (goes) {
            animator.update(delta)
            val d = duration
            if (d <= 0f || (!looping && animator.finished)) {
                // Seek clears any unfinished crossfade so the final pose is the actual last frame.
                animator.seek(d)
                at = d
                goes = false
            } else {
                at = if (looping) animator.time % d else animator.time
            }
        }
        animator.apply()
        target.build(animator.skeleton, displayed.widths, displayed.heights)
        return Step(at, goes)
    }

    private fun shown(step: Step) {
        time = step.time
        playing = step.playing
        dirty = false
        frame++
    }

    /** Called once a display frame with the seconds since the last one. */
    fun tick(delta: Float): Unit = synchronized(lock) {
        if (!playing && !dirty) return
        ahead = null
        shown(step(delta, mesh))
    }

    /** Poses the frame after the one on screen, [delta] seconds on. For a worker. */
    internal fun prepare(delta: Float): Unit = synchronized(lock) {
        if (playing && !dirty && ahead == null) ahead = step(delta, next)
    }

    /** Puts the prepared frame on screen; false when there is none, or it is no longer what comes next. */
    internal fun showPrepared(): Boolean = synchronized(lock) {
        val step = ahead?.takeIf { playing && !dirty } ?: return false
        ahead = null
        val done = mesh
        mesh = next
        next = done
        shown(step)
        return true
    }
}

/** Hidden pages keep their pose and play state without subscribing to every display frame. */
@Composable
fun rememberSpinePlayback(spine: LoadedSpine, active: Boolean = true): SpinePlayback {
    val settings by LocalAmr.current.settings.collectAsState()
    val playback = remember(spine) {
        // The first draw already needs a mesh, including for an adjacent page during a swipe.
        SpinePlayback(spine, settings.repeatAnimations).apply { tick(0f) }
    }
    LaunchedEffect(playback, settings.repeatAnimations) { playback.updateLooping(settings.repeatAnimations) }
    LaunchedEffect(playback, active, playback.needsFrame) {
        if (!active) return@LaunchedEffect
        var last = 0L
        var expected = 0f
        // How far the animation is behind the clock, as frames are posed for the time the one before took.
        var behind = 0f
        while (playback.needsFrame) {
            withFrameNanos { now ->
                // Clamped both ways: a clock that steps back would put the pose before the animation.
                val delta = if (last == 0L) 0f else ((now - last) / 1_000_000_000f).coerceIn(0f, 0.1f)
                last = now
                if (playback.showPrepared()) behind += delta - expected else {
                    playback.tick(delta)
                    behind = 0f
                }
                expected = (delta + behind).coerceIn(0f, 0.1f)
            }
            if (expected > 0f) withContext(Dispatchers.Default) { playback.prepare(expected) }
        }
    }
    return playback
}
