package sql.executor

import exception.DatabaseException
import schema.Row
import schema.RowSchema
import sql.ast.AllColumns
import sql.ast.ColumnRef
import sql.ast.ExprItem
import sql.ast.Select
import util.EntityType
import util.ErrorCode
import util.SQLErrorDetail

/**
 * Turns the rows a plan produced into [select]'s output (#56, D4: projection is done here, not as a plan node).
 *
 * - `*` -> every column of [schema], in table order; a column reference -> that column. Anything else in the select
 *   list (`SELECT 1`, `SELECT a + 1`) is `0A000`; an unknown column is `42703` (`RowSchema.columnIndex`).
 * - Each output column becomes a [ResultColumn] (name, type, nullable), filled even when [rows] is empty.
 *
 * Runs after `Sort`, so ORDER BY may use a column the select list leaves out. See `docs/sql/executor.md` 3.2 step 5.
 */
fun project(rows: List<Row>, select: Select, schema: RowSchema): ResultSet {
    val indexes = select.columns.flatMap { item ->
        when (item) {
            AllColumns -> schema.rowColumns.indices.toList()

            is ExprItem -> when (val e = item.expr) {
                is ColumnRef -> listOf(schema.columnIndex(e.name))

                else -> throw DatabaseException(
                    ErrorCode.FEATURE_NOT_SUPPORTED,
                    SQLErrorDetail(
                        reason = "only * and column names are supported in the select list, got ${e::class.simpleName}",
                        entityType = EntityType.EXPRESSION,
                    ),
                )
            }
        }
    }
    val columns = indexes.map { idx ->
        schema.rowColumns[idx].let { ResultColumn(it.name, it.type, it.nullable) }
    }

    val values = rows.map { row -> row.toList().let { all -> indexes.map { all[it] } } }
    return ResultSet(columns, values)
}
