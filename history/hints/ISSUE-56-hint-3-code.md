# #56 힌트 3단계 — 코드 조각

> 1·2단계로 안 풀릴 때만 연다. 전체 답이 아니라 핵심 조각이다. 설계 결정(D1 실행 방식, D6 에러 위치 등)은 문서의 **추천** 쪽으로 적었으니, 다르게 정했으면 모양을 바꾼다. 단계 번호는 [ISSUE-56-executor.md](ISSUE-56-executor.md)의 순서와 같다.

<details>
<summary>단계 1 — 문장 나누기, SQLSTATE</summary>

```kotlin
fun execute(sql: String): StatementResult = execute(SqlParser.parse(sql))

fun execute(statement: Statement): StatementResult = when (statement) {
    is Select -> select(statement)
    is Insert -> insert(statement)
    // ... every Statement subtype; no `else`, so a new statement type is a compile error here
}

fun sqlStateOf(error: Throwable): String = (error as? CodedException)?.code?.sqlState ?: INTERNAL_ERROR
```

</details>

<details>
<summary>단계 2~4 — Plan 실행 (D1의 C: 노드마다 List)</summary>

```kotlin
private fun run(table: Table, plan: Plan): List<Row> = when (plan) {
    is IndexScan -> table.selectByRange(plan.indexName, plan.lower, plan.upper, plan.orderBy)
    is FullScan -> table.fullScan(plan.orderBy)
    is Filter -> run(table, plan.child).filter { plan.predicate.test(it).isTrue }
    is Sort -> run(table, plan.child).sortedWith(rowComparator(table.rowSchema, plan.orderBy))
    is Limit -> run(table, plan.child).drop(plan.offset ?: 0).let { rows -> plan.limit?.let(rows::take) ?: rows }
}
```

NULL을 가장 작게 보는 비교 하나와, ORDER BY 전체를 잇는 부분:

```kotlin
/** NULL first; two non-NULL values by SQL comparison rules. */
private fun compareNullable(a: Any?, b: Any?): Int = when {
    a == null && b == null -> 0
    a == null -> -1
    b == null -> 1
    else -> compareSqlValues(a, b)
}

private fun rowComparator(schema: RowSchema, orderBy: List<ColumnOrder>): Comparator<Row> = orderBy
    .map { order ->
        val position = schema.columnIndex(order.name)
        val ascending = Comparator<Row> { x, y -> compareNullable(x.toList()[position], y.toList()[position]) }
        if (order.descending) ascending.reversed() else ascending
    }
    .reduce { first, next -> first.then(next) } // Planner only adds a Sort when orderBy isn't empty
```

투영:

```kotlin
val positions: List<Int> = select.columns.flatMap { item ->
    when (item) {
        AllColumns -> table.rowSchema.rowColumns.indices.toList()
        is ExprItem -> when (val expr = item.expr) {
            is ColumnRef -> listOf(table.rowSchema.columnIndex(expr.name)) // 42703 if unknown
            else -> throw unsupported("expressions in the select list")
        }
    }
}
val columns = positions.map { table.rowSchema.rowColumns[it].let { c -> ResultColumn(c.name, c.type, c.nullable) } }
val rows = run(table, plan).map { row -> row.toList().let { values -> positions.map(values::get) } }
```

</details>

<details>
<summary>단계 5 — 리터럴 → 컬럼 값</summary>

```kotlin
private fun literalOf(expr: Expr): Any? = when {
    expr is Literal -> expr.value
    expr is Unary && expr.op == UnaryOp.NEG && expr.operand is Literal ->
        when (val v = (expr.operand as Literal).value) {
            is Long -> -v
            is BigDecimal -> v.negate()
            else -> throw mismatch("cannot negate $v")
        }
    else -> throw unsupported("only literal values")
}

private fun toColumnValue(value: Any?, column: RowColumn): Any? = when {
    value == null -> null
    column.type in WHOLE_NUMBER_TYPES -> {
        val whole = value as? Long ?: throw mismatch(column, value)
        narrow(whole, column.type) ?: throw outOfRange(column, whole) // 22003
    }
    // FLOAT / DOUBLE, STRING, BOOLEAN ...
    else -> throw mismatch(column, value) // 42804
}

private fun narrow(whole: Long, type: ColumnType): Any? = when (type) {
    ColumnType.INT -> whole.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
    // BYTE, SHORT, LONG ...
    else -> null
}
```

INSERT 한 행을 테이블 순서로 펼치기:

```kotlin
val values = MutableList<Any?>(columns.size) { null } // local buffer for one new row
row.forEachIndexed { i, expr ->
    val position = targets[i]
    values[position] = toColumnValue(literalOf(expr), columns[position])
}
Row(table.rowSchema, values.toList())
```

</details>

<details>
<summary>단계 6 — planScan 결과 → updateWhere / deleteWhere 인자</summary>

```kotlin
private data class ScanArgs(
    val indexName: String,
    val lower: Bound<List<Any?>>,
    val upper: Bound<List<Any?>>,
    val filter: ((Row) -> Boolean)?,
)

private fun scanArgs(table: Table, plan: Plan): ScanArgs {
    val filter = (plan as? Filter)?.predicate?.let { p -> { row: Row -> p.test(row).isTrue } }
    return when (val scan = (plan as? Filter)?.child ?: plan) {
        is IndexScan -> ScanArgs(scan.indexName, scan.lower, scan.upper, filter)
        is FullScan -> {
            val all = Bound<List<Any?>>(null, isInclusive = true)
            ScanArgs(table.indexes.first { it.isPrimary }.indexName, all, all, filter)
        }
        else -> error("planScan only returns Filter?(IndexScan | FullScan), got $scan")
    }
}
```

UPDATE의 assign (SET은 미리 한 번 계산해 둔 `sets: List<Pair<Int, Any?>>`):

```kotlin
val affected = table.updateWhere(args.indexName, args.lower, args.upper, args.filter) { old ->
    val values = old.toList().toMutableList() // a copy; `old` itself is left alone
    sets.forEach { (position, value) -> values[position] = value }
    Row(table.rowSchema, values.toList())
}
```

</details>

<details>
<summary>단계 7 — CREATE TABLE의 RowSchema</summary>

```kotlin
val defs = statement.items.filterIsInstance<ColumnDef>()
val pkNames: List<String> = primaryKeyColumns(statement) // D9: exactly one of column-level / table-level, else 42P16

val schema = RowSchema(
    defs.map { def ->
        val pkOrder = pkNames.indexOf(def.name).takeIf { it >= 0 }
        RowColumn(
            name = def.name,
            type = columnTypeOf(def.typeName), // 42704 if unknown
            nullable = !def.notNull && pkOrder == null, // PRIMARY KEY implies NOT NULL
            primaryKeyOrder = pkOrder,
        )
    },
)
val constraintName = statement.items.filterIsInstance<PrimaryKeyConstraint>().firstOrNull()?.name
db.createTable(statement.name, constraintName, schema)
```

</details>
