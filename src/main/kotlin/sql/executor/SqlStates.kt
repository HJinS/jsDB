package sql.executor

/**
 * The five-character SQLSTATE a client should see for [error], thrown while running a statement (#56).
 *
 * Every engine layer already throws an [exception.CodedException] whose `code.sqlState` is a standard SQLSTATE
 * ([util.ErrorCode]); what this has to decide is the rest - anything that isn't a [exception.CodedException]
 * (a JDK exception escaping from a bug, a [NotImplementedError], ...) - and whether a code is ever re-mapped at this
 * boundary. See "에러 매핑" in `docs/sql/executor.md`.
 *
 * **Stub.** Whether this stays a top-level function, becomes part of [Executor], or turns into an error
 * [StatementResult] is one of the open choices.
 */
@Suppress("UnusedParameter") // #56 stub
fun sqlStateOf(error: Throwable): String = TODO("#56: map an engine exception to its SQLSTATE")
