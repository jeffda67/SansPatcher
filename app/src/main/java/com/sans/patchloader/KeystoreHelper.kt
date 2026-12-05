package com.sans.patchloader

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Calendar
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * The patcher's signing key: one RSA 2048 key pair, generated once on
 * first run and kept in the AndroidKeyStore (app-private, never leaves
 * the device). The certificate is self-signed, 25-year validity — the
 * same approach LibLoader uses. The patched APK is signed with this key
 * (V1+V2+V3 via apksig).
 *
 * No auth bypass is involved: the game never validates the signing cert
 * and entitlement is by app ID, so a self-signed patched APK joins
 * multiplayer exactly like the original.
 */
object KeystoreHelper {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "sans-patcher"

    data class SigningKey(val privateKey: PrivateKey, val certs: List<X509Certificate>)

    /** Returns the existing key, or generates it on first run. */
    fun getOrCreate(): SigningKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!ks.containsAlias(ALIAS)) {
            val now = Date()
            val notAfter = Calendar.getInstance().apply {
                time = now
                add(Calendar.YEAR, 25)
            }.time
            val spec = KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_SIGN
            )
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .setCertificateSubject(X500Principal("CN=Sans Patcher"))
                .setCertificateSerialNumber(BigInteger.ONE)
                .setCertificateNotBefore(now)
                .setCertificateNotAfter(notAfter)
                .build()
            KeyPairGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_RSA, ANDROID_KEYSTORE
            ).apply {
                initialize(spec)
                generateKeyPair()
            }
        }
        val key = ks.getKey(ALIAS, null) as PrivateKey
        val chain = ks.getCertificateChain(ALIAS)
            .map { it as X509Certificate }
        return SigningKey(key, chain)
    }
}
