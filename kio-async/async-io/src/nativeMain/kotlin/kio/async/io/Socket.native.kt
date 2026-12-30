@file:OptIn(ExperimentalForeignApi::class)

package kio.async.io

import kio.async.AsyncRawSink
import kio.async.AsyncRawSource
import kio.async.Poller
import kio.async.SuspendIo
import kio.async.fdRegistration
import kio.async.poller
import kio.async.posix
import kotlinx.atomicfu.atomic
import platform.posix.*
import kotlinx.cinterop.*
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocPointerTo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlin.Int

actual suspend fun resolveDns(
    host: String,
    port: Int
): Result<List<SocketAddress>> = memScoped {
    val hints = alloc<addrinfo> {
        ai_family = AF_UNSPEC
        ai_socktype = SOCK_STREAM
        ai_protocol = IPPROTO_TCP
        ai_flags = 0
    }

    val addrInfo = allocPointerTo<addrinfo>()
    val rc = getaddrinfo(host, port.toString(), hints.ptr, addrInfo.ptr)

    if (rc != 0) {
        addrInfo.value?.let { freeaddrinfo(it) }
        return@memScoped Result.failure(IOException("getaddrinfo failed: ${gai_strerror(rc)?.toKString()}"))
    }

    try {
        val result = mutableListOf<SocketAddress>()
        val maxStorageSize = sizeOf<sockaddr_storage>()
        var ai = addrInfo.value
        while (ai != null) {
            val aiAddr = ai.pointed.ai_addr
            val aiAddrLen = ai.pointed.ai_addrlen
            if (aiAddr != null && aiAddrLen.toLong() <= maxStorageSize) {
                val storage = alloc<sockaddr_storage>()
                memcpy(storage.ptr, aiAddr, aiAddrLen.convert())
                result.add(SocketAddress(storage.readValue()))
            }
            ai = ai.pointed.ai_next
        }

        return@memScoped Result.success(result)
    } finally {
        addrInfo.value?.let { freeaddrinfo(it) }
    }
}

@OptIn(UnsafeNumber::class)
actual suspend fun connectTo(address: SocketAddress): Result<Socket> = memScoped {
    val io = currentCoroutineContext().poller.io

    val storage = address.value.getPointer(this)
    val family = storage.pointed.ss_family.toInt()
    val addrLen: socklen_t = when (family) {
        AF_INET -> sizeOf<sockaddr_in>().convert()
        AF_INET6 -> sizeOf<sockaddr_in6>().convert()
        else -> return@memScoped Result.failure(IOException("Unsupported address family: $family"))
    }

    val fd = io.posix.socket(family, SOCK_STREAM, IPPROTO_TCP)
    if (fd < 0) {
        return@memScoped Result.failure(IOException("socket failed: ${resultErrorMessage(fd)}"))
    }

    var attached = false
    var connected = false
    try {
        val nonBlockingRet = setNonBlocking(fd)
        if (nonBlockingRet < 0) {
            return@memScoped Result.failure(
                IOException("could not set socket non-blocking: ${resultErrorMessage(nonBlockingRet)}")
            )
        }

        io.fdRegistration?.attachWrite(fd)
        attached = true

        val connectRet = io.posix.connect(fd, storage.reinterpret(), addrLen)
        if (connectRet < 0) {
            return@memScoped Result.failure(IOException("connect failed: ${resultErrorMessage(connectRet)}"))
        }

        connected = true
        Result.success(fd)
    } finally {
        if (!connected) {
            if (attached) {
                io.fdRegistration?.detachWrite(fd)
            }
            io.posix.close(fd)
        }
    }
}

actual suspend fun Socket.asAsyncConnection(): AsyncRawConnection {
    val poller = currentCoroutineContext().poller
    return FdRawAsyncConnection(poller, this)
}

actual typealias ServerSocket = Int
actual typealias Socket = Int

actual suspend fun ServerSocket.accept(): Socket {
    val io = currentCoroutineContext().poller.io
    return io.posix.accept(this, null, null)
}

