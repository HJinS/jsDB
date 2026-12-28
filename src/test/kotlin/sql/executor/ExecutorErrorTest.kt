package sql.executor

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import sql.executor.ExecutorFixture.Companion.USERS_ROWS

/**
 * Which SQLSTATE each kind of failure ends in (#56) - the "에러 매핑" table in `docs/sql/executor.md`. Most cases
 * run against a table filled through `DataBase`/`Table` ([ExecutorFixture.seedUsers]), so they don't wait on CREATE
 * TABLE or INSERT; a failed statement must leave that table as it was (checked last).
 *
 * The values marked "recommended" are not fixed by any existing code; change them here if the design doc's decision
 * goes another way.
 */
class ExecutorErrorTest :
    BehaviorSpec({
        val fx = ExecutorFixture("executor-error")
        afterSpec { fx.close() }
        val users = fx.seedUsers("users")

        given("SQL text that doesn't parse") {
            `when`("a keyword is misspelt") {
                then("42601 syntax_error") {
                    fx.failingState("SELEC id FROM $users") shouldBe "42601"
                }
            }
            `when`("a string literal is never closed") {
                then("42601 syntax_error") {
                    fx.failingState("SELECT id FROM $users WHERE name = 'kim") shouldBe "42601"
                }
            }
        }

        given("a table that doesn't exist") {
            `when`("any statement names it") {
                then("42P01 undefined_table") {
                    fx.failingState("SELECT * FROM nope") shouldBe "42P01"
                    fx.failingState("INSERT INTO nope VALUES (1)") shouldBe "42P01"
                    fx.failingState("UPDATE nope SET a = 1") shouldBe "42P01"
                    fx.failingState("DELETE FROM nope") shouldBe "42P01"
                    fx.failingState("DROP TABLE nope") shouldBe "42P01"
                }
            }
        }

        given("a column that doesn't exist") {
            `when`("it is in the WHERE, the select list, ORDER BY, a SET or an INSERT column list") {
                then("42703 undefined_column") {
                    fx.failingState("SELECT id FROM $users WHERE nope = 1") shouldBe "42703"
                    fx.failingState("SELECT nope FROM $users") shouldBe "42703"
                    fx.failingState("SELECT id FROM $users ORDER BY nope") shouldBe "42703"
                    fx.failingState("UPDATE $users SET nope = 1 WHERE id = 1") shouldBe "42703"
                    fx.failingState("INSERT INTO $users (id, nope) VALUES (9, 1)") shouldBe "42703"
                }
            }
        }

        given("a value of the wrong type") {
            `when`("a WHERE compares a number column with a string") {
                then("42804 datatype_mismatch") {
                    fx.failingState("SELECT id FROM $users WHERE id = 'x'") shouldBe "42804"
                }
            }
            `when`("INSERT or UPDATE puts a string into an INT column") {
                then("42804 datatype_mismatch") {
                    fx.failingState("INSERT INTO $users VALUES ('x', 'n', 1, TRUE)") shouldBe "42804"
                    fx.failingState("UPDATE $users SET age = 'x' WHERE id = 1") shouldBe "42804"
                }
            }
            `when`("a number doesn't fit the INT column") {
                then("22003 numeric_value_out_of_range") {
                    fx.failingState("INSERT INTO $users VALUES (3000000000, 'n', 1, TRUE)") shouldBe "22003"
                }
            }
        }

        given("constraint violations") {
            `when`("a NOT NULL column gets NULL, written or left out") {
                then("23502 not_null_violation") {
                    fx.failingState("INSERT INTO $users VALUES (9, 'n', 1, NULL)") shouldBe "23502"
                    fx.failingState("INSERT INTO $users (id, name) VALUES (9, 'n')") shouldBe "23502"
                    fx.failingState("UPDATE $users SET active = NULL WHERE id = 1") shouldBe "23502"
                }
            }
            `when`("a primary key or unique index key is already taken") {
                then("23505 unique_violation") {
                    fx.failingState("INSERT INTO $users VALUES (1, 'new', 1, TRUE)") shouldBe "23505"
                    fx.failingState("INSERT INTO $users VALUES (9, 'kim', 1, TRUE)") shouldBe "23505"
                    fx.failingState("UPDATE $users SET name = 'kim' WHERE id = 2") shouldBe "23505"
                }
            }
        }

        given("DDL on names already in use") {
            `when`("CREATE TABLE reuses a table name") {
                then("42P07 duplicate_table") {
                    fx.failingState("CREATE TABLE $users (id int PRIMARY KEY)") shouldBe "42P07"
                }
            }
            `when`("CREATE INDEX reuses an index name") {
                then("42710 duplicate_object") {
                    fx.failingState("CREATE INDEX idx_${users}_age ON $users (name)") shouldBe "42710"
                }
            }
            `when`("CREATE TABLE names an unknown type (recommended)") {
                then("42704 undefined_object") {
                    fx.failingState("CREATE TABLE ${fx.freshName("bad_type")} (id foo PRIMARY KEY)") shouldBe "42704"
                }
            }
        }

        given("LIMIT / OFFSET out of range") {
            `when`("either is negative") {
                then("2201W / 2201X") {
                    fx.failingState("SELECT id FROM $users LIMIT -1") shouldBe "2201W"
                    fx.failingState("SELECT id FROM $users OFFSET -1") shouldBe "2201X"
                }
            }
        }

        given("valid SQL the engine doesn't support") {
            `when`("UPDATE changes the primary key, or a WHERE uses LIKE") {
                then("0A000 feature_not_supported") {
                    fx.failingState("UPDATE $users SET id = 10 WHERE id = 1") shouldBe "0A000"
                    fx.failingState("SELECT id FROM $users WHERE name LIKE 'k%'") shouldBe "0A000"
                }
            }
        }

        given("INSERT with the wrong number of values (recommended)") {
            `when`("a row has more or fewer values than target columns") {
                then("42601 syntax_error, as PostgreSQL reports it") {
                    fx.failingState("INSERT INTO $users VALUES (9, 'n')") shouldBe "42601"
                    fx.failingState("INSERT INTO $users (id, active) VALUES (9, TRUE, 1)") shouldBe "42601"
                }
            }
        }

        given("all the failures above") {
            `when`("the table is read afterwards") {
                then("none of them changed it") {
                    fx.query("SELECT * FROM $users").rows shouldContainExactlyInAnyOrder USERS_ROWS
                }
            }
        }
    })
