package sql.executor

import exception.DatabaseException
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import util.EntityType
import util.ErrorCode
import util.SQLErrorDetail

/** [sqlStateOf] (#132): D6 in `docs/sql/executor.md`. */
class SqlStatesTest :
    BehaviorSpec({
        given("an exception thrown while running a statement") {
            `when`("it carries an ErrorCode") {
                then("its own SQLSTATE, unchanged") {
                    val error = DatabaseException(
                        ErrorCode.UNIQUE_VIOLATION,
                        SQLErrorDetail(entityType = EntityType.ROW),
                    )
                    sqlStateOf(error) shouldBe "23505"
                }
            }
            `when`("it carries no ErrorCode (a bug escaping as a JDK exception or an unfinished TODO)") {
                then("XX000 internal_error") {
                    listOf(
                        ClassCastException("x"),
                        IllegalStateException("x"),
                        IndexOutOfBoundsException("x"),
                        NotImplementedError("x"),
                    ).forEach { error -> sqlStateOf(error) shouldBe "XX000" }
                }
            }
        }
    })
