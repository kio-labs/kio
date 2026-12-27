package kio.tls

import kio.async.AsyncRawSink
import kio.async.AsyncRawSource
import kio.async.AsyncSink
import kio.async.AsyncSource
import kio.async.io.AsyncConnection
import kotlinx.io.Buffer
import kotlinx.io.EOFException
import kotlinx.io.IOException
import kotlinx.io.InternalIoApi
import kotlinx.io.UnsafeIoApi
import kotlinx.io.unsafe.UnsafeBufferOperations
import kotlinx.io.unsafe.withData
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import kotlin.math.max
import kotlin.math.min

private val EMPTY_BUFFER: ByteBuffer = ByteBuffer.allocate(0)

internal suspend fun doHandshake(
    engine: SSLEngine,
    bufferedConnection: AsyncConnection,
    netIn: BufferHolder,
    appIn: BufferHolder,
) {
    val netOut = BufferHolder(ByteBuffer.allocate(max(engine.session.packetBufferSize, 16384)))
    try {
        engine.beginHandshake()
    } catch (e: Exception) {
        throw TlsException("Failed to start TLS handshake: ${e.message}", e)
    }

    while (true) {
        when (engine.handshakeStatus) {
            HandshakeStatus.NOT_HANDSHAKING,
            HandshakeStatus.FINISHED -> return

            HandshakeStatus.NEED_TASK -> runDelegatedTasks(engine)

            HandshakeStatus.NEED_WRAP -> {
                wrapAndFlush(engine, EMPTY_BUFFER, netOut, bufferedConnection.sink)
            }

            HandshakeStatus.NEED_UNWRAP,
            HandshakeStatus.NEED_UNWRAP_AGAIN -> {
                unwrapForHandshake(engine, bufferedConnection.source, netIn, appIn)
            }
        }
    }
}

private suspend fun wrapAndFlush(
    engine: SSLEngine,
    src: ByteBuffer,
    netOut: BufferHolder,
    sink: AsyncSink,
) {
    while (true) {
        netOut.buf.clear()
        val result = try {
            engine.wrap(src, netOut.buf)
        } catch (e: Exception) {
            throw TlsException("TLS wrap failed during handshake: ${e.message}", e)
        }
        when (result.status) {
            Status.OK -> {
                netOut.buf.flip()
                writeByteBufferToSink(netOut.buf, sink)
                sink.flush()
                return
            }
            Status.BUFFER_OVERFLOW -> {
                netOut.grow(max(netOut.buf.capacity() * 2, engine.session.packetBufferSize))
            }
            Status.CLOSED -> throw TlsException("TLS engine closed during handshake")
            Status.BUFFER_UNDERFLOW -> throw TlsException("Unexpected BUFFER_UNDERFLOW during wrap")
        }
    }
}

private suspend fun unwrapForHandshake(
    engine: SSLEngine,
    source: AsyncSource,
    netIn: BufferHolder,
    appIn: BufferHolder,
) {
    while (true) {
        val result = try {
            engine.unwrap(netIn.buf, appIn.buf)
        } catch (e: Exception) {
            throw TlsException("TLS unwrap failed during handshake: ${e.message}", e)
        }
        when (result.status) {
            Status.OK -> return
            Status.BUFFER_OVERFLOW -> {
                appIn.growPreservingData(max(appIn.buf.capacity() * 2, engine.session.applicationBufferSize))
            }
            Status.BUFFER_UNDERFLOW -> {
                if (!fillNetInFromSource(source, netIn, engine.session.packetBufferSize)) {
                    throw EOFException("EOF when reading TLS handshake data from source.")
                }
            }
            Status.CLOSED -> throw TlsException("TLS connection closed during handshake")
        }
    }
}

