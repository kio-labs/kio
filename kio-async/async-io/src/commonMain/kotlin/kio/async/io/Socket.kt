package kio.async.io

import kotlinx.io.IOException

expect suspend fun resolveDns(host: String, port: Int): Result<List<SocketAddress>>
expect suspend fun connectTo(address: SocketAddress): Result<Socket>

suspend fun connectFirstAvailable(
    addresses: List<SocketAddress>,
    connectTo: suspend (SocketAddress) -> Result<Socket> = ::connectTo
): Result<Socket> {
    var lastError: Throwable? = null

    for (address in addresses) {
        val socket = connectTo(address).getOrElse {
            lastError = it
            continue
        }
        return Result.success(socket)
    }

    return Result.failure(lastError ?: IOException("No addresses to connect"))
}

expect class SocketAddress
// TODO: replace return value to Result<Int>
expect val SocketAddress.port: Int

expect class Socket
expect suspend fun Socket.asAsyncConnection(): AsyncRawConnection
expect suspend fun Socket.getLocalAddress(): Result<SocketAddress>
expect suspend fun Socket.getRemoteAddress(): Result<SocketAddress>

expect class ServerSocket
expect suspend fun ServerSocket.getAddress(): Result<SocketAddress>
// TODO: replace return value to Result<Socket>
expect suspend fun ServerSocket.accept(): Socket
expect suspend fun ServerSocket.close()
