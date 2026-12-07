package kio.postgres.conn

import kio.async.PollerFactory
import kio.async.poller.select.Select

class JvmSelectPgConnectionPoolTest : PgConnectionPoolTest() {
    override val pollerFactory: PollerFactory = Select
}
