package sql.executor

import database.DataBase
import database.Table
import exception.DatabaseException
import schema.ColumnOrder
import schema.IndexColumn
import schema.IndexKeySchema
import schema.Row
import schema.RowColumn
import schema.RowSchema
import sql.SqlParser
import sql.ast.AddColumn
import sql.ast.ColumnDef
import sql.ast.CreateIndex
import sql.ast.CreateTable
import sql.ast.Delete
import sql.ast.DropColumn
import sql.ast.DropIndex
import sql.ast.DropTable
import sql.ast.Expr
import sql.ast.Insert
import sql.ast.PrimaryKeyConstraint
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

    /**
     * INSERT, rules 3.3 and D8: every row's value count and value conversion are checked before the first row is
     * written. Limitation: NOT NULL and PK / UNIQUE are checked per row by [Table.insertRow], so a failure there
     * leaves the earlier rows in place (no WAL to roll them back).
     */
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
    private fun executeCreateTable(createTable: CreateTable): UpdateResult {
        val columnDefs = createTable.items.filterIsInstance<ColumnDef>()
        val (pkColumns, pkName) = primaryKeyOf(createTable)
        checkPrimaryKeyColumns(createTable.name, pkColumns, columnDefs.map { it.name }.toSet())

        val rowColumns = columnDefs.map { def ->
            val pkOrder = pkColumns.indexOf(def.name).takeIf { it >= 0 }
            RowColumn(
                name = def.name,
                type = columnTypeOf(def.typeName),
                nullable = !def.notNull && pkOrder == null,
                primaryKeyOrder = pkOrder,
            )
        }
        db.createTable(createTable.name, pkName, RowSchema(rowColumns))
        return UpdateResult(0)
    }

    /**
     * The table's primary key as (column names in key order, constraint name) - from the one table-level
     * `[CONSTRAINT name] PRIMARY KEY (a, b)` or the one column marked `PRIMARY KEY` (no name). None or more than one
     * declaration is `42P16` (D9). `DataBase.createTable` checks an empty key again, but only this layer sees the
     * SQL declarations, so only it can tell "none" from "more than one".
     */
    private fun primaryKeyOf(createTable: CreateTable): Pair<List<String>, String?> {
        val tableName = createTable.name
        val pkConstraints = createTable.items.filterIsInstance<PrimaryKeyConstraint>()
        val pkColumnDefs = createTable.items.filterIsInstance<ColumnDef>().filter { it.primaryKey }
        val pkDefCount = pkConstraints.size + pkColumnDefs.size
        requireOrThrow(pkDefCount >= 1) {
            DatabaseException(
                ErrorCode.INVALID_DEFINITION,
                SQLErrorDetail(
                    reason = "table must have a primary key",
                    entityType = EntityType.PRIMARY_KEY,
                    tableName = tableName,
                ),
            )
        }
        requireOrThrow(pkDefCount <= 1) {
            DatabaseException(
                ErrorCode.INVALID_DEFINITION,
                SQLErrorDetail(
                    reason = "multiple primary keys are not allowed; use PRIMARY KEY (a, b) for a composite key",
                    entityType = EntityType.PRIMARY_KEY,
                    tableName = tableName,
                    columnNames = pkColumnDefs.map { it.name } + pkConstraints.flatMap { it.columns },
                ),
            )
        }
        return pkConstraints.singleOrNull()
            ?.let { it.columns to it.name }
            ?: (listOf(pkColumnDefs.single().name) to null)
    }

    /**
     * A table-level PRIMARY KEY may only name columns the table defines (`42703`), each once (`42701`). A column-level
     * PRIMARY KEY always passes. `DataBase.createTable` gets column definitions only, so it can't report these.
     */
    private fun checkPrimaryKeyColumns(tableName: String, pkColumns: List<String>, columnNames: Set<String>) {
        val unknownPkColumns = pkColumns.filter { it !in columnNames }
        requireOrThrow(unknownPkColumns.isEmpty()) {
            DatabaseException(
                ErrorCode.UNDEFINED_COLUMN,
                SQLErrorDetail(
                    reason = "primary key names a column the table does not have",
                    entityType = EntityType.COLUMN,
                    tableName = tableName,
                    columnNames = unknownPkColumns,
                ),
            )
        }
        val duplicatedPkColumns = pkColumns.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        requireOrThrow(duplicatedPkColumns.isEmpty()) {
            DatabaseException(
                ErrorCode.DUPLICATE_COLUMN,
                SQLErrorDetail(
                    reason = "column appears more than once in the primary key",
                    entityType = EntityType.PRIMARY_KEY,
                    tableName = tableName,
                    columnNames = duplicatedPkColumns.toList(),
                ),
            )
        }
    }

    private fun executeCreateIndex(createIndex: CreateIndex): UpdateResult {
        val tableName = createIndex.table
        val table = db.loadTable(tableName)
        val rowSchema = table.rowSchema
        val columnDefs = createIndex.columns
        val indexKeySchema = IndexKeySchema(
            columnDefs.map { def ->
                IndexColumn(
                    def.column,
                    rowSchema.rowColumns[rowSchema.columnIndex(def.column)].type,
                    def.descending,
                    null,
                    null,
                )
            },
        )
        db.createIndex(
            createIndex.name,
            table.indexes.first {
                it.isPrimary
            }.indexName,
            tableName,
            false,
            createIndex.unique,
            indexKeySchema,
        )
        return UpdateResult(0)
    }

    private fun executeDropTable(dropTable: DropTable): UpdateResult {
        db.dropTable(dropTable.name)
        return UpdateResult(0)
    }

    private fun executeDropIndex(dropIndex: DropIndex): UpdateResult {
        db.dropIndex(dropIndex.name)
        return UpdateResult(0)
    }

    private fun executeAddColumn(addColumn: AddColumn): UpdateResult {
        val tableName = addColumn.table
        val column = addColumn.column
        requireOrThrow(!column.primaryKey) {
            DatabaseException(
                ErrorCode.FEATURE_NOT_SUPPORTED,
                SQLErrorDetail(
                    reason = "ALTER TABLE ADD COLUMN cannot add a PRIMARY KEY column",
                    entityType = EntityType.COLUMN,
                    entityName = column.name,
                    tableName = tableName,
                ),
            )
        }
        db.addColumn(tableName, column.name, columnTypeOf(column.typeName).name, !column.notNull, null)
        return UpdateResult(0)
    }

    private fun executeDropColumn(dropColumn: DropColumn): UpdateResult {
        db.dropColumn(dropColumn.table, dropColumn.column)
        return UpdateResult(0)
    }

    private fun scanTargetOf(table: Table, where: Expr?): ScanTarget {
        val predicate = where?.let { bind(it, table.rowSchema) }
        val plan = Planner(table.rowSchema, table.indexes).planScan(predicate, emptyList())
        return ScanTarget.of(plan, table) ?: error("planScan always returns Filter?(IndexScan | FullScan), got $plan")
    }
}
