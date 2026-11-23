package app.grabdrop.core.security

import java.net.Socket
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager

/**
 * Accepts any single, well-formed self-signed device certificate during the TLS handshake.
 *
 * There is no certificate authority for phones on a home network. Instead the handshake proves
 * the peer holds the private key for the certificate it shows, and GrabDrop then decides at the
 * application layer whether that key is a paired device (pinned key hash) or a stranger.
 * Hostname checks do not apply: peers are addressed by IP.
 */
class PeerTrustManager : X509ExtendedTrustManager() {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    private fun check(chain: Array<out X509Certificate>?) {
        if (chain == null || chain.size != 1) throw CertificateException("expected exactly one device certificate")
        when (val key = chain[0].publicKey) {
            is ECPublicKey -> if (key.params.curve.field.fieldSize < 256) throw CertificateException("EC key too small")
            is RSAPublicKey -> if (key.modulus.bitLength() < 2048) throw CertificateException("RSA key too small")
            else -> throw CertificateException("unsupported key type ${key.algorithm}")
        }
    }
}

object Tls {
    private val PREFERRED_PROTOCOLS = listOf("TLSv1.3", "TLSv1.2")

    fun context(identity: NodeIdentity): SSLContext {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(arrayOf(identity.keyManager), arrayOf(PeerTrustManager()), SecureRandom())
        return ctx
    }

    /** TLS 1.3 where the platform has it (Android 10+), otherwise TLS 1.2. Never older. */
    fun configure(socket: SSLSocket, serverMode: Boolean) {
        socket.enabledProtocols = protocols(socket.supportedProtocols)
        if (serverMode) socket.needClientAuth = true
    }

    fun configure(serverSocket: SSLServerSocket) {
        serverSocket.enabledProtocols = protocols(serverSocket.supportedProtocols)
        serverSocket.needClientAuth = true
    }

    /** The peer's certificate after a completed handshake. */
    fun peerCertificate(socket: SSLSocket): X509Certificate {
        val certs = socket.session.peerCertificates
        if (certs.size != 1 || certs[0] !is X509Certificate) throw SSLException("peer did not present a device certificate")
        return certs[0] as X509Certificate
    }

    private fun protocols(supported: Array<String>): Array<String> {
        val chosen = PREFERRED_PROTOCOLS.filter { it in supported }
        if (chosen.isEmpty()) throw SSLException("this platform supports neither TLS 1.3 nor TLS 1.2")
        return chosen.toTypedArray()
    }
}
