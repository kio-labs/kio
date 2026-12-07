package kio.postgres.conn

import kotlinx.coroutines.flow.Flow

suspend inline fun <reified T> PgConnection.transaction(crossinline block: suspend (TransactionScope) -> T): T {
    return withLock {
        exec("begin", lock = false)

        val scope = TransactionScope(this)
        try {
            val ret = block(scope)
            exec("commit", lock = false)
            ret
        } catch (t: Throwable) {
            exec("rollback", lock = false)
            throw t
        }
    }
}

class TransactionScope @PublishedApi internal constructor(@PublishedApi internal val conn: PgConnection)

suspend fun TransactionScope.exec(sql: String, parameters: PgParameterScope.() -> Unit): String =
    conn.exec(sql, parameters, lock = false)

inline fun <reified R> TransactionScope.query(sql: String, crossinline parameters: PgParameterScope.() -> Unit): Flow<R> =
    conn.query(sql, parameters, lock = false)

inline fun <reified R> TransactionScope.query(sql: String): Flow<R> =
    conn.query(sql, Unit, lock = false)

inline fun <reified P, reified R> TransactionScope.query(sql: String, params: P): Flow<R> =
    conn.query(sql, params, lock = false)

inline fun <reified R> TransactionScope.query(stmt: PgStatement, crossinline parameters: PgParameterScope.() -> Unit): Flow<R> =
    conn.query(stmt, parameters, lock = false)

inline fun <reified P, reified R> TransactionScope.query(stmt: PgStatement, params: P): Flow<R> =
    conn.query(stmt, params, lock = false)

suspend inline fun TransactionScope.exec(sql: String): String =
    conn.exec(sql, lock = false)

suspend inline fun <reified P> TransactionScope.exec(sql: String, params: P): String =
    conn.exec(sql, params, lock = false)

suspend inline fun <reified P> TransactionScope.exec(stmt: PgStatement, params: P): String =
    conn.exec(stmt, params, lock = false)

suspend fun TransactionScope.exec(stmt: PgStatement, parameters: PgParameterScope.() -> Unit): String =
    conn.exec(stmt, parameters, lock = false)
