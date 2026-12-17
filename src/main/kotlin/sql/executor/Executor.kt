package sql.executor

import database.DataBase
import database.Table
import exception.DatabaseException
import schema.ColumnOrder
import schema.Row
import sql.SqlParser
import sql.ast.AddColumn
import sql.ast.CreateIndex
import sql.ast.CreateTable
import sql.ast.Delete
import sql.ast.DropColumn
import sql.ast.DropIndex
import sql.ast.DropTable
import sql.ast.Expr
import sql.ast.Insert
import sql.ast.Select
import sql.ast.Statement
import sql.ast.Update
import sql.expr.bind
import sql.planner.Planner
import util.EntityType
import util.ErrorCode
import util.SQLErrorDetail
import util.requireOrThrow

/**
 * Runs SQL against [db] (#56): parse -> bind -> plan -> run the plan or call DDL/DML on [DataBase]/[database.Table]
 * -> [StatementResult]. The stage-by-stage flow, the rules for each plan node and statement, and the design choices
 * still open (Volcano vs `Sequence` vs materialize, how long a scan may hold the lock, where SQLSTATE is decided) are
 * in `docs/sql/executor.md`.
 *
 * Layout of this package: this class dispatches one [Statement] to one `executeXxx` function; [PlanRunner] turns a
 * [sql.planner.Plan] into rows (rules 3.1), [project] turns rows into a [ResultSet] (D4), and `ValueCoercion.kt` turns
 * type names and value expressions into column types / JVM values (D7).
 *
 * Failures are thrown, not returned: whatever the engine throws (every layer throws an [exception.CodedException])
 * propagates out of [execute], and [sqlStateOf] turns it into a SQLSTATE. Returning an error result instead is one of
 * the open choices.
 */
@Suppress("TooManyFunctions") // one executeXxx per Statement subtype; the owner may move DDL to its own file later
class Executor(private val db: DataBase) {
    /**
     * Parses [sql] (one statement, see `sql.SqlParser`) and runs it.
     *
     * @return [ResultSet] for SELECT, [UpdateResult] for INSERT / UPDATE / DELETE and DDL.
     * @throws exception.SqlSyntaxException if [sql] doesn't parse; anything the statement's run throws.
     */
    fun execute(sql: String): StatementResult = execute(SqlParser.parse(sql))

    /**
     * Runs an already-parsed [statement]: SELECT is bound, planned and run; INSERT / UPDATE / DELETE and DDL go to
     * [DataBase] / [database.Table]. Every [Statement] subtype is listed (no `else`), so a new statement type is a
     * compile error here. See the rule tables in `docs/sql/executor.md` 3.2 / 3.3.
     */
    private fun execute(statement: Statement): StatementResult = when (statement) {
        is Select -> executeSelect(statement)
        is Insert -> executeInsert(statement)
        is Update -> executeUpdate(statement)
        is Delete -> executeDelete(statement)
        is CreateTable -> executeCreateTable(statement)
        is CreateIndex -> executeCreateIndex(statement)
        is DropTable -> executeDropTable(statement)
        is DropIndex -> executeDropIndex(statement)
        is AddColumn -> executeAddColumn(statement)
        is DropColumn -> executeDropColumn(statement)
    }

    private fun executeSelect(select: Select): ResultSet {
        val tableName = select.table
        val table = db.loadTable(tableName)
        val where = select.where?.let { bind(it, table.rowSchema) }
        val plan = Planner(table.rowSchema, table.indexes).plan(select, where)
        val rows = PlanRunner(table).run(plan)
        return project(rows, select, table.rowSchema)
    }

