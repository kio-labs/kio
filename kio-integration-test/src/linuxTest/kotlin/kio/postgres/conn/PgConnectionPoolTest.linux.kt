package kio.postgres.conn

import kio.async.PollerFactory
import kio.async.poller.epoll.EPoll
import kio.async.poller.uring.LinuxUring

class EpollPgConnectionPoolTest : PgConnectionPoolTest() {
    override val pollerFactory: PollerFactory = EPoll
}

class UringPgConnectionPoolTest : PgConnectionPoolTest() {
    override val pollerFactory: PollerFactory = LinuxUring()
}
