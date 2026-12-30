package kio.http.client

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

fun CoroutineScope.HttpClientConnectionPool(
    capacity: Int,
    newConnection: suspend CoroutineScope.() -> HttpClientConnection,
): HttpClientConnectionPool {
    require(capacity > 0) { "Pool capacity must be positive, got $capacity" }
    return HttpClientConnectionPool(this, capacity, newConnection)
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
    private val newConnection: suspend CoroutineScope.() -> HttpClientConnection,
) {
    private val poolJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val poolContext = parentScope.coroutineContext.minusKey(Job)
    private val poolScope = CoroutineScope(poolContext + poolJob)

    private var isClosed = false
    private val connectionPermits = Semaphore(permits = capacity)
    private val availableConnections = ArrayDeque<HttpClientConnection>(capacity)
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
                if (candidate.isUsable()) {
                    return candidate
                }
                connections.remove(candidate)
                runCatching { candidate.close() }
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
            availableConnections.addLast(connection)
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
