package app.photoframe.sendspin

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import java.util.concurrent.LinkedBlockingDeque

/**
 * Plays timestamped PCM so each sample is heard at the moment the server asked for. The track never
 * stops while a stream is open (silence fills gaps), so its timestamps stay continuous.
 */
class AudioOutput(
    val format: StreamFormat,
    val clock: TimeFilter,
    private val delayUs: () -> Long,
) {
    private class Chunk(val serverUs: Long, val pcm: ByteArray)

    private val queue = LinkedBlockingDeque<Chunk>()
    private val frameBytes = format.channels * 2
    @Volatile private var running = true
    @Volatile private var flush = false
    @Volatile private var gain = 1f

    private val thread = Thread(::run, "sendspin-audio").apply { start() }

    fun write(serverUs: Long, pcm: ByteArray) { queue.add(Chunk(serverUs, pcm)) }
    fun clear() { queue.clear(); flush = true }
    fun setGain(value: Float) { gain = value }
    fun release() { running = false; queue.clear() }

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val rate = format.sampleRate
        val mask = if (format.channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBytes = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        var track: AudioTrack? = null
        try {
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
                )
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
                )
                .setBufferSizeInBytes(maxOf(minBytes * 2, rate / 10 * frameBytes))
                .build()
            track.play()
            loop(track)
        } catch (e: Exception) {
            Log.e("Sendspin", "audio output failed", e)
        } finally {
            runCatching { track?.pause(); track?.flush(); track?.release() }
        }
    }

    private fun loop(track: AudioTrack) {
        val rate = format.sampleRate
        val block = rate / 100 // 10 ms
        val silence = ByteArray(block * frameBytes)
        val planner = SyncPlanner(rate)
        val stamp = AudioTimestamp()
        var written = 0L
        var appliedGain = -1f

        fun put(data: ByteArray, from: Int = 0, length: Int = data.size - from) {
            var offset = from
            val end = from + length
            while (running && offset < end) {
                val n = track.write(data, offset, end - offset)
                check(n >= 0) { "AudioTrack.write failed: $n" }
                offset += n
                written += n / frameBytes
            }
        }

        while (running) {
            if (gain != appliedGain) { appliedGain = gain; track.setVolume(appliedGain) }
            if (flush) { flush = false; planner.reset() }
            // Without a timestamp we don't know when audio is heard yet: keep the track primed.
            if (!track.getTimestamp(stamp) || !clock.synchronized) { put(silence); continue }
            val chunk = queue.peek()
            if (chunk == null) { planner.reset(); put(silence); continue }

            val heardAt = stamp.nanoTime / 1000 + (written - stamp.framePosition) * 1_000_000 / rate
            val wantedAt = clock.toClient(chunk.serverUs) - delayUs()
            val frames = chunk.pcm.size / frameBytes
            // Far in the future: wait in small steps so clears and volume changes stay responsive.
            if (wantedAt - heardAt > 20_000) { planner.reset(); put(silence); continue }

            when (val action = planner.plan(heardAt - wantedAt, frames)) {
                is SyncPlanner.Action.Pad -> put(silence, 0, action.frames.coerceAtMost(block) * frameBytes)
                is SyncPlanner.Action.Drop -> {
                    queue.poll()
                    if (action.frames < frames) {
                        val skipped = action.frames * 1_000_000L / rate
                        queue.addFirst(Chunk(chunk.serverUs + skipped, chunk.pcm.copyOfRange(action.frames * frameBytes, chunk.pcm.size)))
                    }
                }
                is SyncPlanner.Action.Play -> {
                    // clear() may have emptied the queue since we peeked.
                    if (queue.poll() != null) put(SyncPlanner.resize(chunk.pcm, frameBytes, action.adjust))
                }
            }
        }
    }
}
