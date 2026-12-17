package sql.executor

import schema.ColumnType
import schema.RowColumn
import sql.ast.Expr

/*
 * Type names and value expressions -> column types and JVM values (#56, D7). Shared by INSERT (VALUES), UPDATE
 * (the right side of SET) and DDL (CREATE TABLE, ALTER TABLE ADD COLUMN). See `docs/sql/executor.md` 2 (D7) and 4.
 */

/**
 * The [ColumnType] a SQL type name (lower case, as the lexer folds it) stands for: the `ColumnType` names plus the
 * aliases chosen in D7. An unknown name is `42704`.
 */
@Suppress("UnusedParameter") // #56 stub
fun columnTypeOf(typeName: String): ColumnType = TODO("#56: type name -> ColumnType (D7)")

/**
 * The JVM value [expr] stores as in [column] (`INT` -> [Int], ...), or null for SQL NULL. Only a literal or a negated
 * number literal; anything else is `0A000`. Out of range is `22003`, a wrong kind of value `42804`, and date / UUID /
 * bytes columns (no literal syntax) `0A000`. NOT NULL is left to `Table`.
 */
@Suppress("UnusedParameter") // #56 stub
fun coerceValue(expr: Expr, column: RowColumn): Any? = TODO("#56: literal -> the column's JVM value (D7)")
