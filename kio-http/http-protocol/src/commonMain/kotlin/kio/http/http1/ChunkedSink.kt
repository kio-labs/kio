package kio.http.http1

import kio.async.AsyncRawSink
import kio.async.AsyncSink
import kio.async.writeString
import kotlinx.io.Buffer

class ChunkedSink(
    val sink: AsyncSink
): AsyncRawSink {
    private val buffer = Buffer()
    private var closed = false

    override suspend fun write(source: Buffer, byteCount: Long) {
        check(!closed) { "closed" }
        buffer.write(source, byteCount)

        val byteCount = buffer.completeSegmentByteCount()
        if (byteCount > 0L) flush()
    }

    override suspend fun flush() {
        check(!closed) { "closed" }
        writeBufferedChunk()
        sink.flush()
    }

    override suspend fun close() {
        if (closed) return
        closed = true
        writeBufferedChunk()
        sink.writeString("0\r\n\r\n")
        sink.flush()
    }

    private suspend fun writeBufferedChunk() {
        if (buffer.size == 0L) return
        sink.writeString(buffer.size.toString(16))
        sink.writeString("\r\n")
        sink.write(buffer, buffer.size)
        sink.writeString("\r\n")
    }
}

const val SEGMENT_SIZE = 8192

fun Buffer.completeSegmentByteCount(): Long {
    return size - size % SEGMENT_SIZE
}