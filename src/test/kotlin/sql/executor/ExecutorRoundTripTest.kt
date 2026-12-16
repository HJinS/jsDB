package sql.executor

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import schema.ColumnType

/**
 * SQL string in, result out (#56): CREATE TABLE -> INSERT -> SELECT -> UPDATE / DELETE -> SELECT again, and the
 * other DDL statements the parser knows. Every test builds its own table with SQL, so nothing here works until
 * CREATE TABLE and INSERT do.
 *
 * Type names in CREATE TABLE are the [ColumnType] names (`int`, `string`, `boolean`); see the type-name rule in
 * `docs/sql/executor.md`.
 */
class ExecutorRoundTripTest :
    BehaviorSpec({
        val fx = ExecutorFixture("executor-round-trip")
        afterSpec { fx.close() }

        /** `t(id INT PRIMARY KEY, name STRING, score INT NOT NULL)` with rows (1,a,10) (2,b,20) (3,NULL,30). */
        fun scores(): String {
            val t = fx.freshName("scores")
            fx.ddl("CREATE TABLE $t (id int PRIMARY KEY, name string, score int NOT NULL)")
            fx.update("INSERT INTO $t VALUES (1, 'a', 10), (2, 'b', 20), (3, NULL, 30)") shouldBe 3
            return t
        }

        fun all(t: String) = fx.query("SELECT * FROM $t ORDER BY id").rows

        given("CREATE TABLE and INSERT") {
            `when`("several rows are inserted in one statement") {
                then("INSERT reports them all, and SELECT reads them back") {
                    val t = scores()
                    all(t) shouldContainExactly listOf(
                        listOf(1, "a", 10),
                        listOf(2, "b", 20),
                        listOf(3, null, 30),
                    )
                }
                then("the column metadata comes from the CREATE TABLE") {
                    val t = scores()
                    fx.query("SELECT * FROM $t").columns shouldContainExactly listOf(
                        ResultColumn("id", ColumnType.INT, nullable = false),
                        ResultColumn("name", ColumnType.STRING, nullable = true),
                        ResultColumn("score", ColumnType.INT, nullable = false),
                    )
                }
            }
            `when`("INSERT names its columns in another order and leaves one out") {
                then("values go to the named columns and the missing one is NULL") {
                    val t = scores()
                    fx.update("INSERT INTO $t (score, id) VALUES (40, 4)") shouldBe 1
                    fx.query("SELECT * FROM $t WHERE id = 4").rows shouldContainExactly listOf(listOf(4, null, 40))
                }
            }
            `when`("a value is a negative number") {
                then("it is stored as that number in the column's type") {
                    val t = scores()
                    fx.update("INSERT INTO $t VALUES (-1, 'neg', -5)") shouldBe 1
                    fx.query("SELECT * FROM $t WHERE id = -1").rows shouldContainExactly
                        listOf(listOf(-1, "neg", -5))
                }
            }
            `when`("the primary key is a table-level PRIMARY KEY (a, b)") {
                then("rows with the same a and different b are both kept, in key order") {
                    val t = fx.freshName("pairs")
                    fx.ddl("CREATE TABLE $t (a int, b int, v string, PRIMARY KEY (a, b))")
                    fx.update("INSERT INTO $t VALUES (1, 2, 'x'), (1, 1, 'y'), (0, 9, 'z')") shouldBe 3
                    fx.query("SELECT a, b, v FROM $t ORDER BY a, b").rows shouldContainExactly listOf(
                        listOf(0, 9, "z"),
                        listOf(1, 1, "y"),
                        listOf(1, 2, "x"),
                    )
                }
            }
            `when`("a boolean column is inserted and filtered") {
                then("TRUE and FALSE round-trip as booleans") {
                    val t = fx.freshName("flags")
                    fx.ddl("CREATE TABLE $t (id int PRIMARY KEY, on_off boolean NOT NULL)")
                    fx.update("INSERT INTO $t VALUES (1, TRUE), (2, FALSE)") shouldBe 2
                    fx.query("SELECT id, on_off FROM $t WHERE on_off = FALSE").rows shouldContainExactly
                        listOf(listOf(2, false))
                }
            }
        }

        given("UPDATE") {
            `when`("the WHERE needs a full scan") {
                then("only the matching row changes, and the count says 1") {
                    val t = scores()
                    fx.update("UPDATE $t SET score = 99 WHERE name = 'b'") shouldBe 1
                    all(t) shouldContainExactly listOf(
                        listOf(1, "a", 10),
                        listOf(2, "b", 99),
                        listOf(3, null, 30),
                    )
                }
            }
            `when`("the WHERE can use a secondary index") {
                then("every row in the range changes") {
                    val t = scores()
                    fx.ddl("CREATE INDEX idx_${t}_score ON $t (score)")
                    fx.update("UPDATE $t SET name = 'z' WHERE score >= 20") shouldBe 2
                    all(t) shouldContainExactly listOf(
                        listOf(1, "a", 10),
                        listOf(2, "z", 20),
                        listOf(3, "z", 30),
                    )
                }
            }
            `when`("it sets several columns, one of them to NULL") {
                then("both change") {
                    val t = scores()
                    fx.update("UPDATE $t SET name = NULL, score = 0 WHERE id = 1") shouldBe 1
                    fx.query("SELECT * FROM $t WHERE id = 1").rows shouldContainExactly listOf(listOf(1, null, 0))
                }
            }
            `when`("it has no WHERE") {
                then("every row changes") {
                    val t = scores()
                    fx.update("UPDATE $t SET score = 7") shouldBe 3
                    fx.query("SELECT score FROM $t").rows shouldContainExactly listOf(listOf(7), listOf(7), listOf(7))
                }
            }
            `when`("the WHERE matches nothing") {
                then("the count is 0 and nothing changes") {
                    val t = scores()
                    fx.update("UPDATE $t SET score = 1 WHERE id > 100") shouldBe 0
                    fx.update("UPDATE $t SET score = 1 WHERE name = NULL") shouldBe 0
                    all(t) shouldContainExactly listOf(
                        listOf(1, "a", 10),
                        listOf(2, "b", 20),
                        listOf(3, null, 30),
                    )
                }
            }
        }

        given("DELETE") {
            `when`("the WHERE is IS NULL") {
                then("the NULL row goes") {
                    val t = scores()
                    fx.update("DELETE FROM $t WHERE name IS NULL") shouldBe 1
                    fx.query("SELECT id FROM $t").firstColumn() shouldContainExactlyInAnyOrder listOf(1, 2)
                }
            }
            `when`("the WHERE is a primary-key range") {
                then("the rows in range go") {
                    val t = scores()
                    fx.update("DELETE FROM $t WHERE id >= 2") shouldBe 2
                    all(t) shouldContainExactly listOf(listOf(1, "a", 10))
                }
            }
            `when`("the WHERE is UNKNOWN for a row") {
                then("that row stays") {
                    val t = scores()
                    fx.update("DELETE FROM $t WHERE name <> 'a'") shouldBe 1
                    fx.query("SELECT id FROM $t").firstColumn() shouldContainExactlyInAnyOrder listOf(1, 3)
                }
            }
            `when`("it has no WHERE") {
                then("the table is empty and SELECT still reports its columns") {
                    val t = scores()
                    fx.update("DELETE FROM $t") shouldBe 3
                    val result = fx.query("SELECT id, name FROM $t")
                    result.rows.shouldBeEmpty()
                    result.columns.map { it.name } shouldContainExactly listOf("id", "name")
                }
            }
            `when`("the WHERE matches nothing") {
                then("the count is 0") {
                    val t = scores()
                    fx.update("DELETE FROM $t WHERE id = 100") shouldBe 0
                    all(t).size shouldBe 3
                }
            }
        }

        given("index DDL") {
            `when`("CREATE INDEX runs on a filled table") {
                then("queries through the new index see the existing rows") {
                    val t = scores()
                    fx.ddl("CREATE INDEX idx_${t}_name ON $t (name DESC)")
                    fx.query("SELECT id FROM $t ORDER BY name DESC").firstColumn() shouldContainExactly
                        listOf(2, 1, 3)
                }
            }
            `when`("DROP INDEX removes it") {
                then("the same query still answers, by a full scan") {
                    val t = scores()
                    fx.ddl("CREATE INDEX idx_${t}_score ON $t (score)")
                    fx.ddl("DROP INDEX idx_${t}_score")
                    fx.query("SELECT id FROM $t WHERE score = 20").firstColumn() shouldContainExactly listOf(2)
                }
            }
        }

        given("table DDL") {
            `when`("ALTER TABLE ADD COLUMN adds a nullable column") {
                then("it shows up last, NULL in the old rows, and can be written") {
                    val t = scores()
                    fx.ddl("ALTER TABLE $t ADD COLUMN bonus int")
                    val result = fx.query("SELECT * FROM $t ORDER BY id")
                    result.columns.last() shouldBe ResultColumn("bonus", ColumnType.INT, nullable = true)
                    result.rows.map { it.last() } shouldContainExactly listOf(null, null, null)
                    fx.update("UPDATE $t SET bonus = 5 WHERE id = 1") shouldBe 1
                    fx.query("SELECT bonus FROM $t WHERE id = 1").rows shouldContainExactly listOf(listOf(5))
                }
            }
            `when`("ALTER TABLE DROP COLUMN removes a column") {
                then("SELECT * no longer has it") {
                    val t = scores()
                    fx.ddl("ALTER TABLE $t DROP COLUMN name")
                    val result = fx.query("SELECT * FROM $t ORDER BY id")
                    result.columns.map { it.name } shouldContainExactly listOf("id", "score")
                    result.rows shouldContainExactly listOf(listOf(1, 10), listOf(2, 20), listOf(3, 30))
                }
            }
            `when`("DROP TABLE runs and the name is reused") {
                then("the new table starts empty") {
                    val t = scores()
                    fx.ddl("DROP TABLE $t")
                    fx.ddl("CREATE TABLE $t (id int PRIMARY KEY)")
                    fx.query("SELECT * FROM $t").rows.shouldBeEmpty()
                }
            }
        }
    })