    private fun executeInsert(insert: Insert): UpdateResult {
        val tableName = insert.table
        val table = db.loadTable(tableName)
        val schema = table.rowSchema
        val targets: List<Int> = insert.columns
            ?.map { schema.columnIndex(it) }
            ?: schema.rowColumns.indices.toList()

        val duplicated = insert.columns.orEmpty().groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        requireOrThrow(duplicated.isEmpty()) {
            DatabaseException(
                ErrorCode.DUPLICATE_COLUMN,
                SQLErrorDetail(
                    reason = "column specified more than once in INSERT",
                    entityType = EntityType.COLUMN,
                    tableName = tableName,
                    columnNames = duplicated.toList(),
                ),
            )
        }

        val rows: List<Row> = insert.rows.mapIndexed { rowNo, exprs ->
            requireOrThrow(exprs.size == targets.size) {
                DatabaseException(
                    ErrorCode.INSERT_VALUE_COUNT_MISMATCH,
                    SQLErrorDetail(
                        reason = "row ${rowNo + 1} has ${exprs.size} values for ${targets.size} columns",
                        entityType = EntityType.TABLE,
                        tableName = tableName,
                    ),
                )
            }
            val values = MutableList<Any?>(schema.rowColumns.size) { null }
            targets.forEachIndexed { idx, colIdx ->
                values[colIdx] = coerceValue(exprs[idx], schema.rowColumns[colIdx])
            }
            Row(schema, values)
        }
        rows.forEach { table.insertRow(it) }
        return UpdateResult(rows.size)
    }

    private fun executeUpdate(update: Update): UpdateResult {
        val table = db.loadTable(update.table)
        val schema = table.rowSchema

        val sets: List<Pair<Int, Any?>> = update.assignments.map {
            val idx = schema.columnIndex(it.column)
            idx to coerceValue(it.value, schema.rowColumns[idx])
        }
        val target = scanTargetOf(table, update.where)
        val count = table.updateWhere(target.indexName, target.lower, target.upper, target.filter) { old ->
            val values = old.toList().toMutableList()
            sets.forEach { (idx, value) -> values[idx] = value }
            Row(schema, values)
        }
        return UpdateResult(count)
    }

    private fun executeDelete(delete: Delete): UpdateResult {
        val table = db.loadTable(delete.table)
        val target = scanTargetOf(table, delete.where)
        return UpdateResult(table.deleteWhere(target.indexName, target.lower, target.upper, target.filter))
    }

    /** CREATE TABLE, rules 3.3 (type names D7, PRIMARY KEY rules D9). */
    @Suppress("UnusedParameter") // #56 stub
    private fun executeCreateTable(createTable: CreateTable): UpdateResult = TODO("#56: CREATE TABLE")

    /** CREATE [UNIQUE] INDEX, rules 3.3. */
    @Suppress("UnusedParameter") // #56 stub
    private fun executeCreateIndex(createIndex: CreateIndex): UpdateResult = TODO("#56: CREATE INDEX")

    /** DROP TABLE, rules 3.3. */
    @Suppress("UnusedParameter") // #56 stub
    private fun executeDropTable(dropTable: DropTable): UpdateResult = TODO("#56: DROP TABLE")

    /** DROP INDEX, rules 3.3. */
    @Suppress("UnusedParameter") // #56 stub
    private fun executeDropIndex(dropIndex: DropIndex): UpdateResult = TODO("#56: DROP INDEX")

    /** ALTER TABLE ... ADD COLUMN, rules 3.3 (type names D7). */
    @Suppress("UnusedParameter") // #56 stub
    private fun executeAddColumn(addColumn: AddColumn): UpdateResult = TODO("#56: ALTER TABLE ADD COLUMN")

    /** ALTER TABLE ... DROP COLUMN, rules 3.3. */
    @Suppress("UnusedParameter") // #56 stub
    private fun executeDropColumn(dropColumn: DropColumn): UpdateResult = TODO("#56: ALTER TABLE DROP COLUMN")

    private fun scanTargetOf(table: Table, where: Expr?): ScanTarget {
        val predicate = where?.let { bind(it, table.rowSchema) }
        val plan = Planner(table.rowSchema, table.indexes).planScan(predicate, emptyList())
        return ScanTarget.of(plan, table) ?: error("planScan always returns Filter?(IndexScan | FullScan), got $plan")
    }
}
