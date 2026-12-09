package kio.postgres.conn

import kio.async.AsyncSink
import kio.async.io.AsyncConnection
import kio.async.io.buffered
import kio.async.io.openConnection
import kio.postgres.protocol.ErrorField
import kio.postgres.protocol.Message
import kio.postgres.protocol.readMessage
import kio.postgres.protocol.writeBind
import kio.postgres.protocol.writeCancelRequest
import kio.postgres.protocol.writeCloseStatement
import kio.postgres.protocol.writeExecute
import kio.postgres.protocol.writeParse
import kio.postgres.protocol.writeQuery
import kio.postgres.protocol.writeSync
import kio.postgres.protocol.writeTerminate
import kio.postgres.types.PostgresFormat
import kio.postgres.types.formats
import kio.postgres.types.getFormat
import kio.postgres.types.getTypeOid
import kio.postgres.types.typeOids
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import kotlin.coroutines.CoroutineContext

interface PgStatement {
    val name: String
    suspend fun close()
}

suspend inline fun <reified P> PgConnection.prepare(sql: String, name: String): PgStatement {
    val parameterSerializer = PostgresFormat.serializersModule.serializer<P>()
    val paramTypes = parameterSerializer.typeOids()

    return withRequestCycle(
        true,
        sendQuery = {
            sink.writeParse(name, sql, paramTypes)
            sink.writeSync()
            sink.flush()
        },
        parseResult = {
            waitReadyOrThrow()
            InternalPgStatement(name, this)
        }
    )
}

data class PgNotification(
    val processId: Int,
    val channel: String,
    val message: String
)

inline fun <reified R> PgConnection.query(sql: String, crossinline parameters: PgParameterScope.() -> Unit): Flow<R> =
    query(sql, parameters, lock = true)

inline fun <reified R> PgConnection.query(sql: String): Flow<R> =
    query(sql, Unit, lock = true)

inline fun <reified P, reified R> PgConnection.query(sql: String, params: P): Flow<R> =
    query(sql, params, lock = true)

inline fun <reified R> PgConnection.query(stmt: PgStatement, crossinline parameters: PgParameterScope.() -> Unit): Flow<R> =
    query(stmt, parameters, lock = true)

inline fun <reified P, reified R> PgConnection.query(stmt: PgStatement, params: P): Flow<R> =
    query(stmt, params, lock = true)

suspend inline fun PgConnection.exec(sql: String): String =
    exec(sql, lock = true)

suspend fun PgConnection.exec(sql: String, parameters: PgParameterScope.() -> Unit): String =
    exec(sql, parameters, lock = true)

suspend inline fun <reified P> PgConnection.exec(sql: String, params: P): String =
    exec(sql, params, lock = true)

suspend inline fun <reified P> PgConnection.exec(stmt: PgStatement, params: P): String =
    exec(stmt, params, lock = true)

suspend fun PgConnection.exec(stmt: PgStatement, parameters: PgParameterScope.() -> Unit): String =
    exec(stmt, parameters, lock = true)

suspend fun PgConnection.waitNotification(): PgNotification {
    return notificationChannel.receive()
}

