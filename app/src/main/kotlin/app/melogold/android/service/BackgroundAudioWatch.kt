package app.melogold.android.service

/**
 * One UI 9 can silence a playing AudioTrack without changing ExoPlayer's state (tasks/0038).
 * Android's public list of active players is anonymized. Only act on a sustained *loss* of
 * music output we saw working, never on a device which returns an empty list throughout.
 *
 * Called on the main thread every [INTERVAL_MS] during uninterrupted background playback.
 */
internal class BackgroundAudioWatch {
    sealed interface Action {
        data class Seek(val positionMs: Long) : Action
        data object Pause : Action
    }

    private enum class Phase { Watching, Verifying, Done }

    private var phase = Phase.Watching
    private var lastActiveMs: Long? = null
    private var missed = 0
    val done get() = phase == Phase.Done

    /** A seek or buffering breaks the observation, but cannot rearm a failed recovery. */
    fun reset(newPlayback: Boolean = false) {
        lastActiveMs = null
        missed = 0
        if (newPlayback) phase = Phase.Watching
    }

    /** null means the output cannot be evaluated, e.g. the music stream is muted by the user. */
    fun sample(positionMs: Long, active: Boolean?): Action? {
        if (done) return null
        if (phase == Phase.Verifying) {
            // The new AudioTrack can be muted too. Only pause after another three *playing*
            // samples with no output. A call or an intentional mute cancels this check.
            if (active == false && ++missed < MISSES_BEFORE_RETRY) return null
            phase = Phase.Done
            return if (active == false) Action.Pause else null
        }
        if (active == null) {
            reset()
            return null
        }
        val last = lastActiveMs
        if (active && positionMs != last) {
            lastActiveMs = positionMs
            missed = 0
            return null
        }
        if (last == null || ++missed < MISSES_BEFORE_RETRY) return null

        phase = Phase.Verifying
        missed = 0
        // A seek to the exact current millisecond may be ignored by ExoPlayer on a stalled output.
        // Bound the rewind even if the main thread was suspended between samples.
        val target = minOf(last, positionMs - 100).coerceAtLeast(maxOf(0L, positionMs - MAX_REWIND_MS))
        return Action.Seek(target)
    }

    companion object {
        const val INTERVAL_MS = 2_000L
        private const val MISSES_BEFORE_RETRY = 3
        private const val MAX_REWIND_MS = INTERVAL_MS * MISSES_BEFORE_RETRY
    }
}
