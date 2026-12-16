package sql.executor

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import schema.ColumnType
import sql.executor.ExecutorFixture.Companion.USERS_COLUMNS
import sql.executor.ExecutorFixture.Companion.USERS_ROWS
import sql.planner.Filter
import sql.planner.FullScan
import sql.planner.IndexScan
import sql.planner.Limit
import sql.planner.Sort

/**
 * SELECT through [Executor] (#56), on a table filled straight through `DataBase`/`Table` (see
 * [ExecutorFixture.seedUsers]) so these pass as soon as SELECT works, before CREATE TABLE and INSERT do.
 *
 * Rows ([ExecutorFixture.USERS_ROWS]):
 * ```
 * id | name | age  | active
 *  1 | kim  |   30 | true
 *  2 | lee  | NULL | false
 *  3 | NULL |   25 | true
 *  4 | choi |   30 | false
 *  5 | park | NULL | true
 * ```
 * Without ORDER BY the row order isn't promised, so those results are compared in any order.
 */
class ExecutorSelectTest :
    BehaviorSpec({
        val fx = ExecutorFixture("executor-select")
        afterSpec { fx.close() }
        val users = fx.seedUsers("users")

        given("SELECT * without WHERE") {
            `when`("it runs") {
                then("columns are the table's, in table order, with type and nullability") {
                    fx.query("SELECT * FROM $users").columns shouldContainExactly USERS_COLUMNS
                }
                then("every row comes back with every value") {
                    fx.query("SELECT * FROM $users").rows shouldContainExactlyInAnyOrder USERS_ROWS
                }
            }
        }

        given("a select list naming columns") {
            `when`("it names them out of table order") {
                then("columns and values follow the select list") {
                    val result = fx.query("SELECT name, id FROM $users WHERE id = 1")
                    result.columns shouldContainExactly listOf(
                        ResultColumn("name", ColumnType.STRING, nullable = true),
                        ResultColumn("id", ColumnType.INT, nullable = false),
                    )
                    result.rows shouldContainExactly listOf(listOf("kim", 1))
                }
            }
        }

        given("a WHERE no index can serve") {
            `when`("it is on a column without an index") {
                then("a full scan + Filter returns the matching rows") {
                    val sql = "SELECT id FROM $users WHERE active = TRUE"
                    fx.planOf(sql).shouldBeInstanceOf<Filter>().child.shouldBeInstanceOf<FullScan>()
                    fx.query(sql).firstColumn() shouldContainExactlyInAnyOrder listOf(1, 3, 5)
                }
            }
        }

        given("a WHERE an index can serve") {
            `when`("it pins a secondary index column with =") {
                then("the index scan returns both rows with that value") {
                    val sql = "SELECT id FROM $users WHERE age = 30"
                    fx.planOf(sql).shouldBeInstanceOf<IndexScan>().indexName shouldBe "idx_${users}_age"
                    fx.query(sql).firstColumn() shouldContainExactlyInAnyOrder listOf(1, 4)
                }
            }
            `when`("it is a range on the primary key") {
                then("the primary index scan returns the rows in range") {
                    val sql = "SELECT id FROM $users WHERE id >= 3"
                    // a range term stays in the Filter too (IndexMatch.consumed); only `=` terms leave it
                    fx.planOf(sql).shouldBeInstanceOf<Filter>().child.shouldBeInstanceOf<IndexScan>()
                        .indexName shouldBe "pk_$users"
                    fx.query(sql).firstColumn() shouldContainExactlyInAnyOrder listOf(3, 4, 5)
                }
            }
            `when`("it is a range on a nullable indexed column") {
                then("the NULL rows the scan walks over are still dropped (range terms stay in the Filter)") {
                    val sql = "SELECT id FROM $users WHERE age < 28"
                    fx.planOf(sql).shouldBeInstanceOf<Filter>().child.shouldBeInstanceOf<IndexScan>()
                    fx.query(sql).firstColumn() shouldContainExactly listOf(3)
                }
            }
            `when`("it pins a unique index column") {
                then("the one row comes back") {
                    val sql = "SELECT id, name FROM $users WHERE name = 'kim'"
                    fx.planOf(sql).shouldBeInstanceOf<IndexScan>().indexName shouldBe "uq_${users}_name"
                    fx.query(sql).rows shouldContainExactly listOf(listOf(1, "kim"))
                }
            }
        }

        given("a WHERE that matches nothing") {
            `when`("it runs") {
                then("rows are empty but the columns are still reported") {
                    val result = fx.query("SELECT * FROM $users WHERE id > 100")
                    result.rows.shouldBeEmpty()
                    result.columns shouldContainExactly USERS_COLUMNS
                }
            }
        }

        given("conditions that meet NULL") {
            `when`("a comparison hits a NULL age") {
                then("UNKNOWN is dropped like FALSE") {
                    fx.query("SELECT id FROM $users WHERE age > 20").firstColumn() shouldContainExactlyInAnyOrder
                        listOf(1, 3, 4)
                }
            }
            `when`("NOT wraps a comparison on NULL") {
                then("NOT UNKNOWN is still UNKNOWN, so the NULL rows stay out") {
                    fx.query("SELECT id FROM $users WHERE NOT (age > 26)").firstColumn() shouldContainExactly
                        listOf(3)
                }
            }
            `when`("NOT IN meets NULL") {
                then("the NULL rows stay out") {
                    fx.query("SELECT id FROM $users WHERE age NOT IN (25)").firstColumn() shouldContainExactlyInAnyOrder
                        listOf(1, 4)
                }
            }
            `when`("the condition is = NULL") {
                then("no row matches, not even the NULL ones") {
                    fx.query("SELECT id FROM $users WHERE age = NULL").rows.shouldBeEmpty()
                }
            }
            `when`("the condition is IS NULL / IS NOT NULL") {
                then("it splits the rows by NULL") {
                    fx.query("SELECT id FROM $users WHERE age IS NULL").firstColumn() shouldContainExactlyInAnyOrder
                        listOf(2, 5)
                    fx.query("SELECT id FROM $users WHERE age IS NOT NULL").firstColumn() shouldContainExactlyInAnyOrder
                        listOf(1, 3, 4)
                }
            }
            `when`("UNKNOWN meets OR") {
                then("UNKNOWN OR TRUE keeps the row, UNKNOWN OR FALSE drops it") {
                    val ids = fx.query("SELECT id FROM $users WHERE age > 26 OR active = TRUE").firstColumn()
                    ids shouldContainExactlyInAnyOrder listOf(1, 3, 4, 5)
                }
            }
        }

        given("ORDER BY that needs a Sort") {
            `when`("it is ascending") {
                then("NULL comes first, ties broken by the next column") {
                    val sql = "SELECT id, age FROM $users ORDER BY age, id"
                    fx.planOf(sql).shouldBeInstanceOf<Sort>()
                    fx.query(sql).firstColumn() shouldContainExactly listOf(2, 5, 3, 1, 4)
                }
            }
            `when`("it is descending") {
                then("NULL comes last") {
                    val sql = "SELECT id, age FROM $users ORDER BY age DESC, id"
                    fx.planOf(sql).shouldBeInstanceOf<Sort>()
                    fx.query(sql).firstColumn() shouldContainExactly listOf(1, 4, 3, 2, 5)
                }
            }
        }

        given("ORDER BY an index already gives") {
            `when`("it is ascending") {
                then("the index order comes back as is, NULL first") {
                    val sql = "SELECT id FROM $users ORDER BY name"
                    fx.planOf(sql).shouldBeInstanceOf<IndexScan>()
                    fx.query(sql).firstColumn() shouldContainExactly listOf(3, 4, 1, 2, 5)
                }
            }
            `when`("it is descending") {
                then("the index is walked backward, NULL last") {
                    val sql = "SELECT id FROM $users ORDER BY name DESC"
                    fx.planOf(sql).shouldBeInstanceOf<IndexScan>()
                    fx.query(sql).firstColumn() shouldContainExactly listOf(5, 2, 1, 4, 3)
                }
            }
        }

        given("LIMIT and OFFSET") {
            `when`("both are set on an index-ordered scan") {
                then("OFFSET rows are skipped, then LIMIT rows kept") {
                    val sql = "SELECT id FROM $users ORDER BY id LIMIT 2 OFFSET 1"
                    fx.planOf(sql).shouldBeInstanceOf<Limit>().child.shouldBeInstanceOf<IndexScan>()
                    fx.query(sql).firstColumn() shouldContainExactly listOf(2, 3)
                }
            }
            `when`("LIMIT sits on a Sort") {
                then("rows are cut after sorting") {
                    val sql = "SELECT id FROM $users ORDER BY age, id LIMIT 2"
                    fx.planOf(sql).shouldBeInstanceOf<Limit>().child.shouldBeInstanceOf<Sort>()
                    fx.query(sql).firstColumn() shouldContainExactly listOf(2, 5)
                }
            }
            `when`("there is also a WHERE") {
                then("OFFSET counts only rows that passed the WHERE") {
                    fx.query("SELECT id FROM $users WHERE active = TRUE ORDER BY id LIMIT 2 OFFSET 1")
                        .firstColumn() shouldContainExactly listOf(3, 5)
                }
            }
            `when`("only OFFSET is set (LIMIT is null)") {
                then("everything after the offset comes back") {
                    fx.query("SELECT id FROM $users ORDER BY id OFFSET 3").firstColumn() shouldContainExactly
                        listOf(4, 5)
                }
            }
            `when`("only LIMIT is set (OFFSET is null)") {
                then("the first rows come back") {
                    fx.query("SELECT id FROM $users ORDER BY id LIMIT 1").firstColumn() shouldContainExactly listOf(1)
                }
            }
            `when`("LIMIT is 0") {
                then("no rows, columns still reported") {
                    val result = fx.query("SELECT id FROM $users LIMIT 0")
                    result.rows.shouldBeEmpty()
                    result.columns shouldContainExactly listOf(ResultColumn("id", ColumnType.INT, nullable = false))
                }
            }
            `when`("OFFSET is past the last row") {
                then("no rows") {
                    fx.query("SELECT id FROM $users ORDER BY id OFFSET 10").rows.shouldBeEmpty()
                }
            }
        }

        given("the seed rows") {
            `when`("SELECT runs several times") {
                then("nothing is changed by reading") {
                    fx.query("SELECT * FROM $users").rows shouldContainExactlyInAnyOrder USERS_ROWS
                    fx.query("SELECT * FROM $users").rows shouldContainExactlyInAnyOrder USERS_ROWS
                }
            }
        }
    })
