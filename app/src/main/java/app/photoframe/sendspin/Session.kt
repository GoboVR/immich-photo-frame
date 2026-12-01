package app.photoframe.sendspin

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** The WebSocket underneath a session. */
interface Wire {
    suspend fun sendText(text: String)
    suspend fun sendBinary(data: ByteArray)
    suspend fun close()
}

data class DeviceInfo(val name: String, val product: String, val manufacturer: String, val version: String)

data class PlayerStatus(val volume: Int, val muted: Boolean, val outputDelayMs: Int)

data class StreamFormat(val sampleRate: Int, val channels: Int, val bitDepth: Int)

/** What's playing in our group, merged from metadata, controller and group messages. */
data class GroupState(
    val playing: Boolean = false,
    val title: String? = null,
    val artist: String? = null,
    val artworkUrl: String? = null,
    val artwork: ByteArray? = null,
    val durationMs: Long = 0,
    val progressMs: Long? = null,
    val speed: Int = 1000,
    /** Server time [progressMs] was measured at. */
    val progressAtUs: Long = 0,
    val commands: Set<String> = emptySet(),
)

/** What the session needs from the device. */
interface PlayerHost {
    val device: DeviceInfo
    val unpairedAccess: Boolean
    fun nowUs(): Long
    fun status(): PlayerStatus
    fun setVolume(volume: Int)
    fun setMuted(muted: Boolean)
    fun setOutputDelay(ms: Int)

    fun streamStart(format: StreamFormat, clock: TimeFilter)
    fun audio(serverTimeUs: Long, pcm: ByteArray)
    fun streamClear()
    fun streamEnd()
    fun group(state: GroupState)
    fun log(message: String)
}

/**
 * One server connection: handshake, pairing, clock sync and the player/metadata/controller/artwork
 * roles. Feed it frames in order from a single coroutine.
 */
