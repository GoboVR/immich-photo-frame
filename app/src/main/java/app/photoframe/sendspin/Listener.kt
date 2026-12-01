package app.photoframe.sendspin

import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The WebSocket endpoint Sendspin servers connect to, holding at most one active server. */
class Listener(private val store: SendspinStore, private val host: PlayerHost) {
    private var engine: ApplicationEngine? = null
    private val admission = Mutex()

    @Volatile
    var active: SendspinSession? = null; private set

    fun start(port: Int) {
        engine = embeddedServer(CIO, port = port, host = "0.0.0.0") {
            install(WebSockets) { pingPeriodMillis = 15_000; timeoutMillis = 20_000; maxFrameSize = 1L shl 20 }
            routing {
                webSocket(PATH) {
                    // Web pages have no business here.
                    if (call.request.headers["Origin"] != null) { close(); return@webSocket }
                    val socket = this
                    val wire = object : Wire {
                        override suspend fun sendText(text: String) = socket.send(Frame.Text(text))
                        override suspend fun sendBinary(data: ByteArray) = socket.send(Frame.Binary(true, data))
                        override suspend fun close() { socket.close() }
                    }
                    val session = SendspinSession(wire, store, host, this, ::admit)
                    try {
                        session.start()
                        for (frame in incoming) when (frame) {
                            is Frame.Text -> session.onText(frame.readText())
                            is Frame.Binary -> session.onBinary(frame.readBytes())
                            else -> {}
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        host.log("connection dropped: $e")
                    } finally {
                        session.closed()
                        if (active === session) { active = null; host.group(GroupState()) }
                    }
                }
            }
        }.also { it.start(wait = false) }
    }

    /** One server at a time: playback beats pairing beats idle; ties favour whoever played last. */
    private suspend fun admit(candidate: SendspinSession): Boolean = admission.withLock {
        val current = active
        if (current != null && current.serverId != candidate.serverId) {
            val new = rank(candidate)
            val old = rank(current)
            val wins = new > old || (new == old && (new > 0 || candidate.serverId == store.identity.lastPlaybackServer))
            if (!wins) return@withLock false
        }
        active = candidate
        if (current != null) {
            current.closed()
            runCatching { current.goodbye("another_server") }
        }
        true
    }

    private fun rank(s: SendspinSession) = when {
        "playback" in s.activities -> 2
        "pairing" in s.activities -> 1
        else -> 0
    }

    suspend fun stop(reason: String = "shutdown") {
        active?.let { runCatching { it.goodbye(reason) } }
        active = null
        engine?.stop(200, 1000)
        engine = null
    }

    companion object { const val PATH = "/sendspin" }
}