class PgConnection @PublishedApi internal constructor(
    parentContext: CoroutineContext,
    private val conn: AsyncConnection,
    private val parameterStatuses: MutableMap<String, String> = mutableMapOf(),
    private val host: String,
    private val port: Int,
    private val pid: Int,
    private val secretKey: ByteArray,
    private val onNotice: (PgException) -> Unit,
) : CoroutineScope {
    @PublishedApi internal val sink = conn.sink
    private val source = conn.source
    private val mutex = Mutex()

    private val connectionJob = Job(parentContext[Job])
    override val coroutineContext: CoroutineContext = parentContext + connectionJob

    private val messageChannel = Channel<Message>()
    internal val notificationChannel = Channel<PgNotification>(capacity = 64)

    private val messageDispatchJob = launchMessageDispatchLoop()

    private enum class ConnectionState {
        IDLE,
        BUSY,
        CLOSING,
    }

    private var state = ConnectionState.IDLE

    suspend fun sendCancelRequest() {
        withContext(NonCancellable) {
            val conn = openConnection(host, port).buffered()
            try {
                conn.sink.writeCancelRequest(processId = pid, secretKey = secretKey)
                conn.sink.flush()
            } finally {
                conn.close()
            }
        }
    }

    suspend fun close() = withContext(NonCancellable) {
        if (state == ConnectionState.CLOSING) return@withContext
        state = ConnectionState.CLOSING
        try {
            messageDispatchJob.cancelAndJoin()
            sink.writeTerminate()
            sink.flush()
        } finally {
            connectionJob.cancel()
            conn.close()
        }
    }

    private fun launchMessageDispatchLoop() = launch {
        try {
            while (true) {
                when (val msg = source.readMessage()) {
// Query result
                    Message.BindComplete,
                    Message.CloseComplete,
                    is Message.CommandComplete,
                    is Message.CopyData,
                    Message.CopyDone,
                    is Message.CopyInResponse,
                    is Message.CopyOutResponse,
                    is Message.DataRow,
                    Message.EmptyQueryResponse,
                    Message.NoData,
                    is Message.ParameterDescription,
                    Message.ParseComplete,
                    Message.PortalSuspended,
                    is Message.ReadyForQuery,
                    is Message.RowDescription -> messageChannel.send(msg)
                    is Message.ErrorResponse -> {
                        val isFatal = msg.errors.any {
                            (it is ErrorField.SeverityUnlocalized || it is ErrorField.Severity) &&
                                    (it.value == "FATAL" || it.value == "PANIC")
                        }
                        if (isFatal || (state != ConnectionState.BUSY && !mutex.isLocked)) {
                            val pgException = buildPgException(msg.errors)
                            messageChannel.close(pgException)
                            notificationChannel.close(pgException)
                            break
                        } else {
                            messageChannel.send(msg)
                        }
                    }
// Server notification
                    is Message.ParameterStatus -> parameterStatuses[msg.name] = msg.value
                    is Message.NoticeResponse -> onNotice(buildPgException(msg.errors))
                    is Message.NotificationResponse -> notificationChannel.send(PgNotification(msg.processId, msg.channel, msg.message))
// Ignore Authentication message
                    else -> Unit
                }
            }
        } catch (e: CancellationException) {
            messageChannel.close(e)
            notificationChannel.close(e)
            throw e
        } catch (e: Throwable) {
            messageChannel.close(e)
            notificationChannel.close(e)
        }
    }

    internal fun isUsable(): Boolean = state == ConnectionState.IDLE && messageDispatchJob.isActive && !mutex.isLocked

    @PublishedApi internal suspend fun readMessage() = messageChannel.receive()
        .also {
            if (it is Message.ReadyForQuery && state == ConnectionState.BUSY) {
                state = ConnectionState.IDLE
            }
        }

    @PublishedApi internal suspend fun <T> withLock(block: suspend () -> T): T {
        mutex.lock()
        return try {
            block()
        } finally {
            mutex.unlock()
        }
    }

    @PublishedApi internal suspend fun <T> withRequestCycle(lock: Boolean, sendQuery: suspend () -> Unit, parseResult: suspend () -> T) : T {

        suspend fun execute(): T {
            if (state == ConnectionState.CLOSING) {
                throw IllegalStateException("Connection is closed")
            }
            state = ConnectionState.BUSY

            withContext(NonCancellable) {
                sendQuery()
            }

            return try {
                currentCoroutineContext().ensureActive()
                parseResult()
            } finally {
                if (state == ConnectionState.BUSY) {
                    withContext(NonCancellable) { waitReadyOrThrow() }
                }
            }
        }

        return if (lock) {
            withLock { execute() }
        } else {
            execute()
        }
    }
}

class PgParameterScope {
    @PublishedApi
    internal val parameterFormats: MutableList<Short> = mutableListOf()
    @PublishedApi
    internal val parameterTypeOids: MutableList<Int> = mutableListOf()
    private val parameterBuffer = Buffer()
    private var parameterCount = 0

    @PublishedApi
    internal fun addParameter(format: Short, typeOid: Int, value: ByteArray) {
        parameterFormats.add(format)
        parameterTypeOids.add(typeOid)
        parameterBuffer.write(value)
        parameterCount++
    }

    @PublishedApi
    internal fun getParameterByteArray(): ByteArray {
        return parameterCount.toInt16ByteArray() + parameterBuffer.readByteArray()
    }

    private fun Int.toInt16ByteArray(): ByteArray {
        require(this in 0..0xFFFF)

        return byteArrayOf(
            (this shr 8).toByte(),
            this.toByte(),
        )
    }
}

