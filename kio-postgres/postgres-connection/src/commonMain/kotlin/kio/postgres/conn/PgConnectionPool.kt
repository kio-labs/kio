package kio.postgres.conn

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

fun CoroutineScope.PgConnectionPool(
    capacity: Int,
    newConnection: suspend CoroutineScope.() -> PgConnection
): PgConnectionPool {
    return PgConnectionPool(this, capacity, newConnection)
}

suspend fun <T> PgConnectionPool.useConnection(block: suspend (PgConnection) -> T): T {
    val connection = acquire()
    return try {
        block(connection)
    } finally {
        recycle(connection)
    }
}

class PgConnectionPool internal constructor(
    parentScope: CoroutineScope,
    private val capacity: Int,
    private val newConnection: suspend CoroutineScope.() -> PgConnection
) {
    private val poolJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val poolContext = parentScope.coroutineContext.minusKey(Job)
    private val poolScope = CoroutineScope(poolContext + poolJob)

    private var isClosed = false
    private val connectionPermits = Semaphore(permits = capacity)
    private val availableConnections = ArrayDeque<PgConnection>(capacity)
    private val connections = mutableSetOf<PgConnection>()

    suspend fun acquire(): PgConnection {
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

            val newConnection = withContext(poolContext) {
                poolScope.newConnection()
            }
            if (isClosed || !poolScope.isActive) {
                // Pool was closed in-between opening a new connection, close it and throw.
                runCatching { newConnection.close() }
                throw IllegalStateException("Connection pool is closed")
            }
            connections.add(newConnection)
            return newConnection
        } catch (t: Throwable) {
            connectionPermits.release()
            throw t
        }
    }

    suspend fun recycle(connection: PgConnection) {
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
