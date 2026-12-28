package sql.executor

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import schema.ColumnType

/**
 * The executor rules #56 decided that [ExecutorRoundTripTest] and [ExecutorErrorTest] don't pin down (#132): the
 * PRIMARY KEY rules of CREATE TABLE (D9), ALTER TABLE ADD COLUMN, value conversion (D7) and how much of a multi-row
 * INSERT survives a failure (D8). See `docs/sql/executor.md`.
 */
class ExecutorRulesTest :
    BehaviorSpec({
        val fx = ExecutorFixture("executor-rules")
        afterSpec { fx.close() }

        given("CREATE TABLE with a bad PRIMARY KEY") {
            `when`("there is no primary key, or more than one declaration") {
                then("42P16 invalid_table_definition") {
                    fx.failingState("CREATE TABLE ${fx.freshName("pk")} (a int)") shouldBe "42P16"
                    fx.failingState(
                        "CREATE TABLE ${fx.freshName("pk")} (a int PRIMARY KEY, b int PRIMARY KEY)",
                    ) shouldBe "42P16"
                    fx.failingState(
                        "CREATE TABLE ${fx.freshName("pk")} (a int PRIMARY KEY, b int, PRIMARY KEY (b))",
                    ) shouldBe "42P16"
                }
            }
            `when`("a table-level PRIMARY KEY names a column the table doesn't have") {
                then("42703 undefined_column") {
                    fx.failingState("CREATE TABLE ${fx.freshName("pk")} (a int, PRIMARY KEY (nope))") shouldBe "42703"
                }
            }
            `when`("a table-level PRIMARY KEY names a column twice") {
                then("42701 duplicate_column") {
                    fx.failingState("CREATE TABLE ${fx.freshName("pk")} (a int, PRIMARY KEY (a, a))") shouldBe "42701"
                }
            }
            `when`("the same name is used again after each of those failures") {
                then("the table is created, so the failure left nothing in the catalog (#126)") {
                    val bad = listOf(
                        "(a int)",
                        "(a int PRIMARY KEY, b int PRIMARY KEY)",
                        "(a int PRIMARY KEY, b int, PRIMARY KEY (b))",
                        "(a int, PRIMARY KEY (nope))",
                        "(a int, PRIMARY KEY (a, a))",
                    )
                    bad.forEach { definition ->
                        val t = fx.freshName("retry")
                        fx.failingState("CREATE TABLE $t $definition")
                        fx.ddl("CREATE TABLE $t (a int PRIMARY KEY)")
                        fx.update("INSERT INTO $t VALUES (1)") shouldBe 1
                        fx.query("SELECT * FROM $t").rows shouldContainExactly listOf(listOf(1))
                    }
                }
            }
        }

        given("CREATE TABLE with a good PRIMARY KEY") {
            `when`("the table-level PRIMARY KEY lists its columns in another order than the table") {
                then("the key order is the PRIMARY KEY's, so an unsorted scan follows b, then a") {
                    val t = fx.freshName("pk_order")
                    fx.ddl("CREATE TABLE $t (a int, b int, PRIMARY KEY (b, a))")
                    fx.update("INSERT INTO $t VALUES (1, 2), (2, 1), (3, 1)") shouldBe 3
                    fx.query("SELECT * FROM $t").rows shouldContainExactly listOf(
                        listOf(2, 1),
                        listOf(3, 1),
                        listOf(1, 2),
                    )
                }
            }
            `when`("the PRIMARY KEY has a CONSTRAINT name") {
                then("that name is the primary index, so an index of the same name is 42710") {
                    val t = fx.freshName("named_pk")
                    val pkName = "${t}_my_pk"
                    fx.ddl("CREATE TABLE $t (id int, v int, CONSTRAINT $pkName PRIMARY KEY (id))")
                    fx.failingState("CREATE INDEX $pkName ON $t (v)") shouldBe "42710"
                }
            }
        }

        given("ALTER TABLE ADD COLUMN") {
            `when`("the new column is a PRIMARY KEY") {
                then("0A000 feature_not_supported") {
                    val t = fx.freshName("add")
                    fx.ddl("CREATE TABLE $t (id int PRIMARY KEY)")
                    fx.failingState("ALTER TABLE $t ADD COLUMN c int PRIMARY KEY") shouldBe "0A000"
                }
            }
            `when`("the new column is NOT NULL (no DEFAULT to fill the old rows)") {
                then("23502 not_null_violation") {
                    val t = fx.freshName("add")
                    fx.ddl("CREATE TABLE $t (id int PRIMARY KEY)")
                    fx.failingState("ALTER TABLE $t ADD COLUMN c int NOT NULL") shouldBe "23502"
                }
            }
            `when`("the type is an alias (integer)") {
                then("the column is stored as INT and the table can still be read and written") {
                    val t = fx.freshName("add")
                    fx.ddl("CREATE TABLE $t (id int PRIMARY KEY)")
                    fx.update("INSERT INTO $t VALUES (1)") shouldBe 1
                    fx.ddl("ALTER TABLE $t ADD COLUMN c integer")
                    fx.query("SELECT * FROM $t").columns shouldContainExactly listOf(
                        ResultColumn("id", ColumnType.INT, nullable = false),
                        ResultColumn("c", ColumnType.INT, nullable = true),
                    )
                    fx.update("UPDATE $t SET c = 5 WHERE id = 1") shouldBe 1
                    fx.query("SELECT * FROM $t").rows shouldContainExactly listOf(listOf(1, 5))
                }
            }
        }

        given("values converted to the column's type") {
            /** One column of each kind the value rules treat differently. */
            fun typed(): String {
                val t = fx.freshName("typed")
                fx.ddl(
                    "CREATE TABLE $t (id int PRIMARY KEY, sh short, tiny byte, d double, f float, " +
                        "s string, flag boolean, day date)",
                )
                return t
            }

            `when`("a number is at the edge of a SHORT or BYTE column") {
                then("the edge fits and one past it is 22003") {
                    val t = typed()
                    fx.update("INSERT INTO $t (id, sh, tiny) VALUES (1, 32767, 127), (2, -32768, -128)") shouldBe 2
                    fx.query("SELECT sh, tiny FROM $t ORDER BY id").rows shouldContainExactly listOf(
                        listOf(32767.toShort(), 127.toByte()),
                        listOf((-32768).toShort(), (-128).toByte()),
                    )
                    fx.failingState("INSERT INTO $t (id, sh) VALUES (3, 32768)") shouldBe "22003"
                    fx.failingState("INSERT INTO $t (id, tiny) VALUES (3, 128)") shouldBe "22003"
                    fx.failingState("INSERT INTO $t (id, tiny) VALUES (3, -129)") shouldBe "22003"
                }
            }
            `when`("a DOUBLE or FLOAT column gets an integer or a decimal") {
                then("both are stored as that floating-point type") {
                    val t = typed()
                    fx.update("INSERT INTO $t (id, d, f) VALUES (1, 3, 1.5)") shouldBe 1
                    fx.query("SELECT d, f FROM $t WHERE id = 1").rows shouldContainExactly listOf(listOf(3.0, 1.5f))
                }
            }
            `when`("a number is too large for a DOUBLE or FLOAT column") {
                then("22003 instead of storing infinity") {
                    val t = typed()
                    fx.failingState("INSERT INTO $t (id, d) VALUES (1, 1e400)") shouldBe "22003"
                    fx.failingState("INSERT INTO $t (id, f) VALUES (1, 1e40)") shouldBe "22003"
                }
            }
            `when`("the value is the wrong kind for the column") {
                then("42804 datatype_mismatch") {
                    val t = typed()
                    fx.failingState("INSERT INTO $t (id) VALUES (3.5)") shouldBe "42804"
                    fx.failingState("INSERT INTO $t (id, s) VALUES (1, 1)") shouldBe "42804"
                    fx.failingState("INSERT INTO $t (id, flag) VALUES (1, 'x')") shouldBe "42804"
                }
            }
            `when`("the value is not a constant (a column, arithmetic, a minus on a string)") {
                then("0A000 feature_not_supported") {
                    val t = typed()
                    fx.update("INSERT INTO $t (id, sh) VALUES (1, 1)") shouldBe 1
                    fx.failingState("UPDATE $t SET sh = id WHERE id = 1") shouldBe "0A000"
                    fx.failingState("INSERT INTO $t (id) VALUES (1 + 2)") shouldBe "0A000"
                    fx.failingState("INSERT INTO $t (id, s) VALUES (2, -'x')") shouldBe "0A000"
                }
            }
            `when`("a column type has no literal syntax (date)") {
                then("a value is 0A000, but NULL is stored") {
                    val t = typed()
                    fx.failingState("INSERT INTO $t (id, day) VALUES (1, '2026-01-01')") shouldBe "0A000"
                    fx.update("INSERT INTO $t (id, day) VALUES (1, NULL)") shouldBe 1
                    fx.query("SELECT day FROM $t WHERE id = 1").rows shouldContainExactly listOf(listOf(null))
                }
            }
        }

        given("a multi-row INSERT that fails on its second row") {
            `when`("the second row's value doesn't convert") {
                then("no row is written, because every row is converted before the first write (D8)") {
                    val t = fx.freshName("atomic")
                    fx.ddl("CREATE TABLE $t (id int PRIMARY KEY, v int)")
                    fx.failingState("INSERT INTO $t VALUES (1, 10), (2, 'x')") shouldBe "42804"
                    fx.query("SELECT * FROM $t").rows.shouldBeEmpty()
                }
            }
            `when`("the second row repeats the first row's key") {
                then("the first row stays: per-row checks can't be rolled back without a WAL (D8 limitation)") {
                    val t = fx.freshName("atomic")
                    fx.ddl("CREATE TABLE $t (id int PRIMARY KEY, v int)")
                    fx.failingState("INSERT INTO $t VALUES (1, 10), (1, 20)") shouldBe "23505"
                    fx.query("SELECT * FROM $t").rows shouldContainExactly listOf(listOf(1, 10))
                }
            }
        }
    })
