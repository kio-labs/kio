package kio.postgres.conn

import kio.async.PollerFactory
import kio.async.poller.kqueue.Kqueue

class KqueuePgConnectionPoolTest : PgConnectionPoolTest() {
    override val pollerFactory: PollerFactory = Kqueue
}
