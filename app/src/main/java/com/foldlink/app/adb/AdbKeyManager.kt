package com.foldlink.app.adb

import android.content.Context
import android.os.Build
import com.foldlink.app.util.DiagnosticLogBuffer
import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Date

/**
 * Persists a single RSA-2048 identity (PrivateKey + self-signed X.509 certificate)
 * shared across both USB-C and Wi-Fi TLS ADB connections so Android devices only need
 * to authorize FoldLink once.
 */
class AdbKeyManager(context: Context) {

    private val keyFile = File(context.filesDir, "foldlink_adb_key.pk8")
    private val certFile = File(context.filesDir, "foldlink_adb_cert.der")

    val deviceName: String = "FoldLink@${Build.MODEL.replace(" ", "_")}"

    @Volatile
    private var cachedPrivateKey: PrivateKey? = null

    @Volatile
    private var cachedCertificate: X509Certificate? = null

    @Synchronized
    fun ensureLoaded() {
        if (cachedPrivateKey != null && cachedCertificate != null) return
        if (keyFile.exists() && certFile.exists()) {
            try {
                val keySpec = PKCS8EncodedKeySpec(keyFile.readBytes())
                val priv = KeyFactory.getInstance("RSA").generatePrivate(keySpec)
                val cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(certFile.inputStream()) as X509Certificate
                cachedPrivateKey = priv
                cachedCertificate = cert
                return
            } catch (e: Exception) {
                DiagnosticLogBuffer.w("AdbKeyManager", "Regenerating ADB keypair after load error: ${e.message}")
                keyFile.delete()
                certFile.delete()
            }
        }
        generateAndPersist()
    }

    private fun generateAndPersist() {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val kp = kpg.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 86_400_000L)
        val notAfter = Date(now + 20L * 365L * 86_400_000L)
        val subject = X500NameBuilder(BCStyle.INSTANCE)
            .addRDN(BCStyle.CN, deviceName)
            .addRDN(BCStyle.O, "FoldLink")
            .addRDN(BCStyle.C, "ES")
            .build()
        val serial = BigInteger(64, SecureRandom()).abs().max(BigInteger.ONE)

        val builder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            notBefore,
            notAfter,
            subject,
            kp.public
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(kp.private)
        val cert = JcaX509CertificateConverter().getCertificate(builder.build(signer))

        keyFile.writeBytes(kp.private.encoded)
        certFile.writeBytes(cert.encoded)

        cachedPrivateKey = kp.private
        cachedCertificate = cert
    }

    fun getPrivateKey(): PrivateKey {
        ensureLoaded()
        return requireNotNull(cachedPrivateKey)
    }

    fun getCertificate(): Certificate {
        ensureLoaded()
        return requireNotNull(cachedCertificate)
    }

    fun getRsaPublicKey(): RSAPublicKey {
        ensureLoaded()
        return requireNotNull(cachedCertificate).publicKey as RSAPublicKey
    }

    fun getAdbEncodedPublicKey(): ByteArray {
        return encodeAdbPublicKeyWithName(getRsaPublicKey(), deviceName)
    }

    fun signToken(token: ByteArray): ByteArray {
        return signAdbAuthToken(getPrivateKey(), token)
    }

    companion object {
        private const val KEY_LENGTH_WORDS = 2048 / 32 // 64
        private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
        )

        /**
         * Encodes a 2048-bit RSA public key in AOSP's 524-byte Montgomery RSAPublicKey format:
         * [len=64, n0inv, n[64], rr[64], exponent] (all little-endian uint32).
         */
        fun encodeAdbPublicKeyBinary(pubKey: RSAPublicKey): ByteArray {
            val r32 = BigInteger.ONE.shiftLeft(32)
            var n = pubKey.modulus
            val r = BigInteger.ONE.shiftLeft(KEY_LENGTH_WORDS * 32)
            var rr = r.multiply(r).mod(n)

            val rem = n.mod(r32)
            val n0inv = r32.subtract(rem.modInverse(r32)).mod(r32)

            val nWords = IntArray(KEY_LENGTH_WORDS)
            val rrWords = IntArray(KEY_LENGTH_WORDS)
            for (i in 0 until KEY_LENGTH_WORDS) {
                val rrDiv = rr.divideAndRemainder(r32)
                rr = rrDiv[0]
                rrWords[i] = rrDiv[1].toInt()

                val nDiv = n.divideAndRemainder(r32)
                n = nDiv[0]
                nWords[i] = nDiv[1].toInt()
            }

            val bb = ByteBuffer.allocate((3 + 2 * KEY_LENGTH_WORDS) * 4).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(KEY_LENGTH_WORDS)
            bb.putInt(n0inv.toInt())
            for (w in nWords) bb.putInt(w)
            for (w in rrWords) bb.putInt(w)
            bb.putInt(pubKey.publicExponent.toInt())
            return bb.array()
        }

        fun encodeAdbPublicKeyWithName(pubKey: RSAPublicKey, name: String): ByteArray {
            val b64 = Base64.getEncoder().encodeToString(encodeAdbPublicKeyBinary(pubKey))
            return "$b64 $name\u0000".toByteArray(StandardCharsets.UTF_8)
        }

        /**
         * Produces an AOSP ADB AUTH_SIGNATURE (PKCS#1 v1.5 SHA-1 DigestInfo + 20-byte token signed with NONEwithRSA).
         */
        fun signAdbAuthToken(privateKey: PrivateKey, token: ByteArray): ByteArray {
            val sig = Signature.getInstance("NONEwithRSA")
            sig.initSign(privateKey)
            sig.update(SHA1_DIGEST_INFO_PREFIX)
            sig.update(token)
            return sig.sign()
        }
    }
}
