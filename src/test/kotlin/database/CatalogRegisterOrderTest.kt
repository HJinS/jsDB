package database

import config.SimpleConfig
import config.StorageConfig
import exception.CodedException
import helper.catalogForTest
import helper.catalogRowCountsForTest
import helper.registerHalfTableForTest
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import schema.ColumnType
import schema.Row
import schema.RowColumn
import schema.RowSchema
import util.ErrorCode
import java.io.File
import kotlin.uuid.Uuid

/**
 * #126: a DDL call that fails must leave the catalog as it found it. `createTable` used to register the table row
 * before its own checks, so a failed call left a table row with `primaryIndexName = null` that blocked the name for
 * good (`42P07` on the next try, `42704` from `loadTable` / `dropTable`). `addColumn` registered the column row before
 * rewriting the existing rows, so a bad default left a column row the rows don't have, and the table unreadable.
 *
 * Rules: `docs/database/ddl-catalog-order.md`.
 */
class CatalogRegisterOrderTest :
    BehaviorSpec({
        val good = RowSchema(listOf(RowColumn("id", ColumnType.LONG, false, 0), RowColumn("v", ColumnType.INT)))
        val goodRow = listOf<Any?>(1L, 10)

        /** `good` with the PK column made nullable: `23502`, checked after the table row was registered (bug). */
        val nullablePk = RowSchema(listOf(RowColumn("id", ColumnType.LONG, true, 0), RowColumn("v", ColumnType.INT)))

        /** No column marked as primary key: `42P16`, caught only by the catalog encoder after registration (bug). */
        val noPk = RowSchema(listOf(RowColumn("id", ColumnType.LONG, false), RowColumn("v", ColumnType.INT)))

        /** The same column twice: `42701`, checked before registration - the control that already works. */
        val duplicateColumn =
            RowSchema(listOf(RowColumn("id", ColumnType.LONG, false, 0), RowColumn("id", ColumnType.INT)))

        val createFailures =
            listOf(
                CreateFailure("a nullable primary key column", ErrorCode.NOT_NULL_VIOLATION, null, nullablePk),
                CreateFailure("no primary key column", ErrorCode.INVALID_DEFINITION, null, noPk),
                CreateFailure(
                    "a primary index name another table already uses",
                    ErrorCode.DUPLICATE_OBJECT,
                    "pk_shared",
                    good,
                    setUp = { db -> db.createTable("other", "pk_shared", good) },
                ),
                CreateFailure(
                    "a duplicate column name (control: rejected before registration already)",
                    ErrorCode.DUPLICATE_COLUMN,
                    null,
                    duplicateColumn,
                ),
            )

        for (failure in createFailures) {
            given("createTable(\"t\") with ${failure.label}") {
                then("it fails with ${failure.code.sqlState} and leaves no table, column or index row behind") {
                    withDb { db ->
                        failure.setUp(db)
                        val before = db.catalogRowCountsForTest()

                        shouldFailWithCode(failure.code) {
                            db.createTable("t", failure.primaryIdxName, failure.columns)
                        }

                        db.catalogForTest().resolveTable("t").shouldBeNull()
                        db.catalogForTest().getIndexes("t").shouldBeEmpty()
                        db.catalogRowCountsForTest() shouldBe before
                    }
                }

                then("creating \"t\" correctly right after succeeds, and the table works") {
                    withDb { db ->
                        failure.setUp(db)
                        shouldFailWithCode(failure.code) {
                            db.createTable("t", failure.primaryIdxName, failure.columns)
                        }

                        db.createTable("t", "pk_t", good)

                        val table = db.loadTable("t")
                        table.insertRow(Row(good, goodRow))
                        table.selectByKey(listOf(1L)).shouldNotBeNull()["v"] shouldBe 10
                    }
                }
            }
        }

        given("a table with one row, and addColumn with a defaultValue of the wrong type") {
            then("it fails with 42804 before the column row is written") {
                withDb { db ->
                    val tableId = createTableWithOneRow(db, good, goodRow)
                    val before = db.catalogRowCountsForTest()

                    shouldFailWithCode(ErrorCode.DATATYPE_MISMATCH) {
                        db.addColumn("t", "c", "INT", nullable = false, defaultValue = "not-an-int")
                    }

                    db.catalogForTest().getColumns(tableId).map { it.name } shouldBe listOf("id", "v")
                    db.catalogRowCountsForTest() shouldBe before
                }
            }

            then("the table stays readable, and the column can be added with a right default") {
                withDb { db ->
                    createTableWithOneRow(db, good, goodRow)
                    // Which exception is the test above's job; this one is about what's left after it.
                    shouldThrowAny {
                        db.addColumn("t", "c", "INT", nullable = false, defaultValue = "not-an-int")
                    }

                    db.loadTable("t").selectByKey(listOf(1L)).shouldNotBeNull()["v"] shouldBe 10

                    db.addColumn("t", "c", "INT", nullable = false, defaultValue = 7)
                    db.loadTable("t").selectByKey(listOf(1L)).shouldNotBeNull()["c"] shouldBe 7
                }
            }
        }

        given("a table with one row, and addColumn with a defaultValue too big for a row to hold") {
            // 2000 one-byte chars: over a third of a 4 KB page (BTree.maxRecordSpace = 1346 bytes).
            val tooBig = "x".repeat(TOO_BIG_STRING_LENGTH)

            then("it fails with 54000 before the column row is written, and the table stays readable") {
                withDb { db ->
                    val tableId = createTableWithOneRow(db, good, goodRow)
                    val before = db.catalogRowCountsForTest()

                    shouldFailWithCode(ErrorCode.RECORD_TOO_LARGE) {
                        db.addColumn("t", "c", "STRING", nullable = true, defaultValue = tooBig)
                    }

                    db.catalogForTest().getColumns(tableId).map { it.name } shouldBe listOf("id", "v")
                    db.catalogRowCountsForTest() shouldBe before
                    db.loadTable("t").selectByKey(listOf(1L)).shouldNotBeNull()["v"] shouldBe 10
                }
            }
        }

        // Before the fix the only way to get one of these was the bug itself; registerHalfTableForTest writes the same
        // rows directly, so these keep working after createTable no longer leaves them behind.
        for ((label, halfColumns) in listOf(
            "a table row only" to RowSchema(emptyList()),
            "a table row and its column rows" to good,
        )) {
            given("a half-made table \"t\" (primaryIndexName = null) with $label") {
                then("dropTable removes every row of it, and \"t\" can be created again") {
                    withDb { db ->
                        val before = db.catalogRowCountsForTest()
                        db.registerHalfTableForTest("t", halfColumns)

                        db.dropTable("t")

                        db.catalogForTest().resolveTable("t").shouldBeNull()
                        db.catalogRowCountsForTest() shouldBe before
                        db.createTable("t", "pk_t", good)
                        db.loadTable("t").insertRow(Row(good, goodRow))
                    }
                }
            }
        }

        given("a file database with a failed createTable and a half-made table, closed and reopened") {
            then("the failed name is reusable, the half-made table can be dropped, and both stay that way") {
                val dbPath = "test-catalog-register-order-reopen-${Uuid.random()}.db"
                val config = SimpleConfig(StorageConfig(dbPath = dbPath, poolSize = POOL_SIZE))
                try {
                    DataBase(config).apply { initialize() }.useAndClose { db ->
                        shouldFailWithCode(ErrorCode.NOT_NULL_VIOLATION) { db.createTable("t", null, nullablePk) }
                        db.registerHalfTableForTest("legacy", good)
                    }

                    DataBase(config).apply { initialize() }.useAndClose { db ->
                        db.createTable("t", "pk_t", good)
                        db.loadTable("t").insertRow(Row(good, goodRow))
                        db.dropTable("legacy")
                    }

                    DataBase(config).apply { initialize() }.useAndClose { db ->
                        withClue("t after the second reopen") {
                            db.loadTable("t").selectByKey(listOf(1L)).shouldNotBeNull()["v"] shouldBe 10
                        }
                        db.catalogForTest().resolveTable("legacy").shouldBeNull()
                        db.createTable("legacy", "pk_legacy", good)
                    }
                } finally {
                    File(dbPath).delete()
                }
            }
        }
    }) {
    /** One createTable call that must fail with [code]; [setUp] runs first on the same database. */
    private data class CreateFailure(
        val label: String,
        val code: ErrorCode,
        val primaryIdxName: String?,
        val columns: RowSchema,
        val setUp: (DataBase) -> Unit = {},
    )

    private companion object {
        const val POOL_SIZE = 100
        const val TOO_BIG_STRING_LENGTH = 2000

        /** A fresh file database for one test, closed and deleted afterwards. */
        fun withDb(block: (DataBase) -> Unit) {
            val dbPath = "test-catalog-register-order-${Uuid.random()}.db"
            val db = DataBase(SimpleConfig(StorageConfig(dbPath = dbPath, poolSize = POOL_SIZE))).apply { initialize() }
            try {
                block(db)
            } finally {
                runCatching { db.close() }
                File(dbPath).delete()
            }
        }

        /** Runs [block] on [this], then closes it even if [block] failed. */
        fun DataBase.useAndClose(block: (DataBase) -> Unit) {
            try {
                block(this)
            } finally {
                runCatching { close() }
            }
        }

        /** Creates table "t" with [schema], inserts [row], and returns its table id. */
        fun createTableWithOneRow(db: DataBase, schema: RowSchema, row: List<Any?>): Long {
            db.createTable("t", "pk_t", schema).insertRow(Row(schema, row))
            return db.catalogForTest().resolveTable("t").shouldNotBeNull().tableId
        }

        /**
         * Like `helper.shouldThrowCode`, but any exception type passes as long as it is a [CodedException] with
         * [code]: which layer throws it (`DatabaseException` / `CatalogException` / `IndexException`) is the fix's
         * choice, the SQLSTATE is not. An exception with no code at all (e.g. `ClassCastException`) fails.
         */
        fun shouldFailWithCode(code: ErrorCode, block: () -> Any?) {
            val error = shouldThrowAny { block() }
            withClue("expected a CodedException with $code (${code.sqlState}), got $error") {
                (error as? CodedException)?.code shouldBe code
            }
        }
    }
}
