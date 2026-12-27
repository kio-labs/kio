package kio.tls

import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

internal fun createServerSslContext(
    certificate: CertificateFile,
    privateKeyFile: CertificateFile,
): SSLContext {
    try {
        val certificates = loadCertificates(certificate)
        if (certificates.isEmpty()) {
            throw TlsException("No certificates found in ${certificate.file}")
        }
        val privateKey = loadPrivateKey(privateKeyFile)

        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("server", privateKey, CharArray(0), certificates.toTypedArray())
        }

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, CharArray(0))
        }

        return SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, null)
        }
    } catch (e: TlsException) {
        throw e
    } catch (e: Exception) {
        throw TlsException("Failed to initialize server SSLContext: ${e.message}", e)
    }
}

internal fun loadCertificates(certificate: CertificateFile): List<X509Certificate> {
    val bytes = File(certificate.file).readBytes()
    val certFactory = CertificateFactory.getInstance("X.509")
    return when (certificate.type) {
        CertificateFileType.PEM, CertificateFileType.ASN1 -> {
            certFactory.generateCertificates(ByteArrayInputStream(bytes))
                .map { it as X509Certificate }
        }
    }
}

private fun loadPrivateKey(privateKeyFile: CertificateFile): PrivateKey {
    val rawBytes = File(privateKeyFile.file).readBytes()
    val pkcs8Bytes = when (privateKeyFile.type) {
        CertificateFileType.ASN1 -> rawBytes
        CertificateFileType.PEM -> decodePemPrivateKey(rawBytes.decodeToString())
    }
    return buildPrivateKeyFromPkcs8(pkcs8Bytes)
}

private fun decodePemPrivateKey(pem: String): ByteArray {
    val pkcs8Header = "-----BEGIN PRIVATE KEY-----"
    val pkcs1RsaHeader = "-----BEGIN RSA PRIVATE KEY-----"

    return when {
        pem.contains(pkcs8Header) -> extractPemBody(pem, pkcs8Header, "-----END PRIVATE KEY-----")
        pem.contains(pkcs1RsaHeader) -> {
            val pkcs1Bytes = extractPemBody(pem, pkcs1RsaHeader, "-----END RSA PRIVATE KEY-----")
            wrapPkcs1RsaInPkcs8(pkcs1Bytes)
        }
        else -> throw TlsException("Unsupported PEM private key format (expected PKCS#8 or PKCS#1 RSA)")
    }
}

private fun extractPemBody(pem: String, beginMarker: String, endMarker: String): ByteArray {
    val start = pem.indexOf(beginMarker)
    val end = pem.indexOf(endMarker, start + beginMarker.length)
    if (start < 0 || end < 0) {
        throw TlsException("Malformed PEM block: missing $beginMarker / $endMarker")
    }
    val base64 = pem.substring(start + beginMarker.length, end)
        .replace("\\s+".toRegex(), "")
    return Base64.getDecoder().decode(base64)
}

private fun buildPrivateKeyFromPkcs8(pkcs8Bytes: ByteArray): PrivateKey {
    val spec = PKCS8EncodedKeySpec(pkcs8Bytes)
    val algorithms = listOf("RSA", "EC", "Ed25519")
    var lastError: Exception? = null
    for (alg in algorithms) {
        try {
            return KeyFactory.getInstance(alg).generatePrivate(spec)
        } catch (e: Exception) {
            lastError = e
        }
    }
    throw TlsException("Unsupported private key algorithm", lastError)
}

/**
 * Wraps a PKCS#1 RSAPrivateKey DER byte array in a PKCS#8 PrivateKeyInfo envelope
 * so standard JDK KeyFactory("RSA") can parse it without third-party dependencies.
 */
private fun wrapPkcs1RsaInPkcs8(pkcs1: ByteArray): ByteArray {
    // SEQUENCE { INTEGER 0, SEQUENCE { OID 1.2.840.113549.1.1.1, NULL }, OCTET STRING pkcs1 }
    val rsaAlgorithmIdentifier = byteArrayOf(
        0x30, 0x0d,
        0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01,
        0x05, 0x00,
    )
    val version = byteArrayOf(0x02, 0x01, 0x00)
    val octetHeader = encodeDerTagAndLength(0x04, pkcs1.size)
    val innerSize = version.size + rsaAlgorithmIdentifier.size + octetHeader.size + pkcs1.size
    val seqHeader = encodeDerTagAndLength(0x30, innerSize)

    return ByteArray(seqHeader.size + innerSize).apply {
        var offset = 0
        seqHeader.copyInto(this, offset); offset += seqHeader.size
        version.copyInto(this, offset); offset += version.size
        rsaAlgorithmIdentifier.copyInto(this, offset); offset += rsaAlgorithmIdentifier.size
        octetHeader.copyInto(this, offset); offset += octetHeader.size
        pkcs1.copyInto(this, offset)
    }
}

private fun encodeDerTagAndLength(tag: Int, length: Int): ByteArray {
    return when {
        length < 0x80 -> byteArrayOf(tag.toByte(), length.toByte())
        length <= 0xff -> byteArrayOf(tag.toByte(), 0x81.toByte(), length.toByte())
        length <= 0xffff -> byteArrayOf(tag.toByte(), 0x82.toByte(), (length shr 8).toByte(), length.toByte())
        else -> byteArrayOf(
            tag.toByte(),
            0x83.toByte(),
            (length shr 16).toByte(),
            (length shr 8).toByte(),
            length.toByte(),
        )
    }
}
