package database

import config.SimpleConfig
import config.StorageConfig
import exception.CatalogException
import exception.TableException
import helper.shouldThrowCode
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import schema.Bound
import schema.ColumnType
import schema.IndexColumn
import schema.IndexKeySchema
import schema.Row
import schema.RowColumn
import schema.RowSchema
import util.ErrorCode
import java.io.File
import kotlin.uuid.Uuid

/**
 * #90: a [Table] handed out by `loadTable` must keep working - and keep being *right* - after anything else changes
 * the same table: other handles growing or shrinking its trees, DROP TABLE, DROP/CREATE INDEX, ADD/DROP COLUMN.
 *
 * Every case keeps a handle loaded *before* the change and uses it *after*, the way a long-lived caller would.
 */
class StaleTableTest :
    BehaviorSpec({
        val schema = RowSchema(listOf(RowColumn("id", ColumnType.LONG, false, 0), RowColumn("v", ColumnType.INT)))
        val everything = Bound<List<Any?>>(null, true)

        fun withDb(block: (DataBase) -> Unit) {
            val dbPath = "test-stale-table-${Uuid.random()}.db"
            val db = DataBase(SimpleConfig(StorageConfig(dbPath = dbPath))).apply { initialize() }
            try {
                block(db)
            } finally {
                runCatching { db.close() }
                File(dbPath).delete()
            }
        }

        fun row(id: Long, v: Int = id.toInt()) = Row(schema, listOf(id, v))

        fun Table.ids(): List<Long> = selectByRange("pk_a", everything, everything, emptyList()).map {
            it["id"] as Long
        }

        given("two handles on the same table") {
            `when`("one of them grows the table until its root has split many times") {
                then("the other one sees every row too") {
                    withDb { db ->
                        db.createTable("a", "pk_a", schema)
                        val t1 = db.loadTable("a")
                        val t2 = db.loadTable("a")
                        (1L..3000L).forEach { t1.insertRow(row(it)) }
                        for (k in listOf(1L, 1500L, 3000L)) {
                            withClue("key $k") {
                                t2.selectByKey(listOf(k)).shouldNotBeNull()
                            }
                        }
                    }
                }
            }

            `when`("both insert, one after the other has grown the table") {
                then("they share one tree: a fresh handle sees both sets of rows") {
                    withDb { db ->
                        db.createTable("a", "pk_a", schema)
                        val t1 = db.loadTable("a")
                        val t2 = db.loadTable("a")
                        (1L..2000L).forEach { t1.insertRow(row(it)) }
                        (2001L..3000L).forEach { t2.insertRow(row(it)) }
                        db.loadTable("a").ids() shouldBe (1L..3000L).toList()
                    }
                }
            }

            `when`("one of them deletes most rows, so the root shrinks") {
                then("the other one still reads the right rows") {
                    withDb { db ->
                        db.createTable("a", "pk_a", schema)
                        val t1 = db.loadTable("a")
                        (1L..3000L).forEach { t1.insertRow(row(it)) }
                        val t2 = db.loadTable("a")
                        (1L..2990L).forEach { t1.deleteRow(listOf(it)) }
                        t2.ids() shouldBe (2991L..3000L).toList()
                    }
                }
            }
        }

        given("a handle loaded before DROP TABLE") {
            `when`("it is used after the drop") {
                then("every operation reports the table as gone") {
                    withDb { db ->
                        db.createTable("a", "pk_a", schema)
                        val stale = db.loadTable("a").also { t -> (1L..300L).forEach { t.insertRow(row(it)) } }
                        db.dropTable("a")

                        shouldThrowCode<CatalogException>(ErrorCode.UNDEFINED_TABLE) { stale.selectByKey(listOf(1L)) }
                        shouldThrowCode<CatalogException>(ErrorCode.UNDEFINED_TABLE) { stale.insertRow(row(301L)) }
                        shouldThrowCode<CatalogException>(ErrorCode.UNDEFINED_TABLE) { stale.deleteRow(listOf(1L)) }
                        shouldThrowCode<CatalogException>(ErrorCode.UNDEFINED_TABLE) { stale.ids() }
                    }
                }
            }

            `when`("a new table with the same name has reused the freed pages") {
                then("the old handle neither reads nor touches the new table") {
                    withDb { db ->
                        db.createTable("a", "pk_a", schema)
                        val stale = db.loadTable("a").also { t -> (1L..300L).forEach { t.insertRow(row(it)) } }
                        db.dropTable("a")
                        db.createTable("a", "pk_a", schema)
                        db.loadTable("a").also { t -> (1L..300L).forEach { t.insertRow(row(it, 7)) } }

                        shouldThrowCode<CatalogException>(ErrorCode.UNDEFINED_TABLE) { stale.insertRow(row(5000L)) }
                        shouldThrowCode<CatalogException>(ErrorCode.UNDEFINED_TABLE) { stale.selectByKey(listOf(1L)) }
                        val fresh = db.loadTable("a")
                        fresh.ids() shouldBe (1L..300L).toList()
                        fresh.selectByKey(listOf(1L))!!["v"] shouldBe 7
                    }
                }
            }
        }

        given("a handle loaded before an index change") {
            `when`("its secondary index is dropped, and the freed pages go to another table") {
                then("writes skip the dropped index, reads through it fail, and the other table is untouched") {
                    withDb { db ->
                        db.createTable("a", "pk_a", schema)
                        db.createIndex(
                            "idx_v",
                            "pk_a",
                            "a",
                            false,
                            false,
                            IndexKeySchema(listOf(IndexColumn("v", ColumnType.INT, false))),
                        )
                        val stale = db.loadTable("a").also { t -> (1L..300L).forEach { t.insertRow(row(it)) } }
                        db.dropIndex("idx_v")
                        db.createTable("b", "pk_b", schema)
                        db.loadTable("b").also { t -> (1L..300L).forEach { t.insertRow(row(it, 9)) } }

                        stale.insertRow(row(301L))
                        shouldThrowCode<TableException>(ErrorCode.UNDEFINED_INDEX) {
                            stale.selectByIndex("idx_v", listOf(1))
                        }
                        db.loadTable("a").selectByKey(listOf(301L)).shouldNotBeNull()
                        val b = db.loadTable("b")
                        b.selectByRange("pk_b", everything, everything, emptyList()).map { it["v"] } shouldBe
                            List(300) { 9 }
                    }
                }
            }

            `when`("a secondary index is created after the handle was loaded") {
                then("rows inserted through the handle go into the new index too") {
                    withDb { db ->
                        db.createTable("a", "pk_a", schema)
                        val stale = db.loadTable("a")
                        db.createIndex(
                            "idx_v",
                            "pk_a",
                            "a",
                            false,
                            false,
                            IndexKeySchema(listOf(IndexColumn("v", ColumnType.INT, false))),
                        )
                        stale.insertRow(row(1L, 42))
                        stale.selectByIndex("idx_v", listOf(42)).shouldNotBeNull()
                        db.loadTable("a").selectByIndex("idx_v", listOf(42)).shouldNotBeNull()
                    }
                }
            }
        }

        given("a handle loaded before a column change") {
            `when`("a column is added") {
                then("the handle reads rows with the new column") {
                    withDb { db ->
                        db.createTable("a", "pk_a", schema)
                        val stale = db.loadTable("a").also { it.insertRow(row(1L)) }
                        db.addColumn("a", "w", ColumnType.STRING.name, nullable = true, defaultValue = null)
                        val read = stale.selectByKey(listOf(1L)).shouldNotBeNull()
                        read.toList().size shouldBe 3
                        read["w"].shouldBeNull()
                    }
                }
            }

            `when`("a column is dropped") {
                then("the handle reads rows without it") {
                    withDb { db ->
                        db.createTable("a", "pk_a", schema)
                        val stale = db.loadTable("a").also { it.insertRow(row(1L)) }
                        db.dropColumn("a", "v")
                        stale.selectByKey(listOf(1L)).shouldNotBeNull().toList() shouldBe listOf(1L)
                    }
                }
            }
        }
    })
