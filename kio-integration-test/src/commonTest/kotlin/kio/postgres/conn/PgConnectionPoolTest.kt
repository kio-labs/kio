package kio.postgres.conn

import kio.async.PollerFactory
import kio.async.runPollEventLoop
import kio.postgres.types.PgInt4
import kio.tls.withClientTls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

abstract class PgConnectionPoolTest {
    abstract val pollerFactory: PollerFactory

    @Serializable
    private data class BackendPidRow(val pid: PgInt4)

    @Test
    fun acquireReuseAndCapacityTest(): Unit = withTestPool(capacity = 2) { pool, createdCount ->
        val pids = (1..6).map {
            async {
                pool.useConnection { conn ->
                    delay(20.milliseconds)
                    conn.query<BackendPidRow>("select pg_backend_pid()").first().pid
                }
            }
        }.awaitAll()

        assertEquals(6, pids.size)
        assertTrue(createdCount() in 1..2, "Expected 1..2 created connections, got ${createdCount()}")
        assertTrue(pids.toSet().size <= 2, "Expected at most 2 distinct backend PIDs, got ${pids.toSet()}")
    }

    @Test
    fun poolContextIsIsolatedFromCallerTest(): Unit {
        var observedScopeName: String? = null
        var observedCurrentName: String? = null

        withTestPool(
            capacity = 1,
            createPoolScope = { CoroutineScope(coroutineContext + CoroutineName("pool-scope")) },
            onNewConnection = {
                observedScopeName = this.coroutineContext[CoroutineName]?.name
                observedCurrentName = currentCoroutineContext()[CoroutineName]?.name
            }
        ) { pool, _ ->
            val pid = withContext(CoroutineName("caller-scope")) {
                pool.useConnection { conn ->
                    conn.query<BackendPidRow>("select pg_backend_pid()").first().pid
                }
            }
            assertTrue(pid > 0)
            assertEquals("pool-scope", observedScopeName)
            assertEquals("pool-scope", observedCurrentName)
        }
    }

    @Test
    fun closePoolRejectsAcquireTest(): Unit = withTestPool(capacity = 2) { pool, _ ->
        val pid = pool.useConnection { conn ->
            conn.query<BackendPidRow>("select pg_backend_pid()").first().pid
        }
        assertTrue(pid > 0)

        pool.close()
        assertFailsWith<IllegalStateException> {
            pool.acquire()
        }
    }

    @Test
    fun cancelParentScopeCancelsPoolAndConnectionsTest(): Unit {
        lateinit var poolParentJob: Job

        withTestPool(
            capacity = 1,
            createPoolScope = {
                poolParentJob = Job(coroutineContext[Job])
                CoroutineScope(coroutineContext + poolParentJob)
            }
        ) { pool, _ ->
            val conn = pool.acquire()
            val pid = conn.query<BackendPidRow>("select pg_backend_pid()").first().pid
            assertTrue(pid > 0)
            pool.recycle(conn)

            poolParentJob.cancel()

            assertFailsWith<CancellationException> {
                pool.acquire()
            }
        }
    }

    private fun withTestPool(
        capacity: Int,
        host: String = getEnv("POSTGRES_HOST") ?: "127.0.0.1",
        createPoolScope: CoroutineScope.() -> CoroutineScope = { this },
        onNewConnection: suspend CoroutineScope.() -> Unit = {},
        block: suspend CoroutineScope.(pool: PgConnectionPool, createdCount: () -> Int) -> Unit
    ) = runPollEventLoop(pollerFactory) {
        val user = getEnv("POSTGRES_USER") ?: error("no value found: POSTGRES_USER")
        val password = getEnv("POSTGRES_PASSWORD") ?: error("no value found: POSTGRES_PASSWORD")
        val database = getEnv("POSTGRES_DB") ?: error("no value found: POSTGRES_DB")
        val port = getEnv("POSTGRES_PORT")?.toInt() ?: 5432

        withTimeout(5.seconds) {
            var created = 0
            val poolScope = createPoolScope()
            val pool = poolScope.PgConnectionPool(capacity) {
                created++
                onNewConnection()
                openPgConnection(
                    host = host,
                    port = port,
                    user = user,
                    password = password,
                    database = database,
                    tlsWrapper = { it.withClientTls(host) },
                )
            }
            try {
                block(pool) { created }
            } finally {
                pool.close()
            }
        }
    }
}