internal class JvmSslSource(
    private val engine: SSLEngine,
    private val source: AsyncSource,
    private val netIn: BufferHolder,
    private val appIn: BufferHolder,
) : AsyncRawSource {

    override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
        require(byteCount >= 0L) { "byteCount < 0: $byteCount" }
        if (byteCount == 0L) return 0L

        if (appIn.buf.hasRemaining()) {
            return drainAppInToSink(sink, byteCount)
        }

        while (true) {
            appIn.buf.clear()
            val result = try {
                engine.unwrap(netIn.buf, appIn.buf)
            } catch (e: Exception) {
                throw IOException("TLS unwrap failed: ${e.message}", e)
            }

            when (result.status) {
                Status.OK -> {
                    appIn.buf.flip()
                    if (appIn.buf.hasRemaining()) {
                        return drainAppInToSink(sink, byteCount)
                    }
                    if (result.handshakeStatus == HandshakeStatus.NEED_TASK) {
                        runDelegatedTasks(engine)
                    }
                }

                Status.BUFFER_OVERFLOW -> {
                    appIn.grow(max(appIn.buf.capacity() * 2, engine.session.applicationBufferSize))
                }

                Status.BUFFER_UNDERFLOW -> {
                    val hasMore = fillNetInFromSource(source, netIn, engine.session.packetBufferSize)
                    if (!hasMore) {
                        return if (!netIn.buf.hasRemaining()) -1L else throw EOFException("Truncated TLS record")
                    }
                }

                Status.CLOSED -> return -1L
            }
        }
    }

    private fun drainAppInToSink(sink: Buffer, byteCount: Long): Long {
        val toCopy = min(appIn.buf.remaining().toLong(), byteCount).toInt()
        sink.write(appIn.buf.array(), appIn.buf.arrayOffset() + appIn.buf.position(), toCopy)
        appIn.buf.position(appIn.buf.position() + toCopy)
        return toCopy.toLong()
    }

    override suspend fun close() {
        source.close()
    }
}

internal class JvmSslSink(
    private val engine: SSLEngine,
    private val sink: AsyncSink,
) : AsyncRawSink {
    private val netOut = BufferHolder(ByteBuffer.allocate(max(engine.session.packetBufferSize, 16384)))

    @OptIn(UnsafeIoApi::class)
    override suspend fun write(source: Buffer, byteCount: Long) {
        require(byteCount >= 0L) { "byteCount < 0: $byteCount" }
        var remaining = byteCount

        while (remaining > 0L) {
            var chunkConsumed = 0
            var srcBuf: ByteBuffer? = null

            UnsafeBufferOperations.readFromHead(source) { data, pos, limit ->
                val len = min((limit - pos).toLong(), remaining).toInt()
                srcBuf = ByteBuffer.wrap(data, pos, len)
                chunkConsumed = len
                len
            }

            val input = srcBuf ?: break
            while (input.hasRemaining()) {
                netOut.buf.clear()
                val result = try {
                    engine.wrap(input, netOut.buf)
                } catch (e: Exception) {
                    throw IOException("TLS wrap failed: ${e.message}", e)
                }

                when (result.status) {
                    Status.OK -> {
                        netOut.buf.flip()
                        writeByteBufferToSink(netOut.buf, sink)
                    }
                    Status.BUFFER_OVERFLOW -> {
                        netOut.grow(max(netOut.buf.capacity() * 2, engine.session.packetBufferSize))
                    }
                    Status.CLOSED -> throw IOException("TLS connection is closed")
                    Status.BUFFER_UNDERFLOW -> throw IOException("Unexpected BUFFER_UNDERFLOW during wrap")
                }
            }

            remaining -= chunkConsumed
        }
    }

    override suspend fun flush() {
        sink.flush()
    }

    override suspend fun close() {
        sink.close()
    }
}

internal class BufferHolder(var buf: ByteBuffer) {
    fun grow(newCapacity: Int) {
        buf = ByteBuffer.allocate(newCapacity)
    }

    fun growPreservingData(newCapacity: Int) {
        val next = ByteBuffer.allocate(newCapacity)
        next.put(buf)
        buf = next
    }
}

private fun runDelegatedTasks(engine: SSLEngine) {
    while (true) {
        val task = engine.delegatedTask ?: break
        task.run()
    }
}

@OptIn(UnsafeIoApi::class, InternalIoApi::class)
private suspend fun fillNetInFromSource(
    source: AsyncSource,
    netIn: BufferHolder,
    minPacketSize: Int,
): Boolean {
    if (source.exhausted()) {
        return false
    }

    netIn.buf.compact()
    if (!netIn.buf.hasRemaining()) {
        netIn.growPreservingData(max(netIn.buf.capacity() * 2, minPacketSize))
    }

    var totalRead = 0
    while (netIn.buf.hasRemaining() && !source.buffer.exhausted()) {
        var read = 0
        UnsafeBufferOperations.readFromHead(source.buffer) { readContext, segment ->
            readContext.withData(segment) { inputArray, pos, limit ->
                val len = min(limit - pos, netIn.buf.remaining())
                netIn.buf.put(inputArray, pos, len)
                read = len
            }
            read
        }
        if (read == 0) break
        totalRead += read
    }

    netIn.buf.flip()
    return totalRead > 0
}

internal suspend fun writeByteBufferToSink(buf: ByteBuffer, sink: AsyncSink) {
    if (buf.hasRemaining()) {
        sink.write(buf.array(), buf.arrayOffset() + buf.position(), buf.remaining())
        buf.position(buf.limit())
    }
}
