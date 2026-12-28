package sql.executor

import exception.DatabaseException
import schema.ColumnType
import schema.RowColumn
import sql.ast.Expr
import sql.ast.Literal
import sql.ast.Unary
import sql.ast.UnaryOp
import util.EntityType
import util.ErrorCode
import util.SQLErrorDetail
import util.requireOrThrow
import java.math.BigDecimal

/*
 * Type names and value expressions -> column types and JVM values (#56, D7). Shared by INSERT (VALUES), UPDATE
 * (the right side of SET) and DDL (CREATE TABLE, ALTER TABLE ADD COLUMN). See `docs/sql/executor.md` 2 (D7) and 4.
 */

/**
 * SQL type-name aliases (Postgres / MySQL names) and the [ColumnType] each stands for, on top of the `ColumnType` names
 * themselves (D7). Only one-word names: the parser reads a type name as a single identifier, so `double precision`,
 * `character varying` or `varchar(255)` never get here. `float` is not an alias: it is [ColumnType.FLOAT] (32-bit),
 * unlike Postgres where `float` means `double precision`.
 */
private val TYPE_ALIASES: Map<String, ColumnType> = mapOf(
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

/**
 * The [ColumnType] a SQL type name (lower case, as the lexer folds it) stands for: the `ColumnType` names plus the
 * aliases in [TYPE_ALIASES] (D7). An unknown name is `42704`.
 */
fun columnTypeOf(typeName: String): ColumnType {
    TYPE_ALIASES[typeName]?.let { return it }
    return try {
        ColumnType.valueOf(typeName.uppercase())
    } catch (_: IllegalArgumentException) {
        throw DatabaseException(
            ErrorCode.UNDEFINED_OBJECT,
            SQLErrorDetail(
                reason = "type '$typeName' does not exist",
                entityType = EntityType.COLUMN,
                entityName = typeName,
            ),
        )
    }
}

/**
 * The JVM value [expr] stores as in [column] (`INT` -> [Int], ...), or null for SQL NULL. Only a literal or a negated
 * number literal; anything else is `0A000`. Out of range is `22003`, a wrong kind of value `42804`, and date / UUID /
 * bytes columns (no literal syntax) `0A000`. NOT NULL is left to `Table`.
 */
fun coerceValue(expr: Expr, column: RowColumn): Any? {
    val value = constantOf(expr) ?: return null

    return when (column.type) {
        ColumnType.BYTE -> wholeNumber(value, column, Byte.MIN_VALUE..Byte.MAX_VALUE).toByte()

        ColumnType.SHORT -> wholeNumber(value, column, Short.MIN_VALUE..Short.MAX_VALUE).toShort()

        ColumnType.INT -> wholeNumber(value, column, Int.MIN_VALUE..Int.MAX_VALUE).toInt()

        ColumnType.LONG -> wholeNumber(value, column)

        ColumnType.FLOAT -> number(value, column).toFloat().also { finite(it.isFinite(), value, column) }

        ColumnType.DOUBLE -> number(value, column).toDouble().also { finite(it.isFinite(), value, column) }

        ColumnType.STRING -> exact<String>(value, column)

        ColumnType.BOOLEAN -> exact<Boolean>(value, column)

        ColumnType.LOCAL_DATE, ColumnType.LOCAL_DATE_TIME, ColumnType.INSTANT, ColumnType.UUID, ColumnType.BYTES ->
            throw unsupported("no literal syntax for a ${column.type} value (column '${column.name}')")
    }
}

/**
 * The constant [expr] stands for: a literal's value, or a minus in front of a number literal folded into a negative
 * number (the parser reads `-1` as `Unary(NEG, Literal(1))`; same rule as `Binder.negatedNumber`). Anything else needs
 * evaluation the executor doesn't have, so it is `0A000`.
 */
private fun constantOf(expr: Expr): Any? = when {
    expr is Literal -> expr.value

    expr is Unary && expr.op == UnaryOp.NEG -> when (val v = (expr.operand as? Literal)?.value) {
        is Long -> -v
        is BigDecimal -> v.negate()
        else -> throw unsupported("unary minus on anything but a numeric literal")
    }

    else -> throw unsupported("a value must be a literal; column references and arithmetic are not supported")
}

/**
 * [value] as a [Long] for a whole-number column: not an integer literal (a decimal, string or boolean) is `42804`
 * (D7), outside [range] (the column type's bounds; null for LONG, which any parsed integer fits) is `22003`.
 */
private fun wholeNumber(value: Any, column: RowColumn, range: IntRange? = null): Long {
    val whole = value as? Long ?: throw mismatch(value, column)
    requireOrThrow(range == null || whole in range) { outOfRange(value, column) }
    return whole
}

/** [value] itself if it already is the [T] a STRING / BOOLEAN column stores (no conversion), else `42804`. */
private inline fun <reified T : Any> exact(value: Any, column: RowColumn): T =
    value as? T ?: throw mismatch(value, column)

/** [value] as a [BigDecimal] for a FLOAT / DOUBLE column: an integer or decimal literal; anything else is `42804`. */
private fun number(value: Any, column: RowColumn): BigDecimal = when (value) {
    is Long -> BigDecimal.valueOf(value)
    is BigDecimal -> value
    else -> throw mismatch(value, column)
}

/** `22003` unless the FLOAT / DOUBLE conversion of [value] [isFinite] (too large a literal turns into infinity). */
private fun finite(isFinite: Boolean, value: Any, column: RowColumn) =
    requireOrThrow(isFinite) { outOfRange(value, column) }

private fun mismatch(value: Any, column: RowColumn): DatabaseException = DatabaseException(
    ErrorCode.DATATYPE_MISMATCH,
    SQLErrorDetail(
        reason = "${value::class.simpleName} value $value does not fit a ${column.type} column",
        entityType = EntityType.COLUMN,
        entityName = column.name,
    ),
)

private fun outOfRange(value: Any, column: RowColumn): DatabaseException = DatabaseException(
    ErrorCode.NUMBER_OUT_OF_RANGE,
    SQLErrorDetail(
        reason = "$value is out of range for a ${column.type} column",
        entityType = EntityType.COLUMN,
        entityName = column.name,
    ),
)

private fun unsupported(reason: String): DatabaseException = DatabaseException(
    ErrorCode.FEATURE_NOT_SUPPORTED,
    SQLErrorDetail(reason = reason, entityType = EntityType.EXPRESSION),
)
