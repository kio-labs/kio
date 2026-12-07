package kio.postgres.conn

import kio.async.AsyncSource
import kio.postgres.protocol.Message
import kio.postgres.protocol.writeCopyDone
import kio.postgres.protocol.writeCopyFail
import kio.postgres.protocol.writeQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.io.Sink
import kotlinx.io.Source

suspend fun PgConnection.copyFrom(sql: String, source: Source): String {
    return copyFromInternal(sql, { source.readAtMostTo(it) })
}

suspend fun PgConnection.copyFrom(sql: String, source: AsyncSource): String {
    return copyFromInternal(sql, { source.readAtMostTo(it) })
}

suspend fun PgConnection.copyTo(sql: String, sink: Sink) = withRequestCycle(
    true,
    sendQuery = {
        this@copyTo.sink.writeQuery(sql)
        this@copyTo.sink.flush()
    },
    parseResult = {
        var commandTag: String? = null
        while (true) {
            when (val msg = readMessage()) {
                Message.CopyDone -> {}
                is Message.CopyData -> {
                    sink.write(msg.data)
                }

                is Message.ReadyForQuery -> break
                is Message.CommandComplete -> commandTag = msg.tag
                is Message.ErrorResponse -> throw buildPgException(msg.errors)
                else -> {}
            }
        }

        commandTag ?: error("no command tag")
    }
)

private suspend fun PgConnection.copyFromInternal(
    sql: String,
    readFunc: suspend (ByteArray) -> Int
): String = withRequestCycle(
    lock = true,
    sendQuery = {
        sink.writeQuery(sql)
        sink.flush()
    },
    parseResult = {
        transferCopyIn(readFunc)
    }
)

private suspend inline fun PgConnection.transferCopyIn(
    crossinline readFunc: suspend (ByteArray) -> Int
): String = coroutineScope {
    // Wait copy in response
    var error: Message.ErrorResponse? = null
    while (true) {
        when (val message = readMessage()) {
            is Message.ErrorResponse -> error = message
            is Message.CopyInResponse -> if (error != null) throw buildPgException(error.errors) else break
            else -> {}
        }
    }

    val buf = ByteArray(8 * 1024)

    var readException: IOException? = null
    val sendJob = launch {
        try {
            while (true) {
                val read = readFunc(buf)

                if (read == -1) break

                sink.writeByte('d'.code.toByte())
                sink.writeInt(read + 4)
                sink.write(buf, 0, read)
                sink.flush()
            }
        } catch (e: CancellationException) {
            // cancellation when sending data, send copy failed to server.
            withContext(NonCancellable) {
                sink.writeCopyFail(e.message ?: "cancelled")
                sink.flush()
            }
            throw e
        } catch (e: IOException) {
            readException = e
        }
    }

    var pgError: Message.ErrorResponse? = null
    val receiveJob = launch {
        while (true) {
            when (val msg = readMessage()) {
                is Message.ErrorResponse -> {
                    pgError = msg
                    break
                }

                else -> {}
            }
        }
    }

    receiveJob.invokeOnCompletion { sendJob.cancel() }
    sendJob.invokeOnCompletion { receiveJob.cancel() }

    joinAll(receiveJob, sendJob)

    if (readException == null || pgError != null) {
        sink.writeCopyDone()
    } else {
        sink.writeCopyFail(readException.message ?: "Unknown err")
    }
    sink.flush()

    val commandTags = mutableListOf<String>()
    while (true) {
        when (val message = readMessage()) {
            is Message.ErrorResponse -> pgError = message
            is Message.CommandComplete -> commandTags.add(message.tag)
            is Message.ReadyForQuery -> if (pgError != null) throw buildPgException(pgError.errors) else break
            else -> {}
        }
    }

    commandTags.lastOrNull() ?: ""
}
