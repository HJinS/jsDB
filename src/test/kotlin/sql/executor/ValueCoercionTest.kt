package sql.executor

import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import schema.ColumnType

/** [columnTypeOf] (#132): the `ColumnType` names and the alias table of D7 in `docs/sql/executor.md`. */
class ValueCoercionTest :
    BehaviorSpec({
        given("a type name") {
            `when`("it is a ColumnType name in lower case, as the lexer folds it") {
                then("it is that ColumnType") {
                    ColumnType.entries.forEach { type ->
                        columnTypeOf(type.name.lowercase()) shouldBe type
                    }
                }
            }
            `when`("it is one of the aliases") {
                then("it is the ColumnType the alias stands for") {
                    val aliases = mapOf(
                        "integer" to ColumnType.INT,
                        "int4" to ColumnType.INT,
                        "bigint" to ColumnType.LONG,
                        "int8" to ColumnType.LONG,
                        "smallint" to ColumnType.SHORT,
                        "int2" to ColumnType.SHORT,
                        "tinyint" to ColumnType.BYTE,
                        "real" to ColumnType.FLOAT,
                        "float4" to ColumnType.FLOAT,
                        "float8" to ColumnType.DOUBLE,
                        "text" to ColumnType.STRING,
                        "varchar" to ColumnType.STRING,
                        "bool" to ColumnType.BOOLEAN,
                        "date" to ColumnType.LOCAL_DATE,
                        "timestamp" to ColumnType.LOCAL_DATE_TIME,
                        "timestamptz" to ColumnType.INSTANT,
                        "bytea" to ColumnType.BYTES,
                        "blob" to ColumnType.BYTES,
                    )
                    aliases.forEach { (name, type) -> columnTypeOf(name) shouldBe type }
                }
            }
            `when`("it is float") {
                then("it is the 32-bit FLOAT, not PostgreSQL's double precision") {
                    columnTypeOf("float") shouldBe ColumnType.FLOAT
                }
            }
            `when`("it is not a known name (char is left out on purpose)") {
                then("42704 undefined_object") {
                    listOf("char", "foo", "number").forEach { name ->
                        sqlStateOf(shouldThrowAny { columnTypeOf(name) }) shouldBe "42704"
                    }
                }
            }
        }
    })
