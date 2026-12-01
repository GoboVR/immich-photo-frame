package app.photoframe.sendspin

import org.bouncycastle.math.ec.rfc7748.X25519
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The parts of the Noise protocol Sendspin needs: `Noise_KKpsk2_25519_AESGCM_SHA256`, responder
 * side only (the server always initiates). Servers must support AES-GCM, so it's the only suite.
 */
object Crypto {
    const val SUITE = "25519_AESGCM_SHA256"
    private val random = SecureRandom()

    fun randomBytes(n: Int) = ByteArray(n).also(random::nextBytes)
    fun publicKey(priv: ByteArray) = ByteArray(32).also { X25519.scalarMultBase(priv, 0, it, 0) }
    fun dh(priv: ByteArray, pub: ByteArray): ByteArray {
        val out = ByteArray(32)
        require(X25519.calculateAgreement(priv, 0, pub, 0, out, 0)) { "bad X25519 key" }
        return out
    }
    fun sha256(vararg parts: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").run { parts.forEach(::update); digest() }
    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); parts.forEach(::update); doFinal() }

    fun b64(data: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(data)
    fun unb64(s: String): ByteArray = Base64.getUrlDecoder().decode(s)

    val SENTINEL_PSK = sha256("sendspin-sentinel-psk-v1".toByteArray())
    fun pskId(psk: ByteArray) = b64(sha256("sendspin-psk-id-v1".toByteArray(), psk))

    /** `SP:0…` token an operator pastes into the server to pair (client key + pairing PSK). */
    fun pairingToken(clientPublic: ByteArray, psk: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val out = StringBuilder("SP:0")
        var buffer = 0
        var bits = 0
        for (b in clientPublic + psk) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) { bits -= 5; out.append(alphabet[(buffer shr bits) and 31]) }
            buffer = buffer and ((1 shl bits) - 1)
        }
        if (bits > 0) out.append(alphabet[(buffer shl (5 - bits)) and 31])
        // The version digit and prefix contain no '2', so this only touches the body.
        return out.toString().replace('2', '9')
    }
}

/** One direction of an AES-GCM stream with Noise's counter nonce. */
class CipherState(key: ByteArray) {
    private val key = SecretKeySpec(key, "AES")
    private var n = 0L

    fun encrypt(plain: ByteArray, ad: ByteArray = EMPTY) = run(Cipher.ENCRYPT_MODE, plain, ad)
    fun decrypt(data: ByteArray, ad: ByteArray = EMPTY) = run(Cipher.DECRYPT_MODE, data, ad)

    private fun run(mode: Int, input: ByteArray, ad: ByteArray): ByteArray {
        val nonce = ByteBuffer.allocate(12).putInt(0).putLong(n).array()
        val out = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, key, GCMParameterSpec(128, nonce))
            updateAAD(ad)
            doFinal(input)
        }
        n++
        return out
    }

    private companion object { val EMPTY = ByteArray(0) }
}

class Transport(val send: CipherState, val receive: CipherState, val handshakeHash: ByteArray)

/**
 * KKpsk2 responder: call [readMessage1], pick the PSK its payload names, then [writeMessage2].
 */
class NoiseResponder(
    private val staticPrivate: ByteArray,
    private val remoteStatic: ByteArray,
    prologue: ByteArray,
    private val ephemeralPrivate: ByteArray = Crypto.randomBytes(32),
) {
    private var h: ByteArray = PROTOCOL.toByteArray().copyOf(32)
    private var ck: ByteArray = h.copyOf()
    private var cipher: CipherState? = null
    private var remoteEphemeral: ByteArray? = null

    init {
        mixHash(prologue)
        mixHash(remoteStatic)                      // -> s (initiator)
        mixHash(Crypto.publicKey(staticPrivate))   // <- s (us)
    }

    /** -> e, es, ss */
    fun readMessage1(message: ByteArray): ByteArray {
        require(message.size >= 48) { "short handshake message" }
        val re = message.copyOfRange(0, 32)
        remoteEphemeral = re
        mixHash(re)
        mixKey(re) // psk handshakes mix ephemerals into the key too
        mixKey(Crypto.dh(staticPrivate, re))
        mixKey(Crypto.dh(staticPrivate, remoteStatic))
        val encrypted = message.copyOfRange(32, message.size)
        val payload = cipher!!.decrypt(encrypted, h)
        mixHash(encrypted)
        return payload
    }

    /** <- e, ee, se, psk */
    fun writeMessage2(psk: ByteArray, payload: ByteArray): Pair<ByteArray, Transport> {
        val re = checkNotNull(remoteEphemeral) { "message 1 not read yet" }
        val e = Crypto.publicKey(ephemeralPrivate)
        mixHash(e)
        mixKey(e)
        mixKey(Crypto.dh(ephemeralPrivate, re))
        mixKey(Crypto.dh(ephemeralPrivate, remoteStatic))
        val (newCk, tempH, k) = hkdf(psk)
        ck = newCk
        mixHash(tempH)
        cipher = CipherState(k)
        val encrypted = cipher!!.encrypt(payload, h)
        mixHash(encrypted)
        val (k1, k2) = hkdf(ByteArray(0))
        return (e + encrypted) to Transport(send = CipherState(k2), receive = CipherState(k1), handshakeHash = h)
    }

    private fun mixHash(data: ByteArray) { h = Crypto.sha256(h, data) }

    private fun mixKey(input: ByteArray) {
        val (newCk, k) = hkdf(input)
        ck = newCk
        cipher = CipherState(k)
    }

    private fun hkdf(input: ByteArray): Triple<ByteArray, ByteArray, ByteArray> {
        val temp = Crypto.hmac(ck, input)
        val a = Crypto.hmac(temp, byteArrayOf(1))
        val b = Crypto.hmac(temp, a, byteArrayOf(2))
        return Triple(a, b, Crypto.hmac(temp, b, byteArrayOf(3)))
    }

    private companion object { const val PROTOCOL = "Noise_KKpsk2_25519_AESGCM_SHA256" }
}