inline fun <reified T> PgParameterScope.param(value: T, serializer: KSerializer<T>) {
    val format= getFormat(serializer.descriptor)
    val typeOid= getTypeOid(serializer.descriptor)
    val bytes = PostgresFormat.encodeToByteArray(serializer, value)
    addParameter(format, typeOid, bytes)
}

class PgException(
    val severity: String? = null,
    val severityUnlocalized: String? = null,
    val code: String? = null,
    val pgMessage: String? = null,
    val detail: String? = null,
    val hint: String? = null,
    val position: String? = null,
    val internalPosition: String? = null,
    val internalQuery: String? = null,
    val where: String? = null,
    val schemaName: String? = null,
    val tableName: String? = null,
    val columnName: String? = null,
    val dataTypeName: String? = null,
    val constraintName: String? = null,
    val file: String? = null,
    val line: String? = null,
    val routine: String? = null,
    val unknownFields: String? = null,
) : IOException() {
    override val message: String by lazy {
        buildString {
            appendLine()
            severity?.let { appendLine("Severity: $it") }
            severityUnlocalized?.let { appendLine("SeverityUnlocalized: $it") }
            code?.let { appendLine("Code: $it") }
            pgMessage?.let { appendLine("Message: $it") }
            detail?.let { appendLine("Detail: $it") }
            hint?.let { appendLine("Hint: $it") }
            position?.let { appendLine("Position: $it") }
            internalPosition?.let { appendLine("InternalPosition: $it") }
            internalQuery?.let { appendLine("InternalQuery: $it") }
            where?.let { appendLine("Where: $it") }
            schemaName?.let { appendLine("SchemaName: $it") }
            tableName?.let { appendLine("TableName: $it") }
            columnName?.let { appendLine("ColumnName: $it") }
            dataTypeName?.let { appendLine("DataTypeName: $it") }
            constraintName?.let { appendLine("ConstraintName: $it") }
            file?.let { appendLine("File: $it") }
            line?.let { appendLine("Line: $it") }
            routine?.let { appendLine("Routine: $it") }
            unknownFields?.let { appendLine("UnknownFields: $it") }
        }
    }
}

@PublishedApi
internal suspend fun PgConnection.exec(stmt: PgStatement, parameters: PgParameterScope.() -> Unit, lock: Boolean): String {
    val scope = PgParameterScope()
    scope.parameters()
    val values = scope.getParameterByteArray()
    val parameterFormats = scope.parameterFormats
    val resultFormats = listOf<Short>()

    return withRequestCycle(
        lock,
        sendQuery = {
            execStmt(sink, stmt.name, values, parameterFormats, resultFormats)
        },
        parseResult = {
            waitReadyAndCollectCommandTags().lastOrNull() ?: ""
        },
    )
}

@PublishedApi
internal suspend inline fun <reified P> PgConnection.exec(stmt: PgStatement, params: P, lock: Boolean): String {
    val parameterSerializer = PostgresFormat.serializersModule.serializer<P>()
    val values = PostgresFormat.encodeToByteArray(parameterSerializer, params)
    val parameterFormats = parameterSerializer.formats()
    val resultFormats = listOf<Short>()
    return withRequestCycle(
        lock,
        sendQuery = {
            execStmt(sink, stmt.name, values, parameterFormats, resultFormats)
        },
        parseResult = {
            waitReadyAndCollectCommandTags().lastOrNull() ?: ""
        }
    )
}

@PublishedApi
internal suspend inline fun <reified P> PgConnection.exec(sql: String, params: P, lock: Boolean): String {
    return withRequestCycle(
        lock,
        sendQuery = {
            sink.doQuery(sql, params, listOf(), true)
        },
        parseResult = {
            waitReadyAndCollectCommandTags().lastOrNull() ?: ""
        },
    )
}

@PublishedApi
internal inline fun <reified R> PgConnection.query(sql: String, crossinline parameters: PgParameterScope.() -> Unit, lock: Boolean): Flow<R> {
    val conn = this
    return flow {
        val resultSerializer = PostgresFormat.serializersModule.serializer<R>()
        withRequestCycle(
            lock,
            sendQuery = {
                conn.sink.doQuery(sql, parameters, resultSerializer.formats(), true)
            },
            parseResult = {
                emitRowUntilReadyOrThrow(conn, resultSerializer)
            },
        )
    }
}

