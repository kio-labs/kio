package kio.http.client

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

fun CoroutineScope.HttpClientConnectionPool(
    capacity: Int,
    maxIdleTime: Duration? = null,
    newConnection: suspend CoroutineScope.() -> HttpClientConnection,
): HttpClientConnectionPool {
    require(capacity > 0) { "Pool capacity must be positive, got $capacity" }
    require(maxIdleTime == null || maxIdleTime > Duration.ZERO) {
        "Pool maxIdleTime must be positive, got $maxIdleTime"
    }
    return HttpClientConnectionPool(this, capacity, maxIdleTime, TimeSource.Monotonic, newConnection)
}

suspend fun <T> HttpClientConnectionPool.useConnection(block: suspend (HttpClientConnection) -> T): T {
    val connection = acquire()
    return try {
        block(connection)
    } finally {
        withContext(NonCancellable) {
            recycle(connection)
        }
    }
}

// TODO: Support HTTP/2 multiplexed connections (multiple concurrent streams per connection without exclusive acquire/recycle).
class HttpClientConnectionPool internal constructor(
    parentScope: CoroutineScope,
    private val capacity: Int,
    private val maxIdleTime: Duration? = null,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val newConnection: suspend CoroutineScope.() -> HttpClientConnection,
) {
    private data class PooledConnection(
        val connection: HttpClientConnection,
        val idleSince: TimeMark,
    )

    private val poolJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val poolContext = parentScope.coroutineContext.minusKey(Job)
    private val poolScope = CoroutineScope(poolContext + poolJob)

    private var isClosed = false
    private val connectionPermits = Semaphore(permits = capacity)
    private val availableConnections = ArrayDeque<PooledConnection>(capacity)
    private val connections = mutableSetOf<HttpClientConnection>()

    suspend fun acquire(): HttpClientConnection {
        if (isClosed) {
            throw IllegalStateException("Connection pool is closed")
        }
        poolScope.ensureActive()
        connectionPermits.acquire()

        try {
            if (isClosed) {
                throw IllegalStateException("Connection pool is closed")
            }
            poolScope.ensureActive()

            while (availableConnections.isNotEmpty()) {
                val candidate = availableConnections.removeLast()
                val expired = maxIdleTime != null && candidate.idleSince.elapsedNow() >= maxIdleTime
                if (!expired && candidate.connection.isUsable()) {
                    return candidate.connection
                }
                connections.remove(candidate.connection)
                runCatching { candidate.connection.close() }
                if (isClosed) {
                    throw IllegalStateException("Connection pool is closed")
                }
                poolScope.ensureActive()
            }
            check(connections.size < capacity)

            val created = withContext(poolContext) {
                poolScope.newConnection()
            }
            if (isClosed || !poolScope.isActive) {
                runCatching { created.close() }
                throw IllegalStateException("Connection pool is closed")
            }
            connections.add(created)
            return created
        } catch (t: Throwable) {
            connectionPermits.release()
            throw t
        }
    }

    suspend fun recycle(connection: HttpClientConnection) {
        val shouldClose = isClosed || !connection.isUsable()
        if (shouldClose) {
            connections.remove(connection)
        } else {
            availableConnections.addLast(PooledConnection(connection, timeSource.markNow()))
        }
        connectionPermits.release()

        if (shouldClose) {
            runCatching { connection.close() }
        }
    }

    suspend fun close() {
        if (isClosed) return
        isClosed = true
        availableConnections.clear()
        val toClose = connections.toList()
        connections.clear()
        try {
            toClose.forEach { runCatching { it.close() } }
        } finally {
            poolJob.cancel()
        }
    }
}