actual suspend fun ServerSocket.close() {
    val poller = currentCoroutineContext().poller
    val io = poller.io
    io.fdRegistration?.detachRead(this)
    io.posix.close(this)
}

private class FdRawAsyncConnection(
    private val poller: Poller,
    private val fd: Int,
    private val io: SuspendIo = poller.io,
    override val source: AsyncRawSource = io.asyncRawSource(fd),
    override val sink: AsyncRawSink = io.asyncRawSink(fd)
) : AsyncRawConnection {
    init {
        io.fdRegistration?.attachWrite(fd)
        io.fdRegistration?.attachRead(fd)
    }

    private val closed = atomic(false)

    override suspend fun close() {
        if (!closed.compareAndSet(expect = false, update = true)) return

        io.posix.shutdown(fd, SHUT_WR)

        try {
            // drain source buffer
            val buf = Buffer()
            while (true) {
                val read = source.readAtMostTo(buf, 1024)
                if (read == -1L) break
            }
        } catch (e: IOException) {
            // Ignore exception when close.
        } finally {
            io.fdRegistration?.detachWrite(fd)
            io.fdRegistration?.detachRead(fd)

            io.posix.close(fd)
        }
    }
}

internal fun setNonBlocking(fd: Int): Int {
    val flags = fcntl(fd, F_GETFL, 0)
    if (flags < 0) return -1
    if (fcntl(fd, F_SETFL, flags or O_NONBLOCK) < 0) return -1
    return 0
}

actual class SocketAddress internal constructor(
    internal val value: CValue<sockaddr_storage>,
)

actual suspend fun ServerSocket.getAddress(): Result<SocketAddress> {
    val io = currentCoroutineContext().poller.io
    return io.getsockname(this)
}

actual suspend fun Socket.getLocalAddress(): Result<SocketAddress> {
    val io = currentCoroutineContext().poller.io
    return io.getsockname(this)
}

actual suspend fun Socket.getRemoteAddress(): Result<SocketAddress> {
    val io = currentCoroutineContext().poller.io
    return io.getpeername(this)
}

private suspend fun SuspendIo.getsockname(fd: Int) = memScoped {
    val io = this@getsockname
    val addr = alloc<sockaddr_storage>()
    val len = alloc<socklen_tVar>().apply {
        value = sizeOf<sockaddr_storage>().convert()
    }

    val ret = io.posix.getsockname(fd, addr.ptr.reinterpret(), len.ptr)
    if (ret < 0) {
        return@memScoped Result.failure(IOException("getsockname failed: ${resultErrorMessage(ret)}"))
    }

    Result.success(SocketAddress(addr.readValue()))
}


private suspend fun SuspendIo.getpeername(fd: Int): Result<SocketAddress> = memScoped {
    val io = this@getpeername
    val addr = alloc<sockaddr_storage>()
    val len = alloc<socklen_tVar>().apply {
        value = sizeOf<sockaddr_storage>().convert()
    }

    val ret = io.posix.getpeername(fd, addr.ptr.reinterpret(), len.ptr)
    if (ret < 0) {
        val error = errno
        return@memScoped Result.failure(IOException("getpeername failed: ${resultErrorMessage(-error)}"))
    }

    Result.success(SocketAddress(addr.readValue()))
}

@OptIn(UnsafeNumber::class)
actual val SocketAddress.port: Int
    get() = value.useContents {
        when (ss_family.toInt()) {
            AF_INET ->
                ntohs(ptr.reinterpret<sockaddr_in>().pointed.sin_port).toInt()

            AF_INET6 ->
                ntohs(ptr.reinterpret<sockaddr_in6>().pointed.sin6_port).toInt()

            else -> error("Socket address has no IP port: $ss_family")
        }
    }

private fun ntohs(value: UShort): UShort {
    val v = value.toUInt()
    return (((v and 0x00FFu) shl 8) or
            ((v and 0xFF00u) shr 8)).toUShort()
}
