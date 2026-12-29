package database

import config.SimpleConfig
import config.StorageConfig
import exception.TableException
import helper.shouldThrowCode
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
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
import util.EntityType
import util.ErrorCode
import java.io.File
import kotlin.uuid.Uuid

/**
 * #135 characterization tests: what INSERT / UPDATE / DELETE and the `createIndex` backfill do to secondary indexes
 * today, through a real [DataBase]. They pass before the refactor and must pass, unchanged, after it.
 *
 * Every non-unique key used by an UPDATE or DELETE here belongs to one row only: with two rows on the same
 * non-unique key, UPDATE/DELETE corrupt the other row's entry today (#125), and that bug is not something to pin.
 *
 * Already covered elsewhere, so not repeated here (see `docs/database/index-entry.md`): the exact BTree calls
 * (`TableTest`), backfill of 500 rows / unique backfill failure / all-NULL unique backfill (`DataBaseTest`),
 * duplicate keys across leaves (`DuplicateKeyScanTest`), and the SQL path's `23505` (`ExecutorErrorTest`).
 */
class SecondaryIndexCharacterizationTest :
    BehaviorSpec({
        given("INSERT") {
            then("the row is found through the primary key, the unique index and the non-unique index") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, "a@x.com", 20, "kim"))

                    t.selectByKey(listOf(1L)).shouldNotBeNull()["name"] shouldBe "kim"
                    t.selectByIndex(EMAIL_UQ, listOf("a@x.com")).shouldNotBeNull()["name"] shouldBe "kim"
                    t.idsByAge(20) shouldBe listOf(1L)
                }
            }

            then("rows sharing a non-unique key are all found (INSERT alone never clashes on it)") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, "a@x.com", 20, "kim"))
                    t.insertRow(user(2L, "b@x.com", 20, "lee"))

                    t.idsByAge(20) shouldContainExactlyInAnyOrder listOf(1L, 2L)
                }
            }

            then("a key a unique index already holds fails with 23505 and writes nothing to any index") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, "a@x.com", 20, "kim"))

                    val error = shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                        t.insertRow(user(2L, "a@x.com", 30, "lee"))
                    }

                    error.detail.entityType shouldBe EntityType.INDEX
                    error.detail.entityName shouldBe EMAIL_UQ
                    error.detail.columnNames shouldBe listOf("email")
                    t.selectByKey(listOf(2L)).shouldBeNull()
                    t.idsByAge(30).shouldBeEmpty()
                    t.selectByIndex(EMAIL_UQ, listOf("a@x.com")).shouldNotBeNull()["id"] shouldBe 1L
                    t.allIds() shouldBe listOf(1L)
                }
            }

            then("a primary key already stored fails with 23505 on the primary index and writes nothing") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, "a@x.com", 20, "kim"))

                    val error = shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                        t.insertRow(user(1L, "b@x.com", 30, "lee"))
                    }

                    error.detail.entityType shouldBe EntityType.PRIMARY_INDEX
                    t.selectByIndex(EMAIL_UQ, listOf("b@x.com")).shouldBeNull()
                    t.idsByAge(30).shouldBeEmpty()
                    t.selectByKey(listOf(1L)).shouldNotBeNull()["email"] shouldBe "a@x.com"
                }
            }

            then("a second NULL in a unique column fails with 23505: INSERT treats NULLs as equal") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, null, 20, "kim"))

                    shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                        t.insertRow(user(2L, null, 30, "lee"))
                    }

                    t.allIds() shouldBe listOf(1L)
                    t.selectByIndex(EMAIL_UQ, listOf(null)).shouldNotBeNull()["id"] shouldBe 1L
                }
            }
        }

        given("UPDATE through updateRow") {
            then("a changed unique key moves the entry: the old key misses, the new key finds the row") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, "old@x.com", 20, "kim"))

                    t.updateRow(listOf(1L), user(1L, "new@x.com", 20, "kim"))

                    t.selectByIndex(EMAIL_UQ, listOf("old@x.com")).shouldBeNull()
                    t.selectByIndex(EMAIL_UQ, listOf("new@x.com")).shouldNotBeNull()["id"] shouldBe 1L
                    t.idsByAge(20) shouldBe listOf(1L)
                }
            }

            then("a changed non-unique key moves the entry") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, "a@x.com", 20, "kim"))
                    t.insertRow(user(2L, "b@x.com", 40, "lee"))

                    t.updateRow(listOf(1L), user(1L, "a@x.com", 25, "kim"))

                    t.idsByAge(20).shouldBeEmpty()
                    t.idsByAge(25) shouldBe listOf(1L)
                    t.idsByAge(40) shouldBe listOf(2L)
                }
            }

            then("unchanged keys still find the row, now with its new values (no self-clash on the unique index)") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, "a@x.com", 20, "kim"))
                    t.insertRow(user(2L, "b@x.com", 40, "lee"))

                    t.updateRow(listOf(1L), user(1L, "a@x.com", 20, "park"))

                    t.selectByIndex(EMAIL_UQ, listOf("a@x.com")).shouldNotBeNull()["name"] shouldBe "park"
                    t.selectByPrefix(AGE_IDX, listOf(20), emptyList()).map { it["name"] } shouldBe listOf("park")
                    t.selectByIndex(EMAIL_UQ, listOf("b@x.com")).shouldNotBeNull()["name"] shouldBe "lee"
                }
            }

            then("moving to a unique key another row holds fails with 23505 and changes neither row") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, "a@x.com", 20, "kim"))
                    t.insertRow(user(2L, "b@x.com", 40, "lee"))

                    shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                        t.updateRow(listOf(1L), user(1L, "b@x.com", 25, "kim"))
                    }

                    t.selectByIndex(EMAIL_UQ, listOf("a@x.com")).shouldNotBeNull()["id"] shouldBe 1L
                    t.selectByIndex(EMAIL_UQ, listOf("b@x.com")).shouldNotBeNull()["id"] shouldBe 2L
                    t.idsByAge(20) shouldBe listOf(1L)
                    t.idsByAge(25).shouldBeEmpty()
                }
            }

            then("setting a unique column to NULL while another row holds NULL fails with 23505") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, null, 20, "kim"))
                    t.insertRow(user(2L, "b@x.com", 40, "lee"))

                    shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                        t.updateRow(listOf(2L), user(2L, null, 40, "lee"))
                    }

                    t.selectByIndex(EMAIL_UQ, listOf("b@x.com")).shouldNotBeNull()["id"] shouldBe 2L
                }
            }
        }

        given("UPDATE through updateWhere") {
            then("two rows given the same new unique key fail with 23505 before either is written") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, "a@x.com", 20, "kim"))
                    t.insertRow(user(2L, "b@x.com", 40, "lee"))

                    shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                        t.updateWhere(PK, ALL, ALL) { row -> user(row["id"] as Long, "same@x.com", 50, "x") }
                    }

                    t.selectByIndex(EMAIL_UQ, listOf("same@x.com")).shouldBeNull()
                    t.selectByIndex(EMAIL_UQ, listOf("a@x.com")).shouldNotBeNull()["id"] shouldBe 1L
                    t.selectByIndex(EMAIL_UQ, listOf("b@x.com")).shouldNotBeNull()["id"] shouldBe 2L
                    t.idsByAge(50).shouldBeEmpty()
                }
            }

            then("swapping two unique keys in one batch is rejected (the check sees the index before any write)") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, "a@x.com", 20, "kim"))
                    t.insertRow(user(2L, "b@x.com", 40, "lee"))
                    val swapped = mapOf("a@x.com" to "b@x.com", "b@x.com" to "a@x.com")

                    shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                        t.updateWhere(PK, ALL, ALL) { row ->
                            user(row["id"] as Long, swapped.getValue(row["email"] as String), row["age"] as Int, "x")
                        }
                    }

                    t.selectByIndex(EMAIL_UQ, listOf("a@x.com")).shouldNotBeNull()["id"] shouldBe 1L
                    t.selectByIndex(EMAIL_UQ, listOf("b@x.com")).shouldNotBeNull()["id"] shouldBe 2L
                }
            }

            then("rows collected through a non-unique index and moved to new keys there are found under the new keys") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, "a@x.com", 10, "kim"))
                    t.insertRow(user(2L, "b@x.com", 11, "lee"))
                    t.insertRow(user(3L, "c@x.com", 90, "park"))

                    val affected = t.updateWhere(AGE_IDX, Bound(listOf(10), true), Bound(listOf(11), true)) { row ->
                        user(
                            row["id"] as Long,
                            row["email"] as String,
                            (row["age"] as Int) + 100,
                            row["name"] as String,
                        )
                    }

                    affected shouldBe 2
                    t.idsByAge(10).shouldBeEmpty()
                    t.idsByAge(11).shouldBeEmpty()
                    t.idsByAge(110) shouldBe listOf(1L)
                    t.idsByAge(111) shouldBe listOf(2L)
                    t.idsByAge(90) shouldBe listOf(3L)
                }
            }
        }

        given("DELETE") {
            then("deleteRow removes the row from every index and leaves the others findable") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, "a@x.com", 20, "kim"))
                    t.insertRow(user(2L, "b@x.com", 40, "lee"))

                    t.deleteRow(listOf(1L))

                    t.selectByIndex(EMAIL_UQ, listOf("a@x.com")).shouldBeNull()
                    t.idsByAge(20).shouldBeEmpty()
                    t.selectByIndex(EMAIL_UQ, listOf("b@x.com")).shouldNotBeNull()["id"] shouldBe 2L
                    t.idsByAge(40) shouldBe listOf(2L)
                }
            }

            then("a deleted row's unique key can be taken by a new row") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, "a@x.com", 20, "kim"))
                    t.deleteRow(listOf(1L))

                    t.insertRow(user(2L, "a@x.com", 30, "lee"))

                    t.selectByIndex(EMAIL_UQ, listOf("a@x.com")).shouldNotBeNull()["id"] shouldBe 2L
                }
            }

            then("deleteWhere through a non-unique index removes exactly the rows in range from every index") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, "a@x.com", 10, "kim"))
                    t.insertRow(user(2L, "b@x.com", 11, "lee"))
                    t.insertRow(user(3L, "c@x.com", 90, "park"))

                    val affected = t.deleteWhere(AGE_IDX, Bound(listOf(10), true), Bound(listOf(11), true))

                    affected shouldBe 2
                    t.allIds() shouldBe listOf(3L)
                    t.selectByIndex(EMAIL_UQ, listOf("a@x.com")).shouldBeNull()
                    t.selectByIndex(EMAIL_UQ, listOf("b@x.com")).shouldBeNull()
                    t.idsByAge(90) shouldBe listOf(3L)
                }
            }
        }

        given("createIndex backfill") {
            then("a unique index built over existing rows finds each of them and rejects a later duplicate") {
                withDb { db ->
                    db.createTable(TABLE, PK, USERS)
                    val before = db.loadTable(TABLE)
                    before.insertRow(user(1L, "a@x.com", 20, "kim"))
                    before.insertRow(user(2L, "b@x.com", 40, "lee"))

                    db.createIndex(EMAIL_UQ, PK, TABLE, isPrimary = false, isUnique = true, keySchema = EMAIL_KEY)

                    val t = db.loadTable(TABLE)
                    t.selectByIndex(EMAIL_UQ, listOf("a@x.com")).shouldNotBeNull()["id"] shouldBe 1L
                    t.selectByIndex(EMAIL_UQ, listOf("b@x.com")).shouldNotBeNull()["id"] shouldBe 2L
                    shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                        t.insertRow(user(3L, "a@x.com", 60, "park"))
                    }
                    shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                        t.updateRow(listOf(2L), user(2L, "a@x.com", 40, "lee"))
                    }
                }
            }

            then("a failed unique backfill (23505 with a reason) leaves the rows and other indexes as they were") {
                withUsers { db ->
                    val t = db.loadTable(TABLE)
                    t.insertRow(user(1L, "a@x.com", 20, "kim"))
                    t.insertRow(user(2L, "b@x.com", 20, "lee"))

                    val error = shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                        db.createIndex("age_uq", PK, TABLE, isPrimary = false, isUnique = true, keySchema = AGE_KEY)
                    }

                    error.detail.entityName shouldBe "age_uq"
                    error.detail.reason.shouldNotBeNull()
                    val after = db.loadTable(TABLE)
                    after.allIds() shouldBe listOf(1L, 2L)
                    after.idsByAge(20) shouldContainExactlyInAnyOrder listOf(1L, 2L)
                    after.selectByIndex(EMAIL_UQ, listOf("b@x.com")).shouldNotBeNull()["id"] shouldBe 2L
                    db.createIndex("age_uq", PK, TABLE, isPrimary = false, isUnique = false, keySchema = AGE_KEY)
                    val reused = db.loadTable(TABLE).selectByPrefix("age_uq", listOf(20), emptyList())
                    reused.map { it["id"] } shouldContainExactlyInAnyOrder listOf(1L, 2L)
                }
            }

            then("the backfill lets several NULLs into a unique index, but INSERT then rejects one more NULL") {
                // Today's two NULL rules side by side: the backfill skips NULL keys (NULL != NULL), INSERT/UPDATE
                // compare the encoded NULL (NULL = NULL). Pinned as-is for #135; see "오너가 정할 것" in the doc.
                withDb { db ->
                    db.createTable(TABLE, PK, USERS)
                    val before = db.loadTable(TABLE)
                    before.insertRow(user(1L, null, 20, "kim"))
                    before.insertRow(user(2L, null, 40, "lee"))

                    db.createIndex(EMAIL_UQ, PK, TABLE, isPrimary = false, isUnique = true, keySchema = EMAIL_KEY)

                    val t = db.loadTable(TABLE)
                    shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                        t.insertRow(user(3L, null, 60, "park"))
                    }
                    t.allIds() shouldBe listOf(1L, 2L)
                }
            }
        }
    }) {
    private companion object {
        const val POOL_SIZE = 100
        const val TABLE = "users"
        const val PK = "users_pk"
        const val EMAIL_UQ = "email_uq"
        const val AGE_IDX = "age_idx"

        val USERS =
            RowSchema(
                listOf(
                    RowColumn("id", ColumnType.LONG, false, 0),
                    RowColumn("email", ColumnType.STRING, true),
                    RowColumn("age", ColumnType.INT, true),
                    RowColumn("name", ColumnType.STRING, true),
                ),
            )
        val EMAIL_KEY = IndexKeySchema(listOf(IndexColumn("email", ColumnType.STRING, false)))
        val AGE_KEY = IndexKeySchema(listOf(IndexColumn("age", ColumnType.INT, false)))

        /** Both bounds open: the whole index. */
        val ALL = Bound<List<Any?>>(null, isInclusive = true)

        fun user(id: Long, email: String?, age: Int?, name: String?) = Row(USERS, listOf(id, email, age, name))

        fun Table.idsByAge(age: Int): List<Any?> = selectByPrefix(AGE_IDX, listOf(age), emptyList()).map { it["id"] }

        fun Table.allIds(): List<Any?> = fullScan(emptyList()).map { it["id"] }

        /** A fresh file database for one test, closed and deleted afterwards. */
        fun withDb(block: (DataBase) -> Unit) {
            val dbPath = "test-secondary-index-characterization-${Uuid.random()}.db"
            val db = DataBase(SimpleConfig(StorageConfig(dbPath = dbPath, poolSize = POOL_SIZE))).apply { initialize() }
            try {
                block(db)
            } finally {
                runCatching { db.close() }
                File(dbPath).delete()
            }
        }

        /** [withDb] with table `users`, a unique index on `email` and a non-unique one on `age`, still empty. */
        fun withUsers(block: (DataBase) -> Unit) = withDb { db ->
            db.createTable(TABLE, PK, USERS)
            db.createIndex(EMAIL_UQ, PK, TABLE, isPrimary = false, isUnique = true, keySchema = EMAIL_KEY)
            db.createIndex(AGE_IDX, PK, TABLE, isPrimary = false, isUnique = false, keySchema = AGE_KEY)
            block(db)
        }
    }
}