class SendspinSession(
    private val wire: Wire,
    private val store: SendspinStore,
    private val host: PlayerHost,
    private val scope: CoroutineScope,
    /** Decides whether this connection may become the active one (one server at a time). */
    private val admit: suspend (SendspinSession) -> Boolean,
) {
    var serverId: String? = null; private set
    var activities: Set<String> = emptySet(); private set

    private val clock = TimeFilter()
    private val sendLock = Mutex()
    private var clientInit: String? = null
    private var serverInit: String? = null
    private var transport: Transport? = null
    private var category = "sn"
    private var pskId = ""

    private var admitted = false
    private var roles: Set<String> = emptySet()
    private var pairingIndex = 0
    private var pendingPsk: PairRecord? = null
    private var timeJob: Job? = null
    private var reportedSync = false
    private var streaming: StreamFormat? = null
    private var group = GroupState()

    private var fragment: ByteArrayOutputStream? = null
    private var fragmentType = 0
    private var artworkBuffer: ByteArrayOutputStream? = null
    private var artworkSize = 0

    /** Opens the conversation. The client speaks first, even though the server connected to us. */
    suspend fun start() {
        val text = message("client/init") {
            put("client_id", store.clientId)
            put("version", 1)
            put("suite", Crypto.SUITE)
        }
        clientInit = text
        wire.sendText(text)
    }

    suspend fun onText(text: String) {
        val (type, payload) = parse(text)
        check(transport == null) { "unexpected cleartext message after the handshake" }
        when (type) {
            "server/init" -> {
                check(payload.int("version") == 1) { "unsupported protocol version" }
                serverId = payload.string("server_id") ?: error("no server_id")
                serverInit = text
            }
            "noise/handshake" -> handshake(
                payload,
                prologue = (clientInit!! + (serverInit ?: error("handshake before server/init"))).toByteArray(),
                first = true,
            )
            "server/error" -> error("server refused us: ${payload.string("reason")}")
        }
    }

    suspend fun onBinary(data: ByteArray) {
        val current = transport ?: error("binary frame before the handshake")
        handlePlain(current.receive.decrypt(data))
    }

    private suspend fun handlePlain(plain: ByteArray) {
        if (plain.isEmpty()) error("empty frame")
        when (val type = plain[0].toInt() and 0xFF) {
            0 -> onJson(String(plain, 1, plain.size - 1))
            1 -> onFragment(plain)
            4 -> if (streaming != null && plain.size > 13 && "playback" in activities) {
                host.audio(ByteBuffer.wrap(plain, 1, 8).long, plain.copyOfRange(13, plain.size))
            }
            8 -> onArtwork(plain)
            else -> if (type in 9..11) onArtwork(null)
        }
    }

    private suspend fun onFragment(plain: ByteArray) {
        val flags = plain[1].toInt()
        var from = 2
        if (flags and 2 != 0) {
            fragmentType = plain[2].toInt() and 0xFF
            check(fragment == null && fragmentType != 1) { "bad fragment" }
            fragment = ByteArrayOutputStream()
            from = 3
        }
        val buffer = fragment ?: error("fragment without a start")
        buffer.write(plain, from, plain.size - from)
        check(buffer.size() <= 8 * 1024 * 1024) { "message too large" }
        if (flags and 1 != 0) {
            fragment = null
            handlePlain(byteArrayOf(fragmentType.toByte()) + buffer.toByteArray())
        }
    }

    /** Channel 0 (album art) arrives as an announce followed by parts. */
    private fun onArtwork(plain: ByteArray?) {
        if (plain == null || plain.size < 2) return
        val flags = plain[1].toInt()
        when {
            flags and 1 != 0 -> artworkBuffer = null
            flags and 2 != 0 && plain.size >= 14 -> {
                artworkSize = ByteBuffer.wrap(plain, 10, 4).int
                if (artworkSize == 0) { artworkBuffer = null; publish(group.copy(artwork = null)) }
                else if (artworkSize in 1..4 * 1024 * 1024) artworkBuffer = ByteArrayOutputStream()
            }
            else -> artworkBuffer?.let {
                it.write(plain, 2, plain.size - 2)
                if (it.size() >= artworkSize) { artworkBuffer = null; publish(group.copy(artwork = it.toByteArray())) }
            }
        }
    }

    private suspend fun handshake(payload: JsonObject, prologue: ByteArray, first: Boolean) {
        val noise = NoiseResponder(store.privateKey, Crypto.unb64(serverId!!), prologue)
        val message1 = parseObject(String(noise.readMessage1(Crypto.unb64(payload.string("data")!!))))
        val wanted = message1.string("psk_id")
        val wantedCategory = message1.string("psk_category")
        val identity = store.identity
        var record: PairRecord? = null
        val psk: ByteArray? = when (wantedCategory) {
            "lt" -> identity.records.firstOrNull { Crypto.pskId(Crypto.unb64(it.psk)) == wanted }
                ?.also { record = it }?.let { Crypto.unb64(it.psk) }
            "pr" -> Crypto.unb64(identity.pairingPsk).takeIf { Crypto.pskId(it) == wanted }
            "sn" -> Crypto.SENTINEL_PSK.takeIf { Crypto.pskId(it) == wanted }
            else -> error("unknown psk_category")
        }
        check(record == null || record!!.serverId == serverId) { "pairing belongs to another server" }
        // A key we no longer hold: answer with the public one, so the server can pair again.
        check(psk != null || first) { "unknown key in re-handshake" }
        category = if (psk == null) "sn" else wantedCategory!!
        val used = psk ?: Crypto.SENTINEL_PSK
        pskId = Crypto.pskId(used)
        val (message2, next) = noise.writeMessage2(used, "{}".toByteArray())
        val reply = message("noise/handshake") { put("data", Crypto.b64(message2)) }
        // The reply still travels under the old keys (cleartext the first time).
        sendLock.withLock {
            val old = transport
            if (old == null) wire.sendText(reply) else wire.sendBinary(old.send.encrypt(byteArrayOf(0) + reply.toByteArray()))
            transport = next
        }
        pairingIndex = 0
    }

    private suspend fun onJson(text: String) {
        val (type, payload) = parse(text)
        when (type) {
            "noise/handshake" -> handshake(payload, prologue = transport!!.handshakeHash, first = false)
            "server/hello" -> sendHello()
            "server/activate" -> activate(payload)
            "server/time" -> onTime(payload)
            "server/command" -> payload.obj("player")?.let { onCommand(it) }
            "server/state" -> onServerState(payload)
            "group/update" -> publish(group.copy(playing = payload.string("playback_state") == "playing"))
            "stream/start" -> onStreamStart(payload)
            "stream/clear" -> if (payload.concerns("player")) host.streamClear()
            "stream/end" -> {
                if (payload.concerns("player") && streaming != null) { streaming = null; host.streamEnd() }
            }
            "server/pair-finalize" -> pendingPsk?.let { store.addRecord(it); pendingPsk = null; host.log("paired") }
            "pair/abort" -> pendingPsk = null
            "server/unpair" -> if (category == "lt") {
                store.update { id -> id.copy(records = id.records.filter { Crypto.pskId(Crypto.unb64(it.psk)) != pskId }) }
                goodbye("unpaired")
            }
        }
    }

    private suspend fun sendHello() = send("client/hello") {
        val device = host.device
        put("name", device.name)
        putJsonObject("device_info") {
            put("product_name", device.product)
            put("manufacturer", device.manufacturer)
            put("software_version", device.version)
        }
        putJsonArray("supported_roles") { ROLES.forEach(::add) }
        putJsonObject("player@v1_support") {
            putJsonArray("supported_formats") {
                for (rate in listOf(48000, 44100)) addJsonObject {
                    put("codec", "pcm"); put("channels", 2); put("sample_rate", rate); put("bit_depth", 16)
                }
            }
            put("buffer_capacity", BUFFER_CAPACITY)
        }
        putJsonObject("supported_pair_methods") { putJsonObject("pairing_psk") {} }
        putJsonObject("unpaired_access") { put("enabled", host.unpairedAccess) }
    }

    private suspend fun activate(payload: JsonObject) {
        val wanted = (payload["activities"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet().orEmpty()
        val wantedRoles = (payload["active_roles"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet()
            ?: roles
        val open = category == "lt" || host.unpairedAccess
        val allowed = when {
            category == "lt" -> wanted.all { it == "playback" }
            host.unpairedAccess -> wanted.all { it == "playback" || it == "pairing" }
            else -> wanted.all { it == "pairing" } && wantedRoles.isEmpty()
        }
        if (!allowed) {
            goodbye(if (!open) "pairing_required" else "unauthorized")
            return
        }
        activities = wanted
        if (streaming != null && ("playback" !in wanted || wantedRoles.none { it.startsWith("player@") })) {
            streaming = null
            host.streamEnd()
        }
        roles = wantedRoles
        if (!admitted) {
            if (!admit(this)) { goodbye("another_server"); return }
            admitted = true
        }
        if ("playback" in wanted) serverId?.let { id -> store.update { it.copy(lastPlaybackServer = id) } }
        startClockSync()
        sendState()
        if ("pairing" in wanted) pair(payload.obj("pairing")?.string("method"))
    }

    private suspend fun pair(method: String?) {
        pairingIndex++
        if (method != "pairing_psk" || category != "pr") {
            send("pair/abort") { put("reason", "method_not_supported") }
            return
        }
        send("client/pair-init") { put("pairing_index", pairingIndex) }
        val psk = Crypto.b64(Crypto.randomBytes(32))
        pendingPsk = PairRecord(serverId!!, psk)
        send("client/pair-finalize") { put("long_term_psk", psk) }
    }

    private fun startClockSync() {
        if (timeJob != null) return
        timeJob = scope.launch {
            while (isActive) {
                runCatching { send("client/time") { put("client_transmitted", host.nowUs()) } }
                val error = clock.error
                delay(
                    when {
                        !clock.synchronized -> 200
                        error < 1000 -> 3000
                        error < 2000 -> 1000
                        error < 5000 -> 500
                        else -> 200
                    }.toLong()
                )
            }
        }
    }

    private suspend fun onTime(p: JsonObject) {
        val received = host.nowUs()
        val sent = p.long("client_transmitted") ?: return
        val serverReceived = p.long("server_received") ?: return
        val serverSent = p.long("server_transmitted") ?: return
        val offset = ((serverReceived - sent) + (serverSent - received)) / 2
        val delay = ((received - sent) - (serverSent - serverReceived)) / 2
        clock.update(offset, delay, received)
        // We may only call ourselves available once the clock has settled.
        if (clock.synchronized && !reportedSync) { reportedSync = true; sendState() }
    }

    /** Tell the server our volume, mute and delay. Call again whenever they change. */
    suspend fun sendState() {
        if (!admitted) return
        send("client/state") {
            put("available", clock.synchronized)
            if (roles.any { it.startsWith("player@") }) putJsonObject("player") {
                val status = host.status()
                put("volume", status.volume)
                put("muted", status.muted)
                put("output_delay_ms", status.outputDelayMs)
                put("required_lead_time_ms", LEAD_TIME_MS)
                put("min_buffer_ms", MIN_BUFFER_MS)
                putJsonArray("supported_commands") { add("volume"); add("mute"); add("set_output_delay") }
            }
            if (roles.any { it.startsWith("artwork@") }) putJsonObject("artwork") {
                putJsonArray("channels") {
                    addJsonObject { put("source", "album"); put("format", "jpeg"); put("width", 512); put("height", 512) }
                }
            }
        }
    }

    private suspend fun onCommand(p: JsonObject) {
        when (p.string("command")) {
            "volume" -> p.int("volume")?.let { host.setVolume(it.coerceIn(0, 100)) }
            "mute" -> (p["mute"] as? JsonPrimitive)?.booleanOrNull?.let(host::setMuted)
            "set_output_delay" -> p.int("output_delay_ms")?.let { host.setOutputDelay(it.coerceIn(0, 5000)) }
            else -> return
        }
        sendState()
    }

    private fun onStreamStart(p: JsonObject) {
        val player = p.obj("player") ?: return
        if ("playback" !in activities) return
        if (player.string("codec") != "pcm" || player.int("bit_depth") != 16) {
            host.log("server chose a format we didn't offer: $player")
            return
        }
        val format = StreamFormat(player.int("sample_rate") ?: return, player.int("channels") ?: return, 16)
        streaming = format
        host.streamStart(format, clock)
    }

    private fun onServerState(p: JsonObject) {
        var next = group
        p.obj("metadata")?.let { m ->
            if ("title" in m) next = next.copy(title = m.string("title"))
            if ("artist" in m) next = next.copy(artist = m.string("artist"))
            if ("artwork_url" in m) next = next.copy(artworkUrl = m.string("artwork_url"))
            if ("progress" in m) {
                val progress = m.obj("progress")
                next = next.copy(
                    progressMs = progress?.long("track_progress"),
                    durationMs = progress?.long("track_duration") ?: 0,
                    speed = progress?.int("playback_speed") ?: 1000,
                    progressAtUs = m.long("timestamp") ?: 0,
                )
            }
        }
        p.obj("controller")?.let { c ->
            (c["supported_commands"] as? JsonArray)?.let { list ->
                next = next.copy(commands = list.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet())
            }
        }
        publish(next)
    }

    private fun publish(next: GroupState) {
        group = next
        if (admitted) host.group(next)
    }

    /** Milliseconds into the track right now, or null if unknown. */
    fun positionMs(): Long? {
        val g = group
        val progress = g.progressMs ?: return null
        if (!clock.synchronized) return progress
        val elapsedUs = host.nowUs() - clock.toClient(g.progressAtUs)
        val position = progress + elapsedUs * g.speed / 1_000_000
        return if (g.durationMs > 0) position.coerceIn(0, g.durationMs) else position.coerceAtLeast(0)
    }

    /** Transport controls for the whole group: play, pause, stop, next, previous. */
    suspend fun command(name: String) {
        if (name !in group.commands) return
        send("client/command") { putJsonObject("controller") { put("command", name) } }
    }

    /** Drop out of the group, e.g. because something else took over the speaker. */
    suspend fun leave() = send("client/leave") {}

    suspend fun goodbye(reason: String) {
        runCatching { send("client/goodbye") { put("reason", reason) } }
        wire.close()
    }

    /** The socket is gone. */
    fun closed() {
        timeJob?.cancel()
        if (streaming != null) { streaming = null; host.streamEnd() }
    }

    private suspend fun send(type: String, payload: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) {
        val text = message(type, payload)
        sendLock.withLock {
            val t = transport ?: return
            wire.sendBinary(t.send.encrypt(byteArrayOf(0) + text.toByteArray()))
        }
    }

    private fun message(type: String, payload: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        buildJsonObject { put("type", type); putJsonObject("payload", payload) }.toString()

    private fun parseObject(text: String) = Json.parseToJsonElement(text) as JsonObject
    private fun parse(text: String): Pair<String, JsonObject> {
        val root = parseObject(text)
        return (root.string("type") ?: error("message without type")) to (root.obj("payload") ?: JsonObject(emptyMap()))
    }

    private fun JsonObject.concerns(role: String): Boolean {
        val list = this["roles"] as? JsonArray ?: return true
        return list.any { (it as? JsonPrimitive)?.contentOrNull == role }
    }
    private fun JsonObject.obj(key: String) = this[key] as? JsonObject
    private fun JsonObject.prim(key: String) = (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }
    private fun JsonObject.string(key: String) = prim(key)?.contentOrNull
    private fun JsonObject.int(key: String) = prim(key)?.intOrNull
    private fun JsonObject.long(key: String) = prim(key)?.longOrNull

    companion object {
        private val ROLES = listOf("player@v1", "metadata@v1", "controller@v1", "artwork@v1")
        const val BUFFER_CAPACITY = 4 * 1024 * 1024
        private const val LEAD_TIME_MS = 500
        private const val MIN_BUFFER_MS = 500
    }
}
