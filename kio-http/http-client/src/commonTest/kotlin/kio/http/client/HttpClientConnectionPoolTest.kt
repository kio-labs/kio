package kio.http.client

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kio.async.AsyncRawSink
import kio.async.AsyncRawSource
import kio.async.inMemoryAsyncBuffer
import kio.async.io.AsyncRawConnection
import kio.async.io.buffered
import kio.async.io.openInMemoryPipe
import kio.http.Route
import kio.http.get
import kio.http.http1Connection
import kio.http.post
import kio.http.respondText
import kio.http.responseAsync
import kio.logger.CoroutineLoggingBackend
import kio.logger.LogLevel
import kio.logger.LoggingBackEnd
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.io.Buffer
import kotlinx.io.EOFException
import kotlinx.io.writeString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

class HttpClientConnectionPoolTest {
    @Test
    fun acquireReuseAndCapacityTest() = runTest {
        withTestPool(
            capacity = 2,
            configure = {
                get("/ping") {
                    it.respondText("pong")
                }
            },
        ) { pool, createdCount, _ ->
            val responses = (1..6).map {
                async {
                    pool.useConnection { conn ->
                        delay(20.milliseconds)
                        conn.get("/ping").readText()
                    }
                }
            }.awaitAll()

            assertEquals(List(6) { "pong" }, responses)
            assertTrue(createdCount() in 1..2, "Expected 1..2 created connections, got ${createdCount()}")
        }
    }

    @Test
    fun poolRequestRecyclesAfterBodyReadAndEarlyClose() = runTest {
        withTestPool(
            capacity = 1,
            configure = {
                get("/item") {
                    val id = it.requestHeaders["X-Id"] ?: "0"
                    it.respondText("item-$id")
                }
                post("/echo") {
                    it.respondText("echo")
                }
            },
        ) { pool, createdCount, _ ->
            val r1 = pool.useConnection { conn ->
                conn.get("/item", headersOf("X-Id", "1")).readText()
            }
            assertEquals("item-1", r1)

            // Early close without reading body should still mark body consumed and recycle connection
            pool.useConnection { conn ->
                val r2 = conn.get("/item", headersOf("X-Id", "2"))
                assertEquals(200, r2.status)
                r2.body.close()
            }

            val r3 = pool.useConnection { conn ->
                conn.post("/echo", Buffer().apply { writeString("hi") }).readText()
            }
            assertEquals("echo", r3)

            assertEquals(1, createdCount())
        }
    }

    @Test
    fun useConnectionUnconsumedBodyClosesConnectionOnRecycle() = runTest {
        withTestPool(
            capacity = 1,
            configure = {
                get("/first") {
                    it.respondText("ignored-payload")
                }
                get("/second") {
                    it.respondText("ok")
                }
            },
        ) { pool, createdCount, closedCount ->
            pool.useConnection { conn ->
                val resp = conn.get("/first")
                assertEquals(200, resp.status)
                // Intentionally do not read or close resp.body
            }
            assertEquals(1, closedCount())

            val second = pool.useConnection { conn ->
                conn.get("/second").readText()
            }
            assertEquals("ok", second)
            assertEquals(2, createdCount())
        }
    }

    @Test
    fun nonReusableConnectionIsClosedAndReplaced() = runTest {
        withTestPool(
            capacity = 1,
            configure = {
                get("/close-me") {
                    it.respondText(
                        "bye",
                        configHeaders = { set(HttpHeaders.Connection, "close") },
                    )
                }
                get("/stream") {
                    val data = Buffer().apply { writeString("streamed") }.inMemoryAsyncBuffer()
                    it.responseAsync(data, HttpStatusCode.OK)
                }
                get("/ok") {
                    it.respondText("ok")
                }
            },
        ) { pool, createdCount, closedCount ->
            val r1 = pool.useConnection { it.get("/close-me").readText() }
            assertEquals("bye", r1)
            assertEquals(1, createdCount())
            assertEquals(1, closedCount())

            val r2 = pool.useConnection { it.get("/stream").readText() }
            assertEquals("streamed", r2)
            assertEquals(2, createdCount())
            assertEquals(2, closedCount())

            val r3 = pool.useConnection { it.get("/ok").readText() }
            assertEquals("ok", r3)
            assertEquals(3, createdCount())
        }
    }

    @Test
    fun closePoolRejectsAcquire() = runTest {
        withTestPool(
            capacity = 1,
            configure = {
                get("/ok") {
                    it.respondText("ok")
                }
            },
        ) { pool, _, _ ->
            assertEquals("ok", pool.useConnection { it.get("/ok").readText() })
            pool.close()
            assertFailsWith<IllegalStateException> {
                pool.acquire()
            }
        }
    }

