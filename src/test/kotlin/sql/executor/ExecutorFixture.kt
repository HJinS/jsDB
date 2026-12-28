package sql.executor

import config.SimpleConfig
import config.StorageConfig
import database.DataBase
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.types.shouldBeInstanceOf
import schema.ColumnType
import schema.IndexColumn
import schema.IndexKeySchema
import schema.Row
import schema.RowColumn
import schema.RowSchema
import sql.SqlParser
import sql.ast.Select
import sql.expr.bind
import sql.planner.Plan
import sql.planner.Planner
import java.io.File
import kotlin.uuid.Uuid

/**
 * One throwaway database file and an [Executor] on it, for one spec. Call [close] from `afterSpec`.
 *
 * The tests only look at [Executor.execute] and the [StatementResult] it returns, so they hold whichever way the
 * executor runs plans inside (Volcano, `Sequence`, materialize). How a failure reaches the test is the one thing
 * they have to assume; that lives in [failingState] alone.
 */
class ExecutorFixture(prefix: String) {
    private val dbPath = "test-$prefix-${Uuid.random()}.db"
    val db = DataBase(SimpleConfig(StorageConfig(dbPath = dbPath, poolSize = 100))).apply { initialize() }
    val executor = Executor(db)
    private var tableCount = 0

    fun close() {
        db.close()
        File(dbPath).delete()
    }

    /** A table name no other test of this spec has used: `base_1`, `base_2`, ... */
    fun freshName(base: String): String {
        tableCount += 1
        return "${base}_$tableCount"
    }

    /** Runs [sql], which must be a query, and returns its rows and column metadata. */
    fun query(sql: String): ResultSet = executor.execute(sql).shouldBeInstanceOf<ResultSet>()

    /** Runs [sql], which must be INSERT / UPDATE / DELETE, and returns how many rows it affected. */
    fun update(sql: String): Int = executor.execute(sql).shouldBeInstanceOf<UpdateResult>().affectedRows

    /** Runs a DDL statement; what it returns is not checked (see [UpdateResult.affectedRows] for the draft rule). */
    fun ddl(sql: String) {
        executor.execute(sql)
    }

    /**
     * The SQLSTATE [sql] fails with. The draft executor throws and [sqlStateOf] maps the exception; if that changes
     * (say, an error [StatementResult] instead of a throw), only this function has to follow.
     */
    fun failingState(sql: String): String = sqlStateOf(shouldThrowAny { executor.execute(sql) })

    /**
     * The plan the planner makes for SELECT [sql] - used only as a precondition, to show which scan path a test goes
     * through (index vs full scan, Sort or not). It runs today, without the executor.
     */
    fun planOf(sql: String): Plan {
        val select = SqlParser.parse(sql) as Select
        val table = db.loadTable(select.table)
        val where = select.where?.let { bind(it, table.rowSchema) }
        return Planner(table.rowSchema, table.indexes).plan(select, where)
    }

    /**
     * Creates and fills a [USERS_SCHEMA] table called [name] straight through [DataBase] / [database.Table], so the
     * SELECT tests don't need CREATE TABLE and INSERT to work first. Indexes: the primary key on `id`, a plain index
     * `idx_<name>_age` on `age`, and a unique index `uq_<name>_name` on `name`.
     */
    fun seedUsers(name: String): String {
        val primaryIndexName = "pk_$name"
        db.createTable(name, primaryIndexName, USERS_SCHEMA)
        db.createIndex(
            "idx_${name}_age",
            primaryIndexName,
            name,
            isPrimary = false,
            isUnique = false,
            IndexKeySchema(listOf(IndexColumn("age", ColumnType.INT, descending = false))),
        )
        db.createIndex(
            "uq_${name}_name",
            primaryIndexName,
            name,
            isPrimary = false,
            isUnique = true,
            IndexKeySchema(listOf(IndexColumn("name", ColumnType.STRING, descending = false))),
        )
        val table = db.loadTable(name)
        USERS_ROWS.forEach { table.insertRow(Row(table.rowSchema, it)) }
        return name
    }

    companion object {
        /** `users(id INT PRIMARY KEY, name STRING, age INT, active BOOLEAN NOT NULL)`. */
        val USERS_SCHEMA = RowSchema(
            listOf(
                RowColumn("id", ColumnType.INT, nullable = false, primaryKeyOrder = 0),
                RowColumn("name", ColumnType.STRING),
                RowColumn("age", ColumnType.INT),
                RowColumn("active", ColumnType.BOOLEAN, nullable = false),
            ),
        )

        /** The metadata `SELECT *` on a [USERS_SCHEMA] table must report. */
        val USERS_COLUMNS = listOf(
            ResultColumn("id", ColumnType.INT, nullable = false),
            ResultColumn("name", ColumnType.STRING, nullable = true),
            ResultColumn("age", ColumnType.INT, nullable = true),
            ResultColumn("active", ColumnType.BOOLEAN, nullable = false),
        )

        /**
         * NULL `age` in rows 2 and 5 (for UNKNOWN filters and NULL ordering), a NULL `name` in row 3, and `age = 30`
         * twice (ties).
         */
        val USERS_ROWS: List<List<Any?>> = listOf(
            listOf(1, "kim", 30, true),
            listOf(2, "lee", null, false),
            listOf(3, null, 25, true),
            listOf(4, "choi", 30, false),
            listOf(5, "park", null, true),
        )
    }
}

/** The first column of every row - the `id`s, for queries that select `id` first. */
fun ResultSet.firstColumn(): List<Any?> = rows.map { it.first() }