@PublishedApi
internal inline fun <reified P, reified R> PgConnection.query(stmt: PgStatement, params: P, lock: Boolean): Flow<R> {
    val conn = this
    return flow {
        val parameterSerializer = PostgresFormat.serializersModule.serializer<P>()
        val resultSerializer = PostgresFormat.serializersModule.serializer<R>()
        val values = PostgresFormat.encodeToByteArray(parameterSerializer, params)
        val parameterFormats = parameterSerializer.formats()
        val resultFormats = resultSerializer.formats()
        withRequestCycle(
            lock,
            sendQuery = {
                execStmt(sink, stmt.name, values, parameterFormats, resultFormats)
            },
            parseResult = {
                emitRowUntilReadyOrThrow(conn, resultSerializer)
            },
        )
    }
}

@PublishedApi
internal inline fun <reified R> PgConnection.query(stmt: PgStatement, crossinline parameters: PgParameterScope.() -> Unit, lock: Boolean): Flow<R> {
    
    val conn = this
    return  flow {
        val scope = PgParameterScope()
        scope.parameters()
        val resultSerializer = PostgresFormat.serializersModule.serializer<R>()
        val resultFormats = resultSerializer.formats()
        val values = scope.getParameterByteArray()

        withRequestCycle(
            lock,
            sendQuery = {
                execStmt(sink, stmt.name, values, scope.parameterFormats, resultFormats)
            },
            parseResult = {
                emitRowUntilReadyOrThrow(conn, resultSerializer)
            }
        )
    }
}

@PublishedApi
internal suspend fun PgConnection.exec(sql: String, lock: Boolean): String {
    return withRequestCycle(
        lock,
        sendQuery = {
            sink.writeQuery(sql)
            sink.flush()
        },
        parseResult = {
            waitReadyAndCollectCommandTags().lastOrNull() ?: ""
        }
    )
}

@PublishedApi
internal suspend fun PgConnection.exec(
    sql: String,
    parameters: PgParameterScope.() -> Unit,
    lock: Boolean
): String {
    return withRequestCycle(
        lock,
        sendQuery = {
            sink.doQuery(sql, parameters, listOf(), true)
        },
        parseResult = {
            waitReadyAndCollectCommandTags().lastOrNull() ?: ""
        },
    )
}

@PublishedApi
internal inline fun <reified P, reified R> PgConnection.query(sql: String, params: P, lock: Boolean): Flow<R> {
    return flow {
        val resultSerializer = PostgresFormat.serializersModule.serializer<R>()
        withRequestCycle(
            lock,
            sendQuery = {
                sink.doQuery(sql, params, resultSerializer.formats(), true)
            },
            parseResult = {
                emitRowUntilReadyOrThrow(this@query, resultSerializer)
            }
        )
    }
}

@PublishedApi
internal suspend fun execStmt(
    sink: AsyncSink,
    stmtName: String,
    values: ByteArray,
    parameterFormats: List<Short>,
    resultFormats: List<Short>,
    sync: Boolean = true
) {
    sink.writeBind(
        statement = stmtName,
        formats = parameterFormats,
        values = values,
        resultFormat = resultFormats,
    )
    sink.writeExecute("")

    if (sync) {
        sink.writeSync()
        sink.flush()
    }
}

@PublishedApi
internal suspend inline fun <reified P> AsyncSink.doQuery(
    sql: String,
    params: P,
    resultFormats: List<Short>,
    sync: Boolean
) {
    val parameterSerializer = PostgresFormat.serializersModule.serializer<P>()
    val values = PostgresFormat.encodeToByteArray(parameterSerializer, params)
    val paramTypes = parameterSerializer.typeOids()
    val parameterFormats = parameterSerializer.formats()
    execParams(this, sql, values, paramTypes, parameterFormats, resultFormats, sync = sync)
}

@PublishedApi
internal suspend inline fun AsyncSink.doQuery(
    sql: String,
    crossinline parameters: PgParameterScope.() -> Unit,
    resultFormats: List<Short>,
    sync: Boolean
) {
    val scope = PgParameterScope()
    scope.parameters()
    val values = scope.getParameterByteArray()
    val paramTypes = scope.parameterTypeOids
    val parameterFormats = scope.parameterFormats
    execParams(this, sql, values, paramTypes, parameterFormats, resultFormats, sync = sync)
}

@PublishedApi
internal suspend fun execParams(
    sink: AsyncSink,
    sql: String,
    values: ByteArray,
    paramTypes: List<Int>,
    parameterFormats: List<Short>,
    resultFormats: List<Short>,
    sync: Boolean
) {
    sink.writeParse("", sql, paramTypes)
    sink.writeBind(
        formats = parameterFormats,
        values = values,
        resultFormat = resultFormats,
    )
    sink.writeExecute("")

    if (sync) {
        sink.writeSync()
        sink.flush()
    }
}

