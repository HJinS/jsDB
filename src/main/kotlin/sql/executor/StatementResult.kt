package sql.executor

import schema.ColumnType

/**
 * What running one SQL statement gives back (#56): rows for a query ([ResultSet]), a count for everything else
 * ([UpdateResult]).
 *
 * Not called `Result` on purpose: `kotlin.Result` is imported into every Kotlin file by default, so a second
 * `Result` would have to be told apart by its import every time it is used.
 *
 * **Draft.** The shape follows the recommendations in `docs/sql/executor.md` ("설계 결정"); the owner may change it
 * (e.g. a separate result type for DDL, or a lazy row source instead of a list). The tests in
 * `src/test/kotlin/sql/executor` only use [ResultSet.columns], [ResultSet.rows] and [UpdateResult.affectedRows].
 */
sealed interface StatementResult

/**
 * One output column of a [ResultSet].
 *
 * @property name The column's name as stored in the catalog (the lexer folds unquoted names to lower case).
 * @property type The column's declared type; every value in this column of [ResultSet.rows] is that type's JVM value
 *   (`INT` -> [Int], `STRING` -> [String], ...), or null.
 * @property nullable Whether the column can hold NULL - false for NOT NULL and primary key columns.
 */
data class ResultColumn(val name: String, val type: ColumnType, val nullable: Boolean)

/**
 * The rows a SELECT produced.
 *
 * @property columns The output columns, in select-list order (`SELECT *` -> the table's column order). Present even
 *   when [rows] is empty.
 * @property rows Each row's values in [columns] order; null is SQL NULL. In ORDER BY order when the query had one,
 *   otherwise in no promised order.
 */
data class ResultSet(val columns: List<ResultColumn>, val rows: List<List<Any?>>) : StatementResult

/**
 * The outcome of a statement that returns no rows.
 *
 * @property affectedRows INSERT: rows inserted; UPDATE / DELETE: rows changed / removed (the count `Table.updateWhere`
 *   / `Table.deleteWhere` return). DDL: 0 - the JDBC `executeUpdate` convention, a draft choice (see the design doc).
 */
data class UpdateResult(val affectedRows: Int) : StatementResult
