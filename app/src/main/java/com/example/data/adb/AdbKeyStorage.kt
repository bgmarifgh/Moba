package com.example.data.adb

import android.system.Os
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class AdbIdentityKeys(
    val privateKey: PrivateKey,
    val certificate: X509Certificate
)

/**
 * Generates and persists RSA-2048 ADB authentication keys and a standards-compliant
 * X.509 v3 self-signed certificate inside app-private storage (mode 0600).
 */
class AdbKeyStorage(private val keyDir: File) {

    private val privateKeyFile = File(keyDir, "adbkey.pk8")
    private val certificateFile = File(keyDir, "adbkey.cer")
    private val lock = Any()

    @Volatile
    private var cached: AdbIdentityKeys? = null

    fun getOrCreateKeys(): AdbIdentityKeys {
        cached?.let { return it }
        synchronized(lock) {
            cached?.let { return it }
            if (!keyDir.exists()) {
                keyDir.mkdirs()
                restrictDirectoryPermissions(keyDir)
            }

            if (privateKeyFile.exists() && certificateFile.exists()) {
                val loaded = runCatching { loadExistingKeys() }.getOrNull()
                if (loaded != null) {
                    cached = loaded
                    return loaded
                }
            }

            val generated = generateAndPersistKeys()
            cached = generated
            return generated
        }
    }

    fun hasPersistedKeys(): Boolean =
        privateKeyFile.exists() && privateKeyFile.length() > 0L &&
            certificateFile.exists() && certificateFile.length() > 0L

    private fun loadExistingKeys(): AdbIdentityKeys {
        val pkcs8Bytes = privateKeyFile.readBytes()
        val certBytes = certificateFile.readBytes()
        val keyFactory = KeyFactory.getInstance("RSA")
        val privateKey = keyFactory.generatePrivate(PKCS8EncodedKeySpec(pkcs8Bytes))
        val certFactory = CertificateFactory.getInstance("X.509")
        val cert = certFactory.generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
        cert.verify(cert.publicKey)
        return AdbIdentityKeys(privateKey = privateKey, certificate = cert)
    }

    private fun generateAndPersistKeys(): AdbIdentityKeys {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048, SecureRandom())
        val keyPair = generator.generateKeyPair()
        val cert = createSelfSignedCertificate(keyPair, commonName = "bgminject")

        privateKeyFile.writeBytes(keyPair.private.encoded)
        certificateFile.writeBytes(cert.encoded)
        restrictFilePermissions(privateKeyFile)
        restrictFilePermissions(certificateFile)

        return AdbIdentityKeys(privateKey = keyPair.private, certificate = cert)
    }

    private fun restrictFilePermissions(file: File) {
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
        runCatching { Os.chmod(file.path, 0x180) } // 0600
    }

    private fun restrictDirectoryPermissions(dir: File) {
        runCatching { Os.chmod(dir.path, 0x1C0) } // 0700
    }

    companion object {
        private val OID_SHA256_WITH_RSA = intArrayOf(1, 2, 840, 113549, 1, 1, 11)
        private val OID_COMMON_NAME = intArrayOf(2, 5, 4, 3)

        fun createSelfSignedCertificate(keyPair: KeyPair, commonName: String): X509Certificate {
            val now = Date()
            val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                time = now
                add(Calendar.YEAR, 20)
                if (get(Calendar.YEAR) > 2049) {
                    set(2049, Calendar.DECEMBER, 31, 23, 59, 59)
                }
            }
            val notAfter = cal.time

            val serial = BigInteger(63, SecureRandom()).abs().let {
                if (it == BigInteger.ZERO) BigInteger.ONE else it
            }

            val algId = derSequence(derOid(OID_SHA256_WITH_RSA), byteArrayOf(0x05, 0x00))
            val name = derSequence(
                derSet(
                    derSequence(
                        derOid(OID_COMMON_NAME),
                        derUtf8String(commonName)
                    )
                )
            )
            val validity = derSequence(
                derUtcTime(now),
                derUtcTime(notAfter)
            )
            val versionTag = derTaggedExplicit(0, derInteger(BigInteger.valueOf(2)))

            val tbsCertificate = derSequence(
                versionTag,
                derInteger(serial),
                algId,
                name,
                validity,
                name,
                keyPair.public.encoded
            )

            val signatureBytes = Signature.getInstance("SHA256withRSA").run {
                initSign(keyPair.private)
                update(tbsCertificate)
                sign()
            }

            val fullCertDer = derSequence(
                tbsCertificate,
                algId,
                derBitString(signatureBytes)
            )

            val certFactory = CertificateFactory.getInstance("X.509")
            val parsed = certFactory.generateCertificate(ByteArrayInputStream(fullCertDer)) as X509Certificate
            parsed.verify(keyPair.public)
            return parsed
        }

        private fun derSequence(vararg elements: ByteArray): ByteArray =
            wrapDer(0x30, concat(*elements))

        private fun derSet(vararg elements: ByteArray): ByteArray =
            wrapDer(0x31, concat(*elements))

        private fun derTaggedExplicit(tagNumber: Int, content: ByteArray): ByteArray =
            wrapDer(0xA0 or tagNumber, content)

        private fun derInteger(value: BigInteger): ByteArray =
            wrapDer(0x02, value.toByteArray())

        private fun derUtf8String(text: String): ByteArray =
            wrapDer(0x0C, text.toByteArray(Charsets.UTF_8))

        private fun derUtcTime(date: Date): ByteArray {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return wrapDer(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
        }

        private fun derBitString(bytes: ByteArray): ByteArray {
            val content = ByteArray(bytes.size + 1)
            content[0] = 0x00 // 0 unused bits
            System.arraycopy(bytes, 0, content, 1, bytes.size)
            return wrapDer(0x03, content)
        }

        private fun derOid(oid: IntArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(oid[0] * 40 + oid[1])
            for (i in 2 until oid.size) {
                var v = oid[i]
                if (v == 0) {
                    out.write(0)
                } else {
                    val stack = ArrayList<Int>()
                    while (v > 0) {
                        stack.add(v and 0x7F)
                        v = v ushr 7
                    }
                    for (j in stack.lastIndex downTo 0) {
                        val b = stack[j] or (if (j == 0) 0 else 0x80)
                        out.write(b)
                    }
                }
            }
            return wrapDer(0x06, out.toByteArray())
        }

        private fun wrapDer(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val len = content.size
            when {
                len < 0x80 -> out.write(len)
                len <= 0xFF -> {
                    out.write(0x81)
                    out.write(len)
                }
                len <= 0xFFFF -> {
                    out.write(0x82)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
                else -> {
                    out.write(0x83)
                    out.write((len ushr 16) and 0xFF)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
            }
            out.write(content)
            return out.toByteArray()
        }

        private fun concat(vararg arrays: ByteArray): ByteArray {
            val total = arrays.sumOf { it.size }
            val result = ByteArray(total)
            var offset = 0
            for (arr in arrays) {
                System.arraycopy(arr, 0, result, offset, arr.size)
                offset += arr.size
            }
            return result
        }
    }
}
