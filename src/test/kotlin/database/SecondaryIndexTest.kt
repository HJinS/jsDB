package database

import exception.TableException
import helper.shouldThrowCode
import index.btree.BTree
import index.serializer.BinaryRowSerializer
import index.serializer.MultiColumnKeySerializer
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.MockKMatcherScope
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import schema.ColumnType
import schema.IndexColumn
import schema.IndexHandle
import schema.IndexKeySchema
import schema.IndexRow
import schema.Row
import schema.RowColumn
import schema.RowSchema
import util.EntityType
import util.ErrorCode

/**
 * #135 stub unit tests: what [SecondaryIndexLayout], [SecondaryIndex] and [uniqueViolation] must do. Every test here
 * fails with `NotImplementedError` until the stubs are filled in.
 *
 * The expected bytes are built the way `Table` and `DataBase.createIndex` build them today, so passing these means
 * the new code writes exactly what the old code wrote. Behavior through a real database is pinned separately by
 * `SecondaryIndexCharacterizationTest`. Design: `docs/database/index-entry.md`.
 */
class SecondaryIndexTest :
    BehaviorSpec({
        // Table order (id, age, name, email) differs from the composite index's order (name, age) on purpose.
        val rowSchema =
            RowSchema(
                listOf(
                    RowColumn("id", ColumnType.LONG, false, 0),
                    RowColumn("age", ColumnType.INT, true),
                    RowColumn("name", ColumnType.STRING, true),
                    RowColumn("email", ColumnType.STRING, true),
                ),
            )
        val primaryKeyColumns = listOf(IndexColumn("id", ColumnType.LONG, false))
        val primaryKeySerializer = MultiColumnKeySerializer(IndexKeySchema(primaryKeyColumns))
        val pkValueSerializer = BinaryRowSerializer(RowSchema(listOf(RowColumn("id", ColumnType.LONG, false, 0))))

        val emailColumns = listOf(IndexColumn("email", ColumnType.STRING, false))
        val emailKeySerializer = MultiColumnKeySerializer(IndexKeySchema(emailColumns))
        val compositeColumns =
            listOf(IndexColumn("name", ColumnType.STRING, false), IndexColumn("age", ColumnType.INT, true))
        val compositeKeySerializer = MultiColumnKeySerializer(IndexKeySchema(compositeColumns))

        fun MockKMatcherScope.eqBytes(expected: ByteArray) = match<ByteArray> { it.contentEquals(expected) }

        fun row(id: Long, age: Int?, name: String?, email: String?) = Row(rowSchema, listOf(id, age, name, email))

        fun handle(name: String, isPrimary: Boolean, isUnique: Boolean, columns: List<IndexColumn>, btree: BTree) =
            IndexHandle(
                IndexRow(0L, name, "users", null, isPrimary, isUnique, columns),
                btree,
                MultiColumnKeySerializer(IndexKeySchema(columns)),
                if (isPrimary) BinaryRowSerializer(rowSchema) else pkValueSerializer,
            )

        val primary = handle("users_pk", isPrimary = true, isUnique = true, primaryKeyColumns, mockk())

        fun layout(isUnique: Boolean, columns: List<IndexColumn> = emailColumns, name: String = "email_idx") =
            SecondaryIndexLayout(
                name,
                isUnique,
                columns.map { it.name },
                MultiColumnKeySerializer(IndexKeySchema(columns)),
                pkValueSerializer,
                primary,
            )

        fun emailKey(email: String?) = emailKeySerializer.serialize(listOf(email))

        fun pkValue(id: Long) = pkValueSerializer.serialize(listOf(id))

        given("SecondaryIndexLayout.entryOf") {
            then("the key is the index columns serialized, and the value is the primary key value-serialized") {
                val entry = layout(isUnique = true).entryOf(row(1L, 30, "kim", "a@x.com"))

                entry.key.contentEquals(emailKey("a@x.com")) shouldBe true
                entry.value.contentEquals(pkValue(1L)) shouldBe true
            }

            then("a composite key follows the index's column order, not the table's") {
                val entry = layout(isUnique = false, compositeColumns, "name_age_idx").entryOf(row(7L, 30, "kim", null))

                entry.key.contentEquals(compositeKeySerializer.serialize(listOf("kim", 30))) shouldBe true
                entry.value.contentEquals(pkValue(7L)) shouldBe true
            }

            then("a NULL key column is encoded like a value, so two NULL rows get the same key bytes") {
                val sut = layout(isUnique = true)

                val first = sut.entryOf(row(1L, 30, "kim", null))
                val second = sut.entryOf(row(2L, 40, "lee", null))

                first.key.contentEquals(emailKey(null)) shouldBe true
                first.key.contentEquals(second.key) shouldBe true
            }

            then("unique and non-unique indexes build the same bytes today (#125 changes the non-unique one)") {
                val r = row(1L, 30, "kim", "a@x.com")

                val unique = layout(isUnique = true).entryOf(r)
                val nonUnique = layout(isUnique = false).entryOf(r)

                unique.key.contentEquals(nonUnique.key) shouldBe true
                unique.value.contentEquals(nonUnique.value) shouldBe true
            }
        }

        given("SecondaryIndexLayout.primaryKeyBytesOf") {
            then("an entry from entryOf leads back to the primary tree's key bytes for that row") {
                val sut = layout(isUnique = false)

                val bytes = sut.primaryKeyBytesOf(sut.entryOf(row(42L, 30, "kim", "a@x.com")))

                bytes.contentEquals(primaryKeySerializer.serialize(listOf(42L))) shouldBe true
            }

            then("an entry read from a tree (key + stored value) works the same way") {
                val stored = IndexEntry(emailKey("a@x.com"), pkValue(9L))

                val bytes = layout(isUnique = true).primaryKeyBytesOf(stored)

                bytes.contentEquals(primaryKeySerializer.serialize(listOf(9L))) shouldBe true
            }
        }

        given("SecondaryIndexLayout.entriesForBackfill") {
            then("a non-unique index accepts duplicate keys and keeps the rows' order") {
                val rows = listOf(row(1L, 30, "kim", "dup@x.com"), row(2L, 40, "lee", "dup@x.com"))

                val entries = layout(isUnique = false).entriesForBackfill(rows)

                entries shouldHaveSize 2
                entries.map { it.value.toList() } shouldBe listOf(pkValue(1L).toList(), pkValue(2L).toList())
                entries.all { it.key.contentEquals(emailKey("dup@x.com")) } shouldBe true
            }

            then("a unique index rejects two rows with the same key, naming the index and saying why") {
                val rows = listOf(row(1L, 30, "kim", "dup@x.com"), row(2L, 40, "lee", "dup@x.com"))

                val error =
                    shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                        layout(isUnique = true).entriesForBackfill(rows)
                    }

                error.detail.entityType shouldBe EntityType.INDEX
                error.detail.entityName shouldBe "email_idx"
                error.detail.tableName shouldBe "users"
                error.detail.columnNames shouldBe listOf("email")
                error.detail.reason.shouldNotBeNull()
            }

            then("a unique index accepts many rows whose key is NULL (the backfill's NULL != NULL rule)") {
                val rows = listOf(row(1L, 30, "kim", null), row(2L, 40, "lee", null), row(3L, 50, "park", null))

                layout(isUnique = true).entriesForBackfill(rows) shouldHaveSize 3
            }

            then("a unique composite index skips a row if any one key column is NULL") {
                val sut = layout(isUnique = true, compositeColumns, "name_age_idx")
                val rows = listOf(row(1L, null, "kim", null), row(2L, null, "kim", null), row(3L, 30, "kim", null))

                sut.entriesForBackfill(rows) shouldHaveSize 3
            }

            then("no rows give no entries") {
                layout(isUnique = true).entriesForBackfill(emptyList()) shouldHaveSize 0
            }
        }

        given("SecondaryIndexLayout.uniqueViolation and the top-level uniqueViolation") {
            then("the layout's error is 23505 on this index, with the reason passed through") {
                val error = layout(isUnique = true).uniqueViolation(reason = "because")

                error.code shouldBe ErrorCode.UNIQUE_VIOLATION
                error.detail.entityType shouldBe EntityType.INDEX
                error.detail.entityName shouldBe "email_idx"
                error.detail.tableName shouldBe "users"
                error.detail.columnNames shouldBe listOf("email")
                error.detail.reason shouldBe "because"
            }

            then("without a reason, the detail carries none (what INSERT and UPDATE throw today)") {
                layout(isUnique = true).uniqueViolation().detail.reason shouldBe null
            }

            then("the top-level function builds the primary key's error too") {
                val error = uniqueViolation(EntityType.PRIMARY_INDEX, "users_pk", "users", listOf("id"))

                error.code shouldBe ErrorCode.UNIQUE_VIOLATION
                error.detail.entityType shouldBe EntityType.PRIMARY_INDEX
                error.detail.entityName shouldBe "users_pk"
                error.detail.columnNames shouldBe listOf("id")
            }
        }

        given("SecondaryIndexLayout.of") {
            then("takes name, uniqueness and columns from the handle") {
                val emailHandle = handle("email_idx", isPrimary = false, isUnique = true, emailColumns, mockk())

                val sut = SecondaryIndexLayout.of(emailHandle, primary)

                sut.indexName shouldBe "email_idx"
                sut.isUnique shouldBe true
                sut.keyColumnNames shouldBe listOf("email")
                sut.entryOf(row(1L, 30, "kim", "a@x.com")).key.contentEquals(emailKey("a@x.com")) shouldBe true
            }
        }

        given("SecondaryIndex writes") {
            then("insert puts the row's entry into the tree") {
                val btree = mockk<BTree>()
                every { btree.insert(any(), any()) } just Runs

                SecondaryIndex(layout(isUnique = false), btree).insert(row(1L, 30, "kim", "a@x.com"))

                verify(exactly = 1) { btree.insert(eqBytes(emailKey("a@x.com")), eqBytes(pkValue(1L))) }
            }

            then("delete removes by the row's key") {
                val btree = mockk<BTree>()
                every { btree.delete(any()) } just Runs

                SecondaryIndex(layout(isUnique = false), btree).delete(row(1L, 30, "kim", "a@x.com"))

                verify(exactly = 1) { btree.delete(eqBytes(emailKey("a@x.com"))) }
            }

            then("replace with an unchanged key updates in place (no delete, no insert)") {
                val btree = mockk<BTree>()
                every { btree.update(any(), any(), any()) } just Runs

                SecondaryIndex(layout(isUnique = true), btree)
                    .replace(row(1L, 30, "kim", "a@x.com"), row(1L, 31, "kim", "a@x.com"))

                verify(exactly = 1) {
                    btree.update(eqBytes(emailKey("a@x.com")), eqBytes(emailKey("a@x.com")), eqBytes(pkValue(1L)))
                }
                verify(exactly = 0) { btree.delete(any()) }
                verify(exactly = 0) { btree.insert(any(), any()) }
            }

            then("replace with a changed key deletes the old entry, then inserts the new one") {
                val btree = mockk<BTree>()
                every { btree.delete(any()) } just Runs
                every { btree.insert(any(), any()) } just Runs

                SecondaryIndex(layout(isUnique = true), btree)
                    .replace(row(1L, 30, "kim", "old@x.com"), row(1L, 30, "kim", "new@x.com"))

                verifyOrder {
                    btree.delete(eqBytes(emailKey("old@x.com")))
                    btree.insert(eqBytes(emailKey("new@x.com")), eqBytes(pkValue(1L)))
                }
                verify(exactly = 0) { btree.update(any(), any(), any()) }
            }
        }

        given("SecondaryIndex.checkUnique") {
            then("a non-unique index is never looked up") {
                val btree = mockk<BTree>()

                SecondaryIndex(layout(isUnique = false), btree).checkUnique(
                    listOf(
                        RowChange(null, row(1L, 30, "kim", "a@x.com")),
                        RowChange(null, row(2L, 30, "lee", "a@x.com")),
                    ),
                )

                verify(exactly = 0) { btree.search(any()) }
            }

            then("an INSERT whose key is free passes") {
                val btree = mockk<BTree>()
                every { btree.search(any<ByteArray>()) } returns null

                SecondaryIndex(
                    layout(isUnique = true),
                    btree,
                ).checkUnique(listOf(RowChange(null, row(1L, 30, "kim", "a@x.com"))))

                verify(exactly = 1) { btree.search(eqBytes(emailKey("a@x.com"))) }
            }

            then("an INSERT whose key is already in the tree is rejected with the index's 23505") {
                val btree = mockk<BTree>()
                every { btree.search(any<ByteArray>()) } returns pkValue(99L)

                val error =
                    shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                        SecondaryIndex(layout(isUnique = true), btree)
                            .checkUnique(listOf(RowChange(null, row(1L, 30, "kim", "a@x.com"))))
                    }

                error.detail.entityName shouldBe "email_idx"
                error.detail.reason shouldBe null
            }

            then("an INSERT of NULL clashes with a stored NULL (INSERT treats NULLs as equal)") {
                val btree = mockk<BTree>()
                every { btree.search(eqBytes(emailKey(null))) } returns pkValue(99L)

                shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                    SecondaryIndex(
                        layout(isUnique = true),
                        btree,
                    ).checkUnique(listOf(RowChange(null, row(1L, 30, "kim", null))))
                }
            }

            then("an UPDATE that keeps the key is not looked up, even though the tree holds that key") {
                val btree = mockk<BTree>()

                SecondaryIndex(layout(isUnique = true), btree)
                    .checkUnique(listOf(RowChange(row(1L, 30, "kim", "a@x.com"), row(1L, 31, "lee", "a@x.com"))))

                verify(exactly = 0) { btree.search(any()) }
            }

            then("an UPDATE to a key another row holds is rejected") {
                val btree = mockk<BTree>()
                every { btree.search(eqBytes(emailKey("b@x.com"))) } returns pkValue(2L)

                shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                    SecondaryIndex(layout(isUnique = true), btree)
                        .checkUnique(listOf(RowChange(row(1L, 30, "kim", "a@x.com"), row(1L, 30, "kim", "b@x.com"))))
                }
            }

            then("two changes in one batch claiming the same new key are rejected even if the tree lacks it") {
                val btree = mockk<BTree>()
                every { btree.search(any<ByteArray>()) } returns null

                shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                    SecondaryIndex(layout(isUnique = true), btree).checkUnique(
                        listOf(
                            RowChange(row(1L, 30, "kim", "a@x.com"), row(1L, 30, "kim", "same@x.com")),
                            RowChange(row(2L, 30, "lee", "b@x.com"), row(2L, 30, "lee", "same@x.com")),
                        ),
                    )
                }
            }

            then("a swap inside one batch is rejected, since the tree is checked as it is before any write") {
                val btree = mockk<BTree>()
                every { btree.search(eqBytes(emailKey("a@x.com"))) } returns pkValue(1L)
                every { btree.search(eqBytes(emailKey("b@x.com"))) } returns pkValue(2L)

                shouldThrowCode<TableException>(ErrorCode.UNIQUE_VIOLATION) {
                    SecondaryIndex(layout(isUnique = true), btree).checkUnique(
                        listOf(
                            RowChange(row(1L, 30, "kim", "a@x.com"), row(1L, 30, "kim", "b@x.com")),
                            RowChange(row(2L, 30, "lee", "b@x.com"), row(2L, 30, "lee", "a@x.com")),
                        ),
                    )
                }
            }

            then("an empty batch passes without touching the tree") {
                val btree = mockk<BTree>()

                SecondaryIndex(layout(isUnique = true), btree).checkUnique(emptyList())

                verify(exactly = 0) { btree.search(any()) }
            }
        }

        given("SecondaryIndex.of") {
            then("wraps the handle's tree with its layout") {
                val btree = mockk<BTree>()
                every { btree.insert(any(), any()) } just Runs
                val emailHandle = handle("email_idx", isPrimary = false, isUnique = true, emailColumns, btree)

                val sut = SecondaryIndex.of(emailHandle, primary)
                sut.insert(row(1L, 30, "kim", "a@x.com"))

                sut.layout.indexName shouldBe "email_idx"
                verify(exactly = 1) { btree.insert(eqBytes(emailKey("a@x.com")), eqBytes(pkValue(1L))) }
            }
        }
    })
