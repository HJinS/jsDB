package sql.executor

import database.DataBase
import sql.ast.Statement

/**
 * Runs SQL against [db] (#56): parse -> bind -> plan -> run the plan or call DDL/DML on [DataBase]/[database.Table]
 * -> [StatementResult]. The stage-by-stage flow, the rules for each plan node and statement, and the design choices
 * still open (Volcano vs `Sequence` vs materialize, how long a scan may hold the lock, where SQLSTATE is decided) are
 * in `docs/sql/executor.md`.
 *
 * **Stub.** The signatures below are a draft; how plans are run inside (one function per plan node, an iterator
 * class per node, ...) is the owner's choice and may add private members here or new files in this package.
 *
 * Failures are thrown, not returned: whatever the engine throws (every layer throws an [exception.CodedException])
 * propagates out of [execute], and [sqlStateOf] turns it into a SQLSTATE. Returning an error result instead is one of
 * the open choices.
 */
class Executor(
    @Suppress("UnusedPrivateProperty") // #56 stub: used once execute is implemented
    private val db: DataBase,
) {
    /**
     * Parses [sql] (one statement, see `sql.SqlParser`) and runs it.
     *
     * @return [ResultSet] for SELECT, [UpdateResult] for INSERT / UPDATE / DELETE and DDL.
     * @throws exception.SqlSyntaxException if [sql] doesn't parse; anything [execute] (Statement) throws.
     */
    @Suppress("UnusedParameter") // #56 stub
    fun execute(sql: String): StatementResult = TODO("#56: parse sql, then execute(statement)")

    /**
     * Runs an already-parsed [statement]: SELECT is bound, planned and run; INSERT / UPDATE / DELETE and DDL go to
     * [DataBase] / [database.Table]. See the rule tables in `docs/sql/executor.md`.
     */
    @Suppress("UnusedParameter") // #56 stub
    fun execute(statement: Statement): StatementResult = TODO("#56: dispatch on the statement type")
}
