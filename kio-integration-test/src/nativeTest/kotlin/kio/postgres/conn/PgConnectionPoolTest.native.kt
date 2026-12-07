package kio.postgres.conn

import kio.async.PollerFactory
import kio.async.poller.poll.PosixPoll

class PosixPgConnectionPoolTest : PgConnectionPoolTest() {
    override val pollerFactory: PollerFactory = PosixPoll
}
