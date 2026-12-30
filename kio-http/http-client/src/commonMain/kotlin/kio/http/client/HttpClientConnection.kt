package kio.http.client

import io.ktor.http.Headers
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kio.async.AsyncRawSource
import kio.async.AsyncSource
import kio.async.inMemoryAsyncBuffer
import kio.async.readByteArray
import kio.async.readString
import kotlinx.io.Buffer

interface HttpClientConnection {
    fun isUsable(): Boolean

    suspend fun request(
        method: HttpMethod,
        uri: String,
        headers: Headers = Headers.Empty,
        body: AsyncRawSource? = null,
        contentLength: Long? = null,
    ): HttpClientResponse

    suspend fun close()
}

class HttpClientResponse(
    val status: Int,
    val statusText: String,
    val headers: Headers,
    val body: AsyncSource,
    val trailers: () -> Headers? = { null },
) {
    val statusCode: HttpStatusCode
        get() = HttpStatusCode.fromValue(status)

    suspend fun readBytes(): ByteArray = body.readByteArray()

    suspend fun readText(): String = body.readString()
}

suspend fun HttpClientConnection.get(
    uri: String,
    headers: Headers = Headers.Empty,
): HttpClientResponse = request(
    method = HttpMethod.Get,
    uri = uri,
    headers = headers,
)

suspend fun HttpClientConnection.post(
    uri: String,
    body: Buffer,
    headers: Headers = Headers.Empty,
): HttpClientResponse {
    val contentLength = body.size
    return request(
        method = HttpMethod.Post,
        uri = uri,
        headers = headers,
        body = body.inMemoryAsyncBuffer(),
        contentLength = contentLength,
    )
}
