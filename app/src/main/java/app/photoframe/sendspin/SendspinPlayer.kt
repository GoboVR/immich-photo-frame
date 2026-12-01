package app.photoframe.sendspin

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.util.Log
import app.photoframe.BuildConfig
import app.photoframe.core.ConfigStore
import app.photoframe.media.ExternalPlayback
import app.photoframe.media.MediaEngine
import app.photoframe.server.Discovery
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.roundToInt

/** Makes the frame a Sendspin speaker (e.g. a synced player in Music Assistant). */
class SendspinPlayer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val config: ConfigStore,
    private val media: MediaEngine,
) : PlayerHost {
    private val prefs = context.getSharedPreferences("sendspin", Context.MODE_PRIVATE)
    val store by lazy { SendspinStore({ prefs.getString("identity", null) }, { prefs.edit().putString("identity", it).apply() }) }

    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val discovery = Discovery(context)
    private var listener: Listener? = null

    @Volatile private var output: AudioOutput? = null
    @Volatile private var group = GroupState()
    private var artwork: Pair<ByteArray, String>? = null
    /** The volume the server asked for; Android only has coarse steps, so echo this back. */
    @Volatile private var requestedVolume: Int? = null

    override val device get() = DeviceInfo(config.value.frameName, "Immich Photo Frame (${Build.MODEL})", Build.MANUFACTURER, BuildConfig.VERSION_NAME)
    override val unpairedAccess get() = !config.value.sendspinRequirePairing

    fun start() {
        scope.launch(Dispatchers.IO) {
            config.config
                .map { listOf(it.sendspinEnabled, it.sendspinPort, it.frameName, it.sendspinRequirePairing) }
                .distinctUntilChanged()
                .collectLatest { restart() }
        }
        // Report volume, mute and delay changes made on the frame or from Home Assistant.
        scope.launch {
            merge(
                media.state.map { it.volume to it.muted },
                config.config.map { it.sendspinDelayMs },
            ).distinctUntilChanged().collect { runCatching { listener?.active?.sendState() } }
        }
        scope.launch { media.ducking.collect { output?.setGain(it) } }
        // Something else started playing on the frame: step out of the group.
        scope.launch { media.localPlayback.collect { if (output != null) runCatching { listener?.active?.leave() } } }
        // Keep the shown position fresh.
        scope.launch { while (isActive) { delay(1000); if (output != null) publish() } }
    }

    private suspend fun restart() {
        listener?.stop("restart")
        listener = null
        discovery.unregister()
        val c = config.value
        if (!c.sendspinEnabled) return
        try {
            listener = Listener(store, this).also { it.start(c.sendspinPort) }
            discovery.register(
                "_sendspin._tcp.", c.frameName, c.sendspinPort,
                mapOf("path" to Listener.PATH, "name" to c.frameName),
            )
        } catch (e: Exception) {
            Log.e(TAG, "could not start on port ${c.sendspinPort}", e)
        }
    }

    override fun nowUs() = System.nanoTime() / 1000

    override fun status(): PlayerStatus {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val step = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val requested = requestedVolume?.takeIf { (it * max / 100f).roundToInt() == step }
        return PlayerStatus(
            volume = requested ?: (step * 100f / max).roundToInt(),
            muted = audioManager.isStreamMute(AudioManager.STREAM_MUSIC),
            outputDelayMs = config.value.sendspinDelayMs,
        )
    }

    override fun setVolume(volume: Int) { requestedVolume = volume; media.setVolume(volume / 100f) }
    override fun setMuted(muted: Boolean) = media.setMuted(muted)
    override fun setOutputDelay(ms: Int) = config.update { it.copy(sendspinDelayMs = ms) }

    override fun streamStart(format: StreamFormat, clock: TimeFilter) {
        // A repeated stream/start for the same format must keep what's already buffered.
        if (output?.let { it.format == format && it.clock === clock } != true) {
            output?.release()
            output = AudioOutput(format, clock) { config.value.sendspinDelayMs * 1000L }
                .also { it.setGain(media.ducking.value) }
        }
        // One thing at a time on this speaker (pictures are silent, so they stay).
        scope.launch { if (media.state.value.content != "image") media.stop() }
        publish()
    }

    override fun audio(serverTimeUs: Long, pcm: ByteArray) { output?.write(serverTimeUs, pcm) }
    override fun streamClear() { output?.clear() }
    override fun streamEnd() { output?.release(); output = null; publish() }
    override fun group(state: GroupState) { group = state; publish() }
    override fun log(message: String) { Log.i(TAG, message) }

    private fun publish() {
        val g = group
        val session = listener?.active
        // Show it while our stream is open (a paused queue ends the stream).
        media.setExternal(
            if (output == null || session == null) null else ExternalPlayback(
                playing = g.playing && g.speed != 0,
                title = g.title,
                artist = g.artist,
                albumArt = g.artwork?.let(::artworkUri) ?: g.artworkUrl,
                duration = g.durationMs.takeIf { it > 0 }?.div(1000.0),
                position = session.positionMs()?.div(1000.0),
                canNext = "next" in g.commands,
                canPrevious = "previous" in g.commands,
                command = { name -> scope.launch { runCatching { session.command(name) } } },
            )
        )
    }

    @Synchronized
    private fun artworkUri(bytes: ByteArray): String {
        artwork?.let { (old, uri) -> if (old === bytes) return uri }
        val file = File(context.cacheDir, "sendspin-art-${bytes.contentHashCode()}.jpg")
        context.cacheDir.listFiles { f -> f.name.startsWith("sendspin-art-") && f != file }?.forEach { it.delete() }
        file.writeBytes(bytes)
        return "file://${file.absolutePath}".also { artwork = bytes to it }
    }

    private companion object { const val TAG = "Sendspin" }
}
