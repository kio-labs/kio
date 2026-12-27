package kio.tls

import kio.async.buffered
import kio.async.io.AsyncRawConnection
import kio.async.io.buffered
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.InetAddress
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.Status
import kotlin.math.max

actual fun AsyncRawConnection.withClientTls(
    host: String,
    alpnProtos: List<String>,
): SslConnection = JvmSslClientConnection(host, alpnProtos, this)

actual fun AsyncRawConnection.withServerTls(
    certificate: CertificateFile,
    privateKeyFile: CertificateFile,
    supportAlpnProtocols: List<String>,
): SslConnection = JvmSslServerConnection(certificate, privateKeyFile, supportAlpnProtocols, this)

internal abstract class JvmSslConnectionBase(
    rawConnection: AsyncRawConnection,
    protected val engine: SSLEngine,
) : SslConnection {
    private val bufferedConnection = rawConnection.buffered()
    private val handshakeMutex = Mutex()
    private var handshakeDone = false

    private val netIn = BufferHolder(
        ByteBuffer.allocate(max(engine.session.packetBufferSize, 16384)).apply { flip() }
    )
    private val appIn = BufferHolder(
        ByteBuffer.allocate(max(engine.session.applicationBufferSize, 16384)).apply { flip() }
    )

    override val source = JvmSslSource(
        engine = engine,
        source = bufferedConnection.source,
        netIn = netIn,
        appIn = appIn,
    ).withReadHook(::doHandshakeIfNeeded).buffered()

    override val sink = JvmSslSink(
        engine = engine,
        sink = bufferedConnection.sink,
    ).withWriteHook(::doHandshakeIfNeeded).buffered()

    override suspend fun handShake() {
        doHandshakeIfNeeded()
    }

    override fun getSelectedAlpn(): String? {
        if (!handshakeDone) return null
        return engine.applicationProtocol?.takeIf { it.isNotEmpty() }
    }

    override fun getTLSCertificateHash(): ByteArray {
        val certificates = try {
            engine.session.peerCertificates
        } catch (e: Exception) {
            throw TlsException("TLS peer did not provide a certificate", e)
        }
        val certificate = certificates.firstOrNull() as? X509Certificate
            ?: throw TlsException("TLS peer did not provide an X.509 certificate")

        val digestAlgorithm = resolveRfc5929DigestAlgorithm(certificate.sigAlgName)
        return try {
            MessageDigest.getInstance(digestAlgorithm).digest(certificate.encoded)
        } catch (e: Exception) {
            throw TlsException("Could not calculate TLS server certificate hash", e)
        }
    }

    override suspend fun close() {
        try {
            engine.closeOutbound()
            val closeOut = ByteBuffer.allocate(max(engine.session.packetBufferSize, 1024))
            val empty = ByteBuffer.allocate(0)
            while (!engine.isOutboundDone) {
                closeOut.clear()
                val res = engine.wrap(empty, closeOut)
                if (res.bytesProduced() > 0) {
                    closeOut.flip()
                    writeByteBufferToSink(closeOut, bufferedConnection.sink)
                }
                if (res.status == Status.CLOSED || res.bytesProduced() == 0) break
            }
            bufferedConnection.sink.flush()
        } catch (_: Exception) {
            // Best-effort close_notify
        } finally {
            bufferedConnection.close()
        }
    }

    private suspend fun doHandshakeIfNeeded() {
        if (handshakeDone) return
        handshakeMutex.withLock {
            if (handshakeDone) return
            doHandshake(engine, bufferedConnection, netIn, appIn)
            handshakeDone = true
        }
    }
}

internal class JvmSslClientConnection(
    host: String,
    alpnProtos: List<String>,
    rawConnection: AsyncRawConnection,
) : JvmSslConnectionBase(
    rawConnection = rawConnection,
    engine = createClientEngine(host, alpnProtos),
)

internal class JvmSslServerConnection(
    certificate: CertificateFile,
    privateKeyFile: CertificateFile,
    supportAlpnProtocols: List<String>,
    rawConnection: AsyncRawConnection,
) : JvmSslConnectionBase(
    rawConnection = rawConnection,
    engine = createServerEngine(certificate, privateKeyFile, supportAlpnProtocols),
)

private fun createClientEngine(host: String, alpnProtos: List<String>): SSLEngine {
    val sslContext = SSLContext.getDefault()
    val engine = sslContext.createSSLEngine(host, -1)
    engine.useClientMode = true

    val params = engine.sslParameters
    params.endpointIdentificationAlgorithm = "HTTPS"
    if (alpnProtos.isNotEmpty()) {
        params.applicationProtocols = alpnProtos.toTypedArray()
    }
    if (!isIpLiteral(host)) {
        params.serverNames = listOf(SNIHostName(host))
    }
    engine.sslParameters = params
    return engine
}

private fun createServerEngine(
    certificate: CertificateFile,
    privateKeyFile: CertificateFile,
    supportAlpnProtocols: List<String>,
): SSLEngine {
    val sslContext = createServerSslContext(certificate, privateKeyFile)
    val engine = sslContext.createSSLEngine()
    engine.useClientMode = false

    if (supportAlpnProtocols.isNotEmpty()) {
        engine.setHandshakeApplicationProtocolSelector { _, clientProtocols ->
            clientProtocols.firstOrNull { it in supportAlpnProtocols }
        }
    }
    return engine
}

private fun isIpLiteral(host: String): Boolean {
    if (host.isEmpty()) return false
    // IPv6 literals contain ':' and IPv4 literals contain only digits and '.'
    if (':' in host) return true
    if (host.all { it in '0'..'9' || it == '.' }) {
        return try {
            InetAddress.getByName(host) != null
        } catch (_: Exception) {
            false
        }
    }
    return false
}

/**
 * Resolves the hash algorithm for RFC 5929 tls-server-end-point channel binding:
 * MD5 and SHA-1 must be upgraded to SHA-256; other SHA-2 algorithms use their own digest.
 */
private fun resolveRfc5929DigestAlgorithm(sigAlgName: String): String {
    val upper = sigAlgName.uppercase()
    return when {
        upper.contains("MD5") || upper.contains("SHA1") || upper.contains("SHA-1") -> "SHA-256"
        upper.contains("SHA512") || upper.contains("SHA-512") -> "SHA-512"
        upper.contains("SHA384") || upper.contains("SHA-384") -> "SHA-384"
        upper.contains("SHA256") || upper.contains("SHA-256") -> "SHA-256"
        upper.contains("SHA224") || upper.contains("SHA-224") -> "SHA-224"
        else -> throw TlsException("Unsupported TLS certificate signature algorithm: $sigAlgName")
    }
}
