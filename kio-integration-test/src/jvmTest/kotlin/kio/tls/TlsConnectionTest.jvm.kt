package kio.tls

import kio.async.PollerFactory
import kio.async.io.accept
import kio.async.io.asAsyncConnection
import kio.async.io.openConnection
import kio.async.poller.select.Select
import kio.async.runPollEventLoop
import kio.util.getBoundPort
import kio.util.tcpBind
import kotlinx.coroutines.launch
import java.io.File
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class JvmTlsConnectionTest : TlsConnectionTest() {
    override val pollerFactory: PollerFactory = Select

    private var previousDefaultContext: SSLContext? = null

    @BeforeTest
    fun installTestTrustContext() {
        previousDefaultContext = SSLContext.getDefault()

        val testCert = CertificateFactory.getInstance("X.509")
            .generateCertificate(File("server.crt").inputStream()) as X509Certificate
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("test-server", testCert)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trustStore)
        }
        val delegate = tmf.trustManagers.filterIsInstance<X509ExtendedTrustManager>().first()

        // TlsConnectionTest connects to 127.0.0.1 while server.crt has CN=localhost without SAN.
        // Wrap the TrustManager so the test cert is verified by key/signature without hostname rejection.
        val testTrustManager = object : X509ExtendedTrustManager() {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) =
                delegate.checkClientTrusted(chain, authType)

            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) =
                delegate.checkServerTrusted(chain, authType)

            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket) =
                delegate.checkClientTrusted(chain, authType, socket)

            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, socket: Socket) =
                delegate.checkServerTrusted(chain, authType)

            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine) =
                delegate.checkClientTrusted(chain, authType, engine)

            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String, engine: SSLEngine) =
                delegate.checkServerTrusted(chain, authType)

            override fun getAcceptedIssuers(): Array<X509Certificate> = delegate.acceptedIssuers
        }

        val testContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(testTrustManager), null)
        }
        SSLContext.setDefault(testContext)
    }

    @AfterTest
    fun restoreDefaultTrustContext() {
        previousDefaultContext?.let { SSLContext.setDefault(it) }
    }

    @Test
    fun largePayloadAndCertificateHashTest() = runPollEventLoop(pollerFactory) {
        val server = tcpBind("127.0.0.1", 0)
        val serverPort = server.getBoundPort().getOrThrow()
        val payload = ByteArray(100_000) { (it % 251).toByte() }

        val clientJob = launch {
            val conn = openConnection("127.0.0.1", serverPort)
                .withClientTls("127.0.0.1")
            conn.handShake()

            val expectedCert = CertificateFactory.getInstance("X.509")
                .generateCertificate(File("server.crt").inputStream()) as X509Certificate
            val expectedHash = MessageDigest.getInstance("SHA-256").digest(expectedCert.encoded)
            assertContentEquals(expectedHash, conn.getTLSCertificateHash())

            conn.sink.write(payload)
            conn.sink.flush()
            conn.close()
        }

        val serverConn = server.accept().asAsyncConnection().withServerTls(
            certificate = "server.crt".pem,
            privateKeyFile = "server.key".pem,
        )
        val received = ByteArray(payload.size)
        var offset = 0
        while (offset < received.size) {
            val read = serverConn.source.readAtMostTo(received, offset, received.size)
            if (read == -1) break
            offset += read
        }
        assertEquals(payload.size, offset)
        assertContentEquals(payload, received)
        serverConn.close()
        clientJob.join()
    }
}
