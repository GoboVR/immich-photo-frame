package app.photoframe.sendspin

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs the player against the real Sendspin server library (tests/sendspin_interop.py).
 * Needs `uv` and network access, so only with SENDSPIN_INTEROP=1.
 */
class InteropTest {
    private class FakeHost : PlayerHost {
        override val device = DeviceInfo("Test Frame", "test", "test", "0")
        override val unpairedAccess = true
        override fun nowUs() = System.nanoTime() / 1000
        @Volatile var level = 50
        override fun status() = PlayerStatus(level, false, 0)
        override fun setVolume(volume: Int) { level = volume }
        override fun setMuted(muted: Boolean) {}
        override fun setOutputDelay(ms: Int) {}
        val starts = AtomicInteger()
        val bytes = AtomicInteger()
        @Volatile var title: String? = null
        override fun streamStart(format: StreamFormat, clock: TimeFilter) { starts.incrementAndGet() }
        override fun audio(serverTimeUs: Long, pcm: ByteArray) { bytes.addAndGet(pcm.size) }
        override fun streamClear() {}
        override fun streamEnd() {}
        override fun group(state: GroupState) { state.title?.let { title = it } }
        override fun log(message: String) = println("player: $message")
    }

    @Test fun talksToTheReferenceServer() = runBlocking {
        assumeTrue(System.getenv("SENDSPIN_INTEROP") == "1")
        var saved: String? = null
        val store = SendspinStore({ saved }, { saved = it })
        val host = FakeHost()
        val listener = Listener(store, host)
        listener.start(18928)
        try {
            val script = File("../tests/sendspin_interop.py").absolutePath
            val process = ProcessBuilder("uv", "run", script, "ws://127.0.0.1:18928/sendspin", store.pairingToken)
                .inheritIO().start()
            assertEquals(0, process.waitFor())
        } finally {
            listener.stop()
        }
        assertEquals(2, host.starts.get())
        assertEquals(37, host.level)
        assertEquals("Test Tone", host.title)
        assertTrue("got ${host.bytes.get()} bytes", host.bytes.get() >= 2 * 48_000 * 4)
        assertEquals(1, store.identity.records.size)
    }
}
