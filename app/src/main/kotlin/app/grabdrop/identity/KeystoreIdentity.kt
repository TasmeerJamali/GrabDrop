package app.grabdrop.identity

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.grabdrop.core.security.NodeIdentity
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * This phone's identity: an EC P-256 key generated inside the Android Keystore. The private key
 * never leaves secure hardware; TLS signs with it through the Keystore. The device id shown in
 * GrabDrop is derived from the public key, so it survives renaming the phone.
 */
object KeystoreIdentity {
    const val ALIAS = "grabdrop.identity.v1"
    private const val PROVIDER = "AndroidKeyStore"

    /** [alias] exists for tests, which must never touch the app's real identity. */
    @Synchronized
    fun loadOrCreate(alias: String = ALIAS): NodeIdentity {
        load(alias)?.let { return it }
        generate(alias)
        return load(alias) ?: throw IllegalStateException("Android Keystore did not keep the new key")
    }

    @Synchronized
    fun delete(alias: String = ALIAS) {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        if (ks.containsAlias(alias)) ks.deleteEntry(alias)
    }

    private fun load(alias: String): NodeIdentity? {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        val entry = ks.getEntry(alias, null) as? KeyStore.PrivateKeyEntry ?: return null
        val cert = entry.certificate as? X509Certificate ?: return null
        if (entry.privateKey.algorithm != KeyProperties.KEY_ALGORITHM_EC) return null
        return NodeIdentity(entry.privateKey, cert)
    }

    private fun generate(alias: String) {
        val now = System.currentTimeMillis()
        val serial = BigInteger(64, SecureRandom()).abs().add(BigInteger.ONE)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            // TLS signs pre-hashed data through the Keystore, which needs the NONE digest.
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
            .setCertificateSubject(X500Principal("CN=GrabDrop device"))
            .setCertificateSerialNumber(serial)
            .setCertificateNotBefore(Date(now - DAY_MS))
            .setCertificateNotAfter(Date(now + 30L * 365 * DAY_MS))
            .build()
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
        kpg.initialize(spec)
        kpg.generateKeyPair()
    }

    private const val DAY_MS = 24L * 60 * 60 * 1000
}