    @Test
    fun failedRequestMarksConnectionUnusableAndEvictsFromPool() = runTest {
        var created = 0
        var closed = 0
        val serverJobs = mutableListOf<kotlinx.coroutines.Job>()
        lateinit var firstServerSink: AsyncRawSink

        val route = Route().apply {
            get("/ok") {
                it.respondText("ok")
            }
        }

        val pool = HttpClientConnectionPool(capacity = 1) {
            created++
            val clientToServer = openInMemoryPipe()
            val serverToClient = openInMemoryPipe()

            val clientRaw = object : AsyncRawConnection {
                override val source: AsyncRawSource = serverToClient.source
                override val sink: AsyncRawSink = clientToServer.sink
                override suspend fun close() {
                    closed++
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
            if (created == 1) {
                firstServerSink = serverToClient.sink
            }
            serverJobs += launch(CoroutineLoggingBackend(NoOpLoggingBackEnd)) {
                try {
                    route.http1Connection(serverConn)
                } catch (_: Throwable) {
                } finally {
                    serverConn.close()
                }
            }

            clientRaw.buffered().asHttp1ClientConnection(hostHeader = "localhost:8080")
        }

        try {
            assertEquals("ok", pool.useConnection { it.get("/ok").readText() })
            assertEquals(1, created)
            assertEquals(0, closed)

            // Simulate remote server closing the idle keep-alive connection (EOF on response read)
            firstServerSink.close()

            assertFailsWith<EOFException> {
                pool.useConnection { it.get("/ok").readText() }
            }
            assertEquals(1, closed)

            // Next request should open a fresh connection instead of reusing the dead one
            assertEquals("ok", pool.useConnection { it.get("/ok").readText() })
            assertEquals(2, created)
        } finally {
            pool.close()
            serverJobs.forEach { it.join() }
        }
    }

    @Test
    fun expiredIdleConnectionIsClosedAndReplaced() = runTest {
        val timeSource = TestTimeSource()
        withTestPool(
            capacity = 1,
            maxIdleTime = 30.seconds,
            timeSource = timeSource,
            configure = {
                get("/ok") {
                    it.respondText("ok")
                }
            },
        ) { pool, createdCount, closedCount ->
            assertEquals("ok", pool.useConnection { it.get("/ok").readText() })
            assertEquals(1, createdCount())
            assertEquals(0, closedCount())

            // Before maxIdleTime: connection is reused
            timeSource += 15.seconds
            assertEquals("ok", pool.useConnection { it.get("/ok").readText() })
            assertEquals(1, createdCount())
            assertEquals(0, closedCount())

            // At/past maxIdleTime: connection is evicted and replaced
            timeSource += 30.seconds
            assertEquals("ok", pool.useConnection { it.get("/ok").readText() })
            assertEquals(2, createdCount())
            assertEquals(1, closedCount())
        }
    }

    private suspend fun withTestPool(
        capacity: Int,
        maxIdleTime: Duration? = null,
        timeSource: TimeSource = TimeSource.Monotonic,
        configure: suspend Route.() -> Unit,
        block: suspend (HttpClientConnectionPool, createdCount: () -> Int, closedCount: () -> Int) -> Unit,
    ) = coroutineScope {
        val route = Route()
        route.configure()

        var created = 0
        var closed = 0
        val serverJobs = mutableListOf<kotlinx.coroutines.Job>()

        val pool = HttpClientConnectionPool(
            parentScope = this,
            capacity = capacity,
            maxIdleTime = maxIdleTime,
            timeSource = timeSource,
        ) {
            created++
            val clientToServer = openInMemoryPipe()
            val serverToClient = openInMemoryPipe()

            val clientRaw = object : AsyncRawConnection {
                override val source: AsyncRawSource = serverToClient.source
                override val sink: AsyncRawSink = clientToServer.sink
                override suspend fun close() {
                    closed++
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
            serverJobs += launch(CoroutineLoggingBackend(NoOpLoggingBackEnd)) {
                try {
                    route.http1Connection(serverConn)
                } catch (_: Throwable) {
                } finally {
                    serverConn.close()
                }
            }

            clientRaw.buffered().asHttp1ClientConnection(hostHeader = "localhost:8080")
        }

        try {
            block(pool, { created }, { closed })
        } finally {
            pool.close()
            serverJobs.forEach { it.join() }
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
