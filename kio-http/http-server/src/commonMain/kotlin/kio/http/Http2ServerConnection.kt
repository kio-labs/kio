package kio.http

import kio.logger.*
import kio.http.http2.*
import kio.async.buffered
import kio.async.io.AsyncConnection
import kio.async.io.buffered
import kio.http.CallContext
import kio.http.Route
import kio.http.resolveHandler
import kotlinx.coroutines.CancellationException
import kotlin.time.TimeSource

suspend fun Route.http2Connection(
    conn: AsyncConnection,
    enableProtocolLogger: Boolean,
    http2Settings: Settings = Settings(),
) {
    val h2Logger = currentLoggingBackend().newLogger(
        name = "Http2Connection",
        logWrapper = { if (enableProtocolLogger) it() }
    )

    http2Connection(conn, h2Logger, http2Settings) { conn, stream ->
        handleHttp2Request(conn, stream)
    }
}

private suspend fun Route.handleHttp2Request(
    http2Connection: Http2Connection,
    stream: Http2Stream,
) {
    val head = stream.requestHead
    val fields = mapOf("protocol" to "HTTP/2", "streamId" to stream.streamId, "method" to head.method, "target" to head.uri)
    val handlerLogger = currentLoggingBackend().newLogger("HttpCall", extra = fields)

    val started = TimeSource.Monotonic.markNow()
    handlerLogger.trace("Request headers decoded")
    val (params, handler) = this.resolveHandler(head.uri, head.method)

    val conn = stream.buffered()
    val callContext = CallContext(
        conn = conn,
        requestHead = head,
        body = conn.source,
        logger = handlerLogger,
        getRequestTrailers = { stream.trailers },
        parameters = params,
        responseSink = { head, trailer ->
            Http2ResponseSink(
                stream = stream,
                head = head,
                trailer = trailer,
                connection = http2Connection,
                onHeaderCommit = {
                    isHeaderCommit = true
                }
            ).buffered()
        }
    )

    try {
        try {
            handler?.invoke(callContext)
        } finally {
            callContext.requestBody?.close()
        }

        callContext.responseSink.flush()
        callContext.responseSink.close()

        handlerLogger.trace("Response sent", mapOf(
            "status" to callContext.responseHead.statusCode.value,
            "durationMs" to started.elapsedNow().inWholeMilliseconds,
        ))
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        // The connection boundary reports the exception; retain request context here.
        handlerLogger.trace("Request failed", mapOf(
            "reason" to t.toString(),
            "headersCommitted" to callContext.isHeaderCommit,
            "durationMs" to started.elapsedNow().inWholeMilliseconds,
        ))
        throw t
    }
}
