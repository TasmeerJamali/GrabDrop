package app.grabdrop.core.testutil

import app.grabdrop.core.security.NodeIdentity
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.atomic.AtomicLong
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

/** Device identities for tests: the same EC P-256 self-signed shape the Android Keystore produces. */
object TestIdentities {
    private val serial = AtomicLong(System.currentTimeMillis())

    fun ec(name: String = "test"): NodeIdentity {
        val kp = ecKeyPair()
        return NodeIdentity(kp.private, selfSign(kp, "SHA256withECDSA", name))
    }

    fun ecKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        return kpg.generateKeyPair()
    }

    fun rsaKeyPair(bits: Int): KeyPair {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(bits)
        return kpg.generateKeyPair()
    }

    fun selfSign(kp: KeyPair, algorithm: String, cn: String): X509Certificate {
        val subject = X500Name("CN=$cn")
        val now = System.currentTimeMillis()
        val builder = JcaX509v3CertificateBuilder(
            subject,
            BigInteger.valueOf(serial.incrementAndGet()),
            Date(now - 86_400_000L),
            Date(now + 3650L * 86_400_000L),
            subject,
            kp.public,
        )
        val signer = JcaContentSignerBuilder(algorithm).build(kp.private)
        return JcaX509CertificateConverter().getCertificate(builder.build(signer))
    }
}
