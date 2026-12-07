package kio.postgres.conn

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

fun CoroutineScope.PgConnectionPool(
    capacity: Int,
    newConnection: suspend CoroutineScope.() -> PgConnection
): PgConnectionPool {
    return InternalPgConnectionPool(this, capacity, newConnection)
}

interface PgConnectionPool {
    suspend fun acquire(): PgConnection

    fun recycle(connection: PgConnection)

    suspend fun close()
}

suspend fun <T> PgConnectionPool.useConnection(block: suspend (PgConnection) -> T): T {
    this as InternalPgConnectionPool
    val connection = acquire()
    return try {
        block(connection)
    } finally {
        recycle(connection)
    }
}

@PublishedApi
internal class InternalPgConnectionPool(
    parentScope: CoroutineScope,
    private val capacity: Int,
    private val newConnection: suspend CoroutineScope.() -> PgConnection
): PgConnectionPool {
    private val poolJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val poolContext = parentScope.coroutineContext.minusKey(Job)
    private val poolScope = CoroutineScope(poolContext + poolJob)

    var isClosed = false
        private set

    private var size = 0
    private val connectionPermits = Semaphore(permits = capacity)
    private val availableConnections = ArrayDeque<PgConnection>(capacity)
    private val connections = arrayOfNulls<PgConnection>(capacity)

    override suspend fun acquire(): PgConnection {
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

            if (availableConnections.isNotEmpty()) {
                return availableConnections.removeLast()
            }
            check(size < capacity)

            val newConnection = withContext(poolContext) {
                poolScope.newConnection()
            }
            if (isClosed || !poolScope.isActive) {
                // Pool was closed in-between opening a new connection, close it and throw.
                newConnection.close()
                throw IllegalStateException("Connection pool is closed")
            }
            connections[size++] = newConnection
            return newConnection
        } catch (t: Throwable) {
            connectionPermits.release()
            throw t
        }
    }

    override fun recycle(connection: PgConnection) {
        availableConnections.addLast(connection)
        connectionPermits.release()
    }

    override suspend fun close() {
        if (isClosed) return
        isClosed = true
        try {
            for (i in connections.indices) {
                connections[i]?.also {
                    connections[i] = null
                    it.close()
                }
            }
        } finally {
            poolJob.cancel()
        }
    }
}
