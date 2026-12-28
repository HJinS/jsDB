package sql.executor

import exception.CodedException
import util.ErrorCode

/**
 * The five-character SQLSTATE a client should see for [error], thrown while running a statement (#56).
 *
 * Every engine layer already throws an [exception.CodedException] whose `code.sqlState` is a standard SQLSTATE
 * ([util.ErrorCode]); what this has to decide is the rest - anything that isn't a [exception.CodedException]
 * (a JDK exception escaping from a bug, a [NotImplementedError], ...) - and whether a code is ever re-mapped at this
 * boundary. See "에러 매핑" in `docs/sql/executor.md`.
 *
 * Decided (D6-a): failures are thrown, and this is the one place that turns them into a SQLSTATE. A
 * [CodedException] reports its own `code.sqlState` unchanged (no re-mapping at this boundary); anything else is a bug
 * that escaped as a JDK exception, reported as [ErrorCode.UNEXPECTED] (`XX000`, internal_error).
 */
fun sqlStateOf(error: Throwable): String = when (error) {
    is CodedException -> error.code.sqlState
    else -> ErrorCode.UNEXPECTED.sqlState
}
