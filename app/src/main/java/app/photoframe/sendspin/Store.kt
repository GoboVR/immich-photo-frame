package app.photoframe.sendspin

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A server we've paired with, and the long-term key we gave it. */
@Serializable
data class PairRecord(val serverId: String, val psk: String)

@Serializable
data class SendspinIdentity(
    val privateKey: String = Crypto.b64(Crypto.randomBytes(32)),
    val pairingPsk: String = Crypto.b64(Crypto.randomBytes(32)),
    /** Newest last. */
    val records: List<PairRecord> = emptyList(),
    val lastPlaybackServer: String? = null,
)

/** Keys and pairings. Kept apart from the frame config so they never reach Home Assistant. */
class SendspinStore(load: () -> String?, private val save: (String) -> Unit) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Volatile
    var identity: SendspinIdentity =
        load()?.let { runCatching { json.decodeFromString(SendspinIdentity.serializer(), it) }.getOrNull() }
            ?: SendspinIdentity().also { save(json.encodeToString(SendspinIdentity.serializer(), it)) }
        private set

    @Synchronized
    fun update(block: (SendspinIdentity) -> SendspinIdentity) {
        identity = block(identity)
        save(json.encodeToString(SendspinIdentity.serializer(), identity))
    }

    val privateKey get() = Crypto.unb64(identity.privateKey)
    val publicKey get() = Crypto.publicKey(privateKey)
    val clientId get() = Crypto.b64(publicKey)
    val pairingToken get() = Crypto.pairingToken(publicKey, Crypto.unb64(identity.pairingPsk))

    fun addRecord(record: PairRecord) = update { id ->
        id.copy(records = (id.records.filter { it.serverId != record.serverId } + record).takeLast(MAX_RECORDS))
    }

    /** Forget every server and make a new pairing token. */
    fun reset() = update { it.copy(records = emptyList(), pairingPsk = Crypto.b64(Crypto.randomBytes(32))) }

    private companion object { const val MAX_RECORDS = 8 }
}
