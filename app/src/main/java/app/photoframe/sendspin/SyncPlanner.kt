package app.photoframe.sendspin

/**
 * Decides how to keep audio on the server's timeline. `error` is how late the next sample would be
 * heard (negative = early). Small errors are nudged away a few frames at a time (at most 0.2 %, which
 * is inaudible); large ones jump.
 */
class SyncPlanner(private val sampleRate: Int) {
    private var smoothed = 0.0
    private var locked = false

    sealed interface Action {
        /** Play this much silence before the chunk. */
        data class Pad(val frames: Int) : Action
        /** Skip this many frames of the chunk. */
        data class Drop(val frames: Int) : Action
        /** Play the chunk, removing (positive) or repeating (negative) this many frames. */
        data class Play(val adjust: Int) : Action
    }

    fun reset() { smoothed = 0.0; locked = false }

    fun plan(errorUs: Long, chunkFrames: Int): Action {
        val limit = if (locked) RESYNC_US else START_US
        if (errorUs > limit) { reset(); return Action.Drop(frames(errorUs).coerceAtMost(chunkFrames)) }
        if (errorUs < -limit) { reset(); return Action.Pad(frames(-errorUs)) }
        smoothed = if (locked) smoothed * 0.9 + errorUs * 0.1 else errorUs.toDouble()
        locked = true
        if (kotlin.math.abs(smoothed) < DEAD_BAND_US) return Action.Play(0)
        val most = (chunkFrames / 500).coerceAtLeast(1)
        val wanted = (smoothed * sampleRate / 1_000_000 / 8).toInt()
        val adjust = if (wanted == 0) (if (smoothed > 0) 1 else -1) else wanted.coerceIn(-most, most)
        return Action.Play(adjust)
    }

    private fun frames(us: Long) = (us * sampleRate / 1_000_000).toInt()

    companion object {
        const val DEAD_BAND_US = 150
        private const val START_US = 1_000L
        private const val RESYNC_US = 30_000L

        /** Remove (`adjust` > 0) or repeat (< 0) frames, spread evenly through the chunk. */
        fun resize(pcm: ByteArray, frameBytes: Int, adjust: Int): ByteArray {
            val frames = pcm.size / frameBytes
            if (adjust == 0 || frames < 2) return pcm
            val target = (frames - adjust).coerceAtLeast(1)
            val out = ByteArray(target * frameBytes)
            for (i in 0 until target) {
                val from = (i.toLong() * frames / target).toInt()
                System.arraycopy(pcm, from * frameBytes, out, i * frameBytes, frameBytes)
            }
            return out
        }
    }
}
