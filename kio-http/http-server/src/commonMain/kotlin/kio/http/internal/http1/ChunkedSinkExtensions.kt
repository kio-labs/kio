package kio.http.internal.http1

import kio.http.http1.*
import io.ktor.http.HttpHeaders
import kio.async.buffered
import kio.http.CallContext

internal fun CallContext.wrapChunkedResponseSink() {
    // Always write compressed data by chunk in HTTP/1
    responseHead.headers.remove(HttpHeaders.ContentLength)
    responseHead.headers[HttpHeaders.TransferEncoding] = "chunked"
    wrapResponseSink { src -> ChunkedSink(src).buffered() }
}
