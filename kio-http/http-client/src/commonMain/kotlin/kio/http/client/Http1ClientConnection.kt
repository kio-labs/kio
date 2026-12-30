package kio.http.client

import io.ktor.http.Headers
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import kio.async.AsyncRawSource
import kio.async.AsyncSink
import kio.async.AsyncSource
import kio.async.buffered
import kio.async.emptyAsyncRawSource
import kio.async.io.AsyncConnection
import kio.http.HttpRequestHead
import kio.http.http1.ChunkedSink
import kio.http.http1.chunked
import kio.http.http1.isBodylessHttp1Response
import kio.http.http1.parseResponseHead
import kio.http.http1.writeRequestHead
import kio.http.limited
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.Buffer
import kotlinx.io.IOException

fun AsyncConnection.asHttp1ClientConnection(
    hostHeader: String? = null,
): HttpClientConnection = Http1ClientConnection(this, hostHeader)

private class Http1ClientConnection(
    private val conn: AsyncConnection,
    private val hostHeader: String?,
) : HttpClientConnection {
    private val mutex = Mutex()
    private var previousBody: AsyncSource? = null
    private var closed = false
    private var reusable = true

    override suspend fun request(
        method: HttpMethod,
        uri: String,
        headers: Headers,
        body: AsyncRawSource?,
        contentLength: Long?,
    ): HttpClientResponse = mutex.withLock {
        if (closed || !reusable) {
            throw IOException("HTTP/1.1 connection is closed")
        }

        previousBody?.close()
        previousBody = null

        val headerBuilder = HeadersBuilder().apply {
            appendAll(headers)
            if (!contains(HttpHeaders.Host) && hostHeader != null) {
                set(HttpHeaders.Host, hostHeader)
            }
            if (body != null) {
                if (contentLength != null) {
                    if (!contains(HttpHeaders.ContentLength)) {
                        set(HttpHeaders.ContentLength, contentLength.toString())
                    }
                } else {
                    set(HttpHeaders.TransferEncoding, "chunked")
                }
            }
        }

        val requestHead = HttpRequestHead(
            method = method,
            uri = uri.ifEmpty { "/" },
            version = HttpProtocolVersion.HTTP_1_1,
            headers = headerBuilder.build(),
        )

        if ("close" in parseConnectionTokens(requestHead.headers.getAll(HttpHeaders.Connection))) {
            reusable = false
        }

        conn.sink.writeRequestHead(requestHead)
        if (body != null) {
            writeRequestBody(body, contentLength, conn.sink)
        }
        conn.sink.flush()

        var responseHead = conn.source.parseResponseHead()
        while (responseHead.status in 100..199 && responseHead.status != HttpStatusCode.SwitchingProtocols.value) {
            responseHead = conn.source.parseResponseHead()
        }

        if ("close" in parseConnectionTokens(responseHead.headers.getAll(HttpHeaders.Connection))) {
            reusable = false
        }

        val responseBody = when {
            isBodylessHttp1Response(responseHead.status, method) -> {
                emptyAsyncRawSource().buffered()
            }
            responseHead.headers[HttpHeaders.TransferEncoding].equals("chunked", ignoreCase = true) -> {
                conn.source.chunked().buffered()
            }
            responseHead.headers.contains(HttpHeaders.ContentLength) -> {
                val len = responseHead.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                    ?: throw IOException("Invalid Content-Length header")
                if (len <= 0L) {
                    emptyAsyncRawSource().buffered()
                } else {
                    conn.source.limited(len).buffered()
                }
            }
            else -> {
                reusable = false
                conn.source
            }
        }

        if (reusable) {
            previousBody = responseBody
        }

        HttpClientResponse(
            status = responseHead.status,
            statusText = responseHead.statusText,
            headers = responseHead.headers,
            body = responseBody,
        )
    }

    override suspend fun close() {
        if (closed) return
        closed = true
        reusable = false
        conn.close()
    }
}

private suspend fun writeRequestBody(
    source: AsyncRawSource,
    contentLength: Long?,
    sink: AsyncSink,
) {
    val buffer = Buffer()
    try {
        if (contentLength == null) {
            val chunkedSink = ChunkedSink(sink).buffered()
            while (true) {
                val read = source.readAtMostTo(buffer, 8192L)
                if (read == -1L) break
                chunkedSink.write(buffer, read)
            }
            chunkedSink.close()
        } else {
            var remaining = contentLength
            while (remaining > 0L) {
                val read = source.readAtMostTo(buffer, minOf(8192L, remaining))
                if (read == -1L) {
                    throw IOException("Unexpected EOF while reading request body")
                }
                sink.write(buffer, read)
                remaining -= read
            }
        }
    } finally {
        source.close()
    }
}

private fun parseConnectionTokens(values: List<String>?): Set<String> {
    if (values.isNullOrEmpty()) return emptySet()
    val tokens = HashSet<String>()
    for (value in values) {
        for (part in value.split(',')) {
            val token = part.trim().lowercase()
            if (token.isNotEmpty()) {
                tokens.add(token)
            }
        }
    }
    return tokens
}
