package app.grabdrop.core.security

import app.grabdrop.core.util.Hex
import app.grabdrop.core.util.Sha256
import java.net.Socket
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager

object Fingerprints {
    /** SHA-256 of the certificate's public key (SubjectPublicKeyInfo). This is a device's identity. */
    fun spkiSha256(certificate: X509Certificate): ByteArray = Sha256.of(certificate.publicKey.encoded)

    /** The short device id: the first 8 bytes of the key hash as 16 lowercase hex characters. */
    fun deviceIdOf(spkiSha256: ByteArray): String {
        require(spkiSha256.size == 32) { "expected a SHA-256 hash" }
        return Hex.encode(spkiSha256.copyOf(8))
    }

    /** "ab12 cd34 ef56 ..." for showing a key hash to people. */
    fun grouped(bytes: ByteArray, groupChars: Int = 4): String =
        Hex.encode(bytes).chunked(groupChars).joinToString(" ")
}

/**
 * Short authentication string for pairing: the 6-digit code both phones show. If the codes match,
 * each phone holds the other's real key and no one is in the middle (the idea behind Bluetooth's
 * numeric comparison).
 *
 * Every device shows its public key to anyone who connects, so a code computed from the two keys
 * alone could be forged: someone in the middle would make up keys until two codes collided, which
 * takes about two thousand tries. The code therefore also covers a fresh random nonce from each
 * phone, exchanged commit-then-reveal. The initiator sends [commitment] (a hash binding both keys
 * and its nonce) before it sees the responder's nonce; the responder sends its nonce before it
 * sees the initiator's. Anyone in the middle must fix its own values without knowing the honest
 * nonces, so an attempt succeeds with probability one in a million, and every failed attempt
 * shows the two people different codes.
 */
object Sas {
    const val NONCE_BYTES = 32
    private val CODE_DOMAIN = "GrabDrop/SAS/v1".toByteArray(Charsets.US_ASCII)
    private val COMMIT_DOMAIN = "GrabDrop/SAS-commit/v1".toByteArray(Charsets.US_ASCII)

    fun newNonce(random: SecureRandom): ByteArray = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }

    /** What the initiator sends first: it binds both keys and its nonce without revealing the nonce. */
    fun commitment(initiatorSpki: ByteArray, responderSpki: ByteArray, initiatorNonce: ByteArray): ByteArray {
        checkSizes(initiatorSpki, responderSpki, initiatorNonce)
        val digest = Sha256.digest()
        digest.update(COMMIT_DOMAIN)
        digest.update(0)
        digest.update(initiatorSpki)
        digest.update(responderSpki)
        digest.update(initiatorNonce)
        return digest.digest()
    }

    /** True when [commitment] was made for exactly these keys and this nonce (constant time). */
    fun verify(commitment: ByteArray, initiatorSpki: ByteArray, responderSpki: ByteArray, initiatorNonce: ByteArray): Boolean =
        MessageDigest.isEqual(commitment, commitment(initiatorSpki, responderSpki, initiatorNonce))

    fun code(initiatorSpki: ByteArray, responderSpki: ByteArray, initiatorNonce: ByteArray, responderNonce: ByteArray): String {
        checkSizes(initiatorSpki, responderSpki, initiatorNonce)
        require(responderNonce.size == NONCE_BYTES) { "expected a $NONCE_BYTES-byte nonce" }
        val digest = Sha256.digest()
        digest.update(CODE_DOMAIN)
        digest.update(0)
        digest.update(initiatorSpki)
        digest.update(responderSpki)
        digest.update(initiatorNonce)
        digest.update(responderNonce)
        val h = digest.digest()
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (h[i].toLong() and 0xff)
        val n = java.lang.Long.remainderUnsigned(v, 1_000_000L)
        return n.toString().padStart(6, '0')
    }

    /** "482913" -> "482 913" */
    fun display(code: String): String = if (code.length == 6) code.substring(0, 3) + " " + code.substring(3) else code

    private fun checkSizes(initiatorSpki: ByteArray, responderSpki: ByteArray, initiatorNonce: ByteArray) {
        require(initiatorSpki.size == 32 && responderSpki.size == 32) { "expected SHA-256 key hashes" }
        require(initiatorNonce.size == NONCE_BYTES) { "expected a $NONCE_BYTES-byte nonce" }
    }
}

/**
 * This device's long-lived key pair and self-signed certificate. On Android the private key lives
 * in the hardware-backed Android Keystore and never leaves it; desktop tools keep it in memory.
 */
class NodeIdentity(val privateKey: PrivateKey, val certificate: X509Certificate) {
    val spkiSha256: ByteArray = Fingerprints.spkiSha256(certificate)
    val deviceId: String = Fingerprints.deviceIdOf(spkiSha256)
    val keyManager: X509ExtendedKeyManager = SingleKeyManager(privateKey, certificate)

    init {
        require(privateKey.algorithm == certificate.publicKey.algorithm) {
            "private key (${privateKey.algorithm}) does not match certificate (${certificate.publicKey.algorithm})"
        }
    }
}

/** Presents exactly one key and certificate for both client and server TLS roles. */
class SingleKeyManager(private val key: PrivateKey, private val certificate: X509Certificate) : X509ExtendedKeyManager() {
    private val algorithm = key.algorithm

    private fun matches(keyType: String?): Boolean = keyType != null && keyType.equals(algorithm, ignoreCase = true)

    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
        if (matches(keyType)) arrayOf(ALIAS) else null

    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? =
        if (keyType?.any { matches(it) } == true) ALIAS else null

    override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
        chooseClientAlias(keyType, issuers, null)

    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
        if (matches(keyType)) arrayOf(ALIAS) else null

    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? =
        if (matches(keyType)) ALIAS else null

    override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
        chooseServerAlias(keyType, issuers, null)

    override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
        if (alias == ALIAS) arrayOf(certificate) else null

    override fun getPrivateKey(alias: String?): PrivateKey? = if (alias == ALIAS) key else null

    private companion object {
        const val ALIAS = "grabdrop"
    }
}
