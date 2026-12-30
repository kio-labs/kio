package kio.http.client

import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kio.http.method
import kio.async.AsyncRawSink
import kio.async.AsyncRawSource
import kio.async.inMemoryAsyncBuffer
import kio.async.io.AsyncRawConnection
import kio.async.io.buffered
import kio.async.io.openInMemoryPipe
import kio.async.readString
import kio.http.Route
import kio.http.get
import kio.http.http1Connection
import kio.http.post
import kio.http.respondText
import kio.http.responseAsync
import kio.logger.CoroutineLoggingBackend
import kio.logger.LogLevel
import kio.logger.LoggingBackEnd
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.io.Buffer
import kotlinx.io.writeString
import kotlin.test.Test
import kotlin.test.assertEquals

class HttpClientTest {
    @Test
    fun keepAliveAndStreamingRequestsOverHttp1Connection() = runTest {
        withInMemoryServer(
            configure = {
                get("/hello") {
                    val name = it.requestHeaders["X-Name"] ?: "world"
                    it.respondText("hello,$name")
                }
                method(HttpMethod.Head, "/hello") {
                    it.respondText("")
                }
                post("/echo") {
                    val body = it.requestBody.readString()
                    it.respondText("echo:$body")
                }
                get("/stream") {
                    val data = Buffer().apply { writeString("streamed-body") }.inMemoryAsyncBuffer()
                    it.responseAsync(data, HttpStatusCode.OK)
                }
            }
        ) { conn ->
            // Reuse the same HttpClientConnection across multiple requests (keep-alive)
            val getResp = conn.get("/hello", headersOf("X-Name", "kio"))
            assertEquals(200, getResp.status)
            assertEquals("hello,kio", getResp.readText())

            // Close unread body before sending the next request
            val ignoredResp = conn.get("/hello")
            assertEquals(200, ignoredResp.status)
            ignoredResp.body.close()

            val postBody = Buffer().apply { writeString("ping-payload") }
            val postResp = conn.post("/echo", postBody)
            assertEquals(200, postResp.status)
            assertEquals("echo:ping-payload", postResp.readText())

            val chunkedSource = Buffer().apply { writeString("chunked-req") }.inMemoryAsyncBuffer()
            val chunkedPostResp = conn.request(HttpMethod.Post, "/echo", body = chunkedSource)
            assertEquals(200, chunkedPostResp.status)
            assertEquals("echo:chunked-req", chunkedPostResp.readText())

            val headResp = conn.request(HttpMethod.Head, "/hello")
            assertEquals(200, headResp.status)
            assertEquals("", headResp.readText())

            val notFoundResp = conn.get("/missing")
            assertEquals(404, notFoundResp.status)
            assertEquals("", notFoundResp.readText())

            // Streaming response without Content-Length closes the connection
            val streamResp = conn.get("/stream")
            assertEquals(200, streamResp.status)
            assertEquals("streamed-body", streamResp.readText())
        }
    }

    private suspend fun withInMemoryServer(
        configure: suspend Route.() -> Unit,
        block: suspend (HttpClientConnection) -> Unit,
    ) = coroutineScope {
        val route = Route()
        route.configure()

        val clientToServer = openInMemoryPipe()
        val serverToClient = openInMemoryPipe()

        val clientRaw = object : AsyncRawConnection {
            override val source: AsyncRawSource = serverToClient.source
            override val sink: AsyncRawSink = clientToServer.sink
            override suspend fun close() {
                clientToServer.sink.close()
                serverToClient.source.close()
            }
        }

        val serverRaw = object : AsyncRawConnection {
            override val source: AsyncRawSource = clientToServer.source
            override val sink: AsyncRawSink = serverToClient.sink
            override suspend fun close() {
                serverToClient.sink.close()
                clientToServer.source.close()
            }
        }

        val serverConn = serverRaw.buffered()
        val serverJob = launch(CoroutineLoggingBackend(NoOpLoggingBackEnd)) {
            try {
                route.http1Connection(serverConn)
            } finally {
                serverConn.close()
            }
        }

        val clientConn = clientRaw.buffered().asHttp1ClientConnection(hostHeader = "localhost:8080")
        try {
            block(clientConn)
        } finally {
            clientConn.close()
            serverJob.join()
        }
    }

    private object NoOpLoggingBackEnd : LoggingBackEnd {
        override suspend fun log(
            name: String,
            level: LogLevel,
            message: String,
            cause: Throwable?,
            fields: Map<String, Any?>,
        ) = Unit
    }
}