@PublishedApi
internal class InternalPgStatement(
    override val name: String,
    val conn: PgConnection
) : PgStatement {
    override suspend fun close() {
        conn.withRequestCycle(true,
            sendQuery = {
                conn.sink.writeCloseStatement(name)
                conn.sink.writeSync()
                conn.sink.flush()
            },
            parseResult = {
                conn.waitReadyOrThrow()
            },
        )
    }
}

@PublishedApi
internal suspend fun PgConnection.waitReadyAndCollectCommandTags(): List<String> {
    val commandTags = mutableListOf<String>()
    var error: Message.ErrorResponse? = null
    while (true) {
        when (val message = readMessage()) {
            is Message.ErrorResponse -> error = message
            is Message.CommandComplete -> commandTags.add(message.tag)
            is Message.ReadyForQuery -> if (error != null) throw buildPgException(error.errors) else break
            else -> {}
        }
    }

    return commandTags
}

@PublishedApi
internal suspend fun PgConnection.waitReadyOrThrow() {
    var error: Message.ErrorResponse? = null
    while (true) {
        when (val message = readMessage()) {
            is Message.ErrorResponse -> error = message
            is Message.ReadyForQuery -> if (error != null) throw buildPgException(error.errors) else break
            else -> {}
        }
    }
}

@PublishedApi
internal suspend fun <T> FlowCollector<T>.emitRowUntilReadyOrThrow(
    conn: PgConnection,
    resultSerializer: KSerializer<T>
) {
    var error: Message.ErrorResponse? = null
    while (true) {
        when (val message = conn.readMessage()) {
            is Message.DataRow -> emit(
                PostgresFormat.decodeFromByteArray(
                    resultSerializer,
                    message.byteArray
                )
            )

            is Message.ErrorResponse -> error = message
            is Message.ReadyForQuery -> if (error != null) throw buildPgException(error.errors) else break

            else -> {}
        }
    }
}

internal fun buildPgException(errors: Iterable<ErrorField>): PgException {
    var severity: String? = null
    var severityUnlocalized: String? = null
    var code: String? = null
    var pgMessage: String? = null
    var detail: String? = null
    var hint: String? = null
    var position: String? = null
    var internalPosition: String? = null
    var internalQuery: String? = null
    var where: String? = null
    var schemaName: String? = null
    var tableName: String? = null
    var columnName: String? = null
    var dataTypeName: String? = null
    var constraintName: String? = null
    var file: String? = null
    var line: String? = null
    var routine: String? = null
    var unknownFields: String? = null
    errors.forEach { errorField ->
        when (errorField) {
            is ErrorField.Severity -> severity = errorField.value
            is ErrorField.SeverityUnlocalized -> severityUnlocalized = errorField.value
            is ErrorField.Code -> code = errorField.value
            is ErrorField.Message -> pgMessage = errorField.value
            is ErrorField.Detail -> detail = errorField.value
            is ErrorField.Hint -> hint = errorField.value
            is ErrorField.Position -> position = errorField.value
            is ErrorField.InternalPosition -> internalPosition = errorField.value
            is ErrorField.InternalQuery -> internalQuery = errorField.value
            is ErrorField.Where -> where = errorField.value
            is ErrorField.SchemaName -> schemaName = errorField.value
            is ErrorField.TableName -> tableName = errorField.value
            is ErrorField.ColumnName -> columnName = errorField.value
            is ErrorField.DataTypeName -> dataTypeName = errorField.value
            is ErrorField.ConstraintName -> constraintName = errorField.value
            is ErrorField.File -> file = errorField.value
            is ErrorField.Line -> line = errorField.value
            is ErrorField.Routine -> routine = errorField.value
            is ErrorField.UnknownFields -> unknownFields = errorField.value
        }
    }
    return PgException(
        severity = severity,
        severityUnlocalized = severityUnlocalized,
        code = code,
        pgMessage = pgMessage,
        detail = detail,
        hint = hint,
        position = position,
        internalPosition = internalPosition,
        internalQuery = internalQuery,
        where = where,
        schemaName = schemaName,
        tableName = tableName,
        columnName = columnName,
        dataTypeName = dataTypeName,
        constraintName = constraintName,
        file = file,
        line = line,
        routine = routine,
        unknownFields = unknownFields,
    )
}
