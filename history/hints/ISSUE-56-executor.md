# #56 힌트 — Executor와 Result 모델

규칙 표와 설계 결정은 [docs/sql/executor.md](../../docs/sql/executor.md)에 있다.
막힐 때만 한 단계씩 연다. 1단계는 방향, 2단계는 의사코드다. 3단계(코드 조각)는 [따로 둔 파일](ISSUE-56-hint-3-code.md)에 있다.

목표 테스트(지금 64개 모두 실패):

```sh
./gradlew test --tests 'sql.executor.*'
```

## 순서 제안

한 번에 다 짜지 말고 아래 순서로, 단계마다 해당 테스트가 초록이 되는 것을 보고 넘어간다. SELECT 테스트는 표를 `DataBase` API로 직접 채우므로 INSERT 없이도 돈다.

| 단계 | 할 일 | 초록이 될 테스트 |
|---|---|---|
| 0 | 설계 결정 D1(실행 방식), D3(Result), D6(SQLSTATE 위치) 정하기 | — |
| 1 | `execute(sql)` = 파싱 + 문장 종류로 나누기, `sqlStateOf` | 에러: 문법 오류 2개 |
| 2 | SELECT: `FullScan` + `Filter` + 투영 | SELECT: `SELECT *` 2개, `active = TRUE`, NULL·UNKNOWN 중 `age > 20`을 뺀 5개, 반복 읽기 / 에러: `id = 'x'`(42804), 음수 LIMIT/OFFSET, "none of them changed it" |
| 3 | SELECT: `IndexScan` | SELECT: 투영(`WHERE id = 1`), 인덱스 경로 4개, 빈 결과, `age > 20` |
| 4 | SELECT: `Sort`, `Limit` | `ExecutorSelectTest` 전부(27) |
| 5 | INSERT (값 변환 포함) | 에러: 22003, 값 개수 42601 |
| 6 | UPDATE / DELETE | 에러: 42703, 값 타입 42804, 23502, 23505, 0A000 |
| 7 | DDL (CREATE/DROP TABLE·INDEX, ALTER) | `ExecutorRoundTripTest` 전부(21), 에러: 42P01(`DROP TABLE nope` 포함), 42P07, 42710, 42704 |
| 8 | 남은 에러 매핑 정리, KDoc, 설계 문서를 "결정"으로 고치기 | 전부(64) |

여러 문장을 한 테스트에 묶은 에러 테스트(42P01, 42703 등)는 그 안의 마지막 문장 종류가 될 때 초록이 된다. 예: 42P01은 `DROP TABLE nope`까지 있어서 단계 7.

하나만 돌리기: `./gradlew test --tests 'sql.executor.ExecutorSelectTest'`

---

## 단계 1 — 진입점과 SQLSTATE

### 1단계 — 방향

<details>
<summary>열기</summary>

- `execute(sql)`은 한 줄이다. 파서 진입점이 이미 있다(`sql/SqlParser.kt`).
- `execute(statement)`는 `Statement`가 sealed라서 `when (statement) { is Select -> ...; is Insert -> ... }`로 나누면 컴파일러가 빠진 종류를 알려 준다(`else`를 쓰지 않는다). Python의 `match statement: case Select(): ...`와 같다.
- 아직 안 만든 갈래는 `TODO("#56: insert")`처럼 남겨 두면 된다.
- `sqlStateOf`: 모든 엔진 예외가 `CodedException`이고, 그 `code`가 `sqlState`를 들고 있다(`util/ErrorCode.kt`). 새로 만들 것이 거의 없다. 그 밖의 예외를 무엇으로 볼지만 정한다.

</details>

### 2단계 — 의사코드

<details>
<summary>열기</summary>

```text
execute(sql):
    return execute(SqlParser.parse(sql))      # 문법 오류는 여기서 SqlSyntaxException(42601)으로 나간다

execute(statement):
    when statement:
        Select      -> select(statement)
        Insert      -> insert(statement)
        Update      -> update(statement)
        Delete      -> delete(statement)
        CreateTable -> ... (DDL 들)

sqlStateOf(error):
    if error 가 CodedException: return error.code.sqlState
    else: return "XX000"
```

</details>

---

## 단계 2 — SELECT: FullScan + Filter + 투영

### 1단계 — 방향

<details>
<summary>열기</summary>

- SELECT 하나의 순서는 설계 문서 3.2절 다섯 줄이 전부다. 1~3(테이블 읽기, 바인딩, 계획)은 이미 있는 함수를 부르기만 한다. 테스트 픽스처의 `planOf`가 바로 그 세 줄이다.
- Plan 실행의 본보기가 테스트 코드에 이미 있다: `src/test/kotlin/sql/planner/PlanExecutionTest.kt`의 `execute(table, plan)`. 여기서 출발해도 된다. 이 단계에서는 `FullScan`과 `Filter`만 채우고 나머지는 `TODO`.
- Filter는 `predicate.test(row)`가 `TriBool`을 돌려준다. `Boolean`이 아니다. 무엇을 남기는지는 `TriBool.isTrue`의 KDoc에 있다.
- 투영(D4): `Plan`은 `Row`(테이블 전체 컬럼)를 돌려준다. select list가 `AllColumns`면 전부, `ExprItem(ColumnRef(name))`이면 그 컬럼 하나. 컬럼 위치는 `RowSchema.columnIndex(name)`이 주고, 없는 이름이면 그 함수가 이미 `42703`을 던진다.
- `ResultColumn`의 type과 nullable은 `table.rowSchema.rowColumns[i]`(`RowColumn`)에 있다.
- 결과가 비어도 `columns`는 채운다 — 행이 아니라 select list와 스키마에서 만들기 때문에 자연히 그렇게 된다.

</details>

### 2단계 — 의사코드

<details>
<summary>열기</summary>

```text
select(s):
    table  = db.loadTable(s.table)                      # 없으면 42P01
    where  = s.where 가 있으면 bind(s.where, table.rowSchema)
    plan   = Planner(table.rowSchema, table.indexes).plan(s, where)
    rows   = run(table, plan)                           # List<Row>
    picks  = 출력할 컬럼 위치 목록                         # * -> 0..n-1, ColumnRef -> columnIndex(name)
    columns = picks 마다 ResultColumn(이름, 타입, nullable)
    return ResultSet(columns, rows 마다 picks 위치의 값만 골라 낸 리스트)

run(table, plan):
    when plan:
        FullScan -> table.fullScan(plan.orderBy)
        Filter   -> run(table, plan.child) 중 plan.predicate.test(row) 가 TRUE 인 것만
        그 밖    -> TODO
```

</details>

---

## 단계 3 — IndexScan

### 1단계 — 방향

<details>
<summary>열기</summary>

- `IndexScan`의 네 필드가 `Table.selectByRange`의 앞 네 인자와 이름까지 맞춰져 있다. 플래너가 bound를 이미 인덱스 byte 순서로, 고정 컬럼은 양쪽에 복사해서 만들어 두었으니 그대로 넘기면 된다. 직접 고치지 않는다.
- "인덱스로 `age < 28`을 찾았는데 NULL 행이 섞여 나온다"면 정상이다. 그 조건은 Filter에도 남아 있다(`IndexMatch.consumed` KDoc). Filter를 건너뛰지 말 것.

</details>

### 2단계 — 의사코드

<details>
<summary>열기</summary>

```text
run(table, plan):
    when plan:
        IndexScan -> table.selectByRange(plan.indexName, plan.lower, plan.upper, plan.orderBy)
        ...
```

</details>

---

## 단계 4 — Sort와 Limit

### 1단계 — 방향

<details>
<summary>열기</summary>

- Sort: 자식 결과를 다 모아서 정렬. 비교는 컬럼별로, ORDER BY 순서대로, 앞 컬럼이 같을 때만 다음 컬럼을 본다. Kotlin의 `Comparator`는 `then`으로 이어 붙일 수 있다(Python `sorted(key=lambda r: (r.a, r.b))`와 비슷하지만 방향을 컬럼마다 다르게 줄 수 있다).
- NULL 위치가 핵심이다. `Plan.Sort` KDoc: ASC에서 맨 앞, DESC에서 맨 뒤. 즉 "NULL은 가장 작은 값"으로 보고 ASC로 정렬한 뒤, DESC 컬럼은 그 비교를 뒤집으면 된다. Kotlin의 `compareValues(a, b)`가 null을 가장 작게 본다.
- 값끼리 비교는 `compareSqlValues`(`sql/expr/TypeRules.kt`)가 이미 있다. null이 아닌 값만 받는다는 점에 주의.
- 정렬은 안정 정렬(`sortedWith`)을 쓴다.
- Limit: `offset`만큼 버리고 `limit`만큼 가진다. 둘 다 null일 수 있다(null = 자르지 않음).
- 선택(D2): `Limit` 바로 아래가 Sort가 아니면 `selectByRange`의 `limit`/`offset`/`filter` 인자로 내려 보낼 수 있다. 결과는 같으니 테스트로는 구분되지 않는다. 먼저 단순하게 만들고, 하고 싶으면 나중에.

</details>

### 2단계 — 의사코드

<details>
<summary>열기</summary>

```text
comparator(orderBy):
    컬럼 하나의 비교 = (x, y) -> x[col], y[col] 를 비교 (null 은 가장 작게, 둘 다 null 이면 같음,
                                                   둘 다 값이면 compareSqlValues)
    descending 이면 그 비교를 뒤집는다
    컬럼들의 비교를 순서대로 then 으로 잇는다

run(table, plan):
    Sort  -> run(child).sortedWith(comparator(plan.orderBy))
    Limit -> run(child) 에서 offset ?: 0 개 버리고, limit 이 있으면 limit 개만
```

</details>

---

## 단계 5 — INSERT

### 1단계 — 방향

<details>
<summary>열기</summary>

- 할 일은 "VALUES의 각 행을 테이블 컬럼 순서의 `List<Any?>`로 만들기"다. 그다음은 `table.insertRow(Row(table.rowSchema, values))` 한 줄.
- 컬럼 목록이 있으면(`Insert.columns != null`) 그 순서로 값을 놓고, 빠진 컬럼은 null. 없으면 VALUES가 테이블 순서 그대로. 둘 다 개수가 맞는지 먼저 본다.
- 값은 `Expr`이다. `Literal(value)`면 그 값, `Unary(NEG, Literal(숫자))`면 음수(파서는 `-1`을 이렇게 만든다). 그 밖은 지원 안 함(D7).
- 파서의 숫자는 `Long`/`BigDecimal`뿐이다. `INT` 컬럼에는 `Int`가 들어가야 한다. 바꾸는 규칙과 에러는 설계 문서 D7. 인덱스용 `coerceLiteral`(BoundFactory.kt)이 비슷한 일을 하지만 "못 바꾸면 null"이라, 여기선 null 대신 어떤 에러(42804 / 22003)인지 구분해서 던져야 한다.
- NOT NULL과 중복 키는 `insertRow`가 이미 검사한다. 다시 짜지 않는다.
- D8(원자성)을 정했다면: 모든 행을 먼저 변환·검사하고, 그다음에 넣는다.
- 결과는 넣은 행 수.

</details>

### 2단계 — 의사코드

<details>
<summary>열기</summary>

```text
insert(s):
    table   = db.loadTable(s.table)
    columns = table.rowSchema.rowColumns
    targets = s.columns 가 있으면 각 이름의 columnIndex (같은 이름 두 번이면 42701)
              없으면 0..columns.size-1
    prepared = s.rows 마다:
        if row.size != targets.size: 42601
        values = columns.size 칸짜리 null 리스트
        for (i, expr) in row:
            pos = targets[i]
            values[pos] = toColumnValue(literalOf(expr), columns[pos].type)   # D7
        values
    prepared 마다 table.insertRow(Row(table.rowSchema, it))
    return UpdateResult(prepared.size)

literalOf(expr):
    Literal            -> expr.value
    Unary(NEG, Literal(Long))       -> -value
    Unary(NEG, Literal(BigDecimal)) -> value.negate()
    그 밖               -> 0A000

toColumnValue(v, type):
    v == null                        -> null
    type 이 정수 계열 이고 v 가 Long  -> 범위 안이면 그 타입으로, 밖이면 22003
    type 이 FLOAT/DOUBLE 이고 v 가 숫자 -> toFloat / toDouble
    type == STRING 이고 v 가 String  -> v
    type == BOOLEAN 이고 v 가 Boolean -> v
    그 밖                             -> 42804
```

</details>

---

## 단계 6 — UPDATE / DELETE

### 1단계 — 방향

<details>
<summary>열기</summary>

- 둘 다 "어느 행인가"는 SELECT와 같은 방법으로 찾는다: WHERE를 바인딩하고 `Planner.planScan(where, emptyList())`. 결과 모양은 `Filter?(IndexScan | FullScan)`뿐이다(ORDER BY가 없으니 Sort가 안 붙는다).
- 그 Plan을 직접 돌리지 말고 `Table.updateWhere` / `deleteWhere`에 인자로 풀어 넘긴다. 두 함수가 "먼저 다 모으고 나서 고친다"(KDoc "Two phases")를 이미 해 준다. 스캔 도중에 지우면 안 되는 이유도 그 KDoc에 있다.
- `FullScan`일 때 넘길 인덱스는 primary index(`table.indexes.first { it.isPrimary }`), bound는 양쪽 `Bound(null, true)`. `Table.fullScan`이 내부에서 하는 것과 같다.
- UPDATE의 `assign`은 "옛 행 → 새 행" 함수다. SET의 각 컬럼 위치에 단계 5의 값 변환을 거친 값을 넣은 새 리스트로 `Row`를 만든다. 옛 행의 리스트를 고치지 말고 복사본을 만든다.
- SET 컬럼 위치·값 변환은 `updateWhere`를 부르기 **전에** 한 번만 계산해 둔다(행마다 하지 않는다). 그러면 없는 컬럼(42703)과 타입 오류(42804)가 행이 0개여도 난다.
- PK 변경(0A000), NOT NULL(23502), UNIQUE(23505)은 `updateWhere`가 쓰기 전에 검사한다.
- 결과는 두 함수가 돌려준 수 그대로.

</details>

### 2단계 — 의사코드

<details>
<summary>열기</summary>

```text
scanArgs(table, plan):            # Filter?(IndexScan | FullScan) -> (index, lower, upper, filter)
    filter = plan 이 Filter 면 { row -> plan.predicate.test(row).isTrue }, 아니면 null
    scan   = plan 이 Filter 면 plan.child, 아니면 plan
    when scan:
        IndexScan -> (scan.indexName, scan.lower, scan.upper, filter)
        FullScan  -> (primary index 이름, Bound(null, true), Bound(null, true), filter)

update(s):
    table = db.loadTable(s.table)
    sets  = s.assignments 마다 (columnIndex(column), toColumnValue(literalOf(value), 그 컬럼 type))
    plan  = Planner(...).planScan(where 바인딩, emptyList())
    (index, lower, upper, filter) = scanArgs(table, plan)
    n = table.updateWhere(index, lower, upper, filter) { old ->
            values = old.toList() 의 복사본, sets 의 위치마다 새 값
            Row(table.rowSchema, values)
        }
    return UpdateResult(n)

delete(s): 같은 방법으로 scanArgs 를 얻어 table.deleteWhere(...)
```

</details>

---

## 단계 7 — DDL

### 1단계 — 방향

<details>
<summary>열기</summary>

- 각 문장이 `DataBase`의 함수 하나에 대응한다(설계 문서 3.3절 표). 실행기의 일은 AST를 그 함수의 인자 모양으로 바꾸는 것뿐이다.
- CREATE TABLE이 제일 크다. 할 일 세 가지:
  1. 타입 이름 → `ColumnType` (D7). 모르는 이름은 42704.
  2. PK 찾기: 컬럼에 붙은 `PRIMARY KEY`(`ColumnDef.primaryKey`) 또는 테이블 항목 `PrimaryKeyConstraint(columns, name)`. 규칙은 D9.
  3. `RowColumn(name, type, nullable, primaryKeyOrder)` 만들기. **PK 컬럼은 `nullable = false`**(안 그러면 `DataBase`가 23502). `primaryKeyOrder`는 PK 안에서의 순서(0, 1, ...), PK가 아니면 null.
- D9의 검사(PK 없음/여러 개)는 `db.createTable`을 부르기 **전에**. `createTable`은 검사보다 카탈로그 등록을 먼저 해서, 실패하면 찌꺼기가 남을 수 있다(설계 문서 6절 1번).
- CREATE INDEX: `IndexColumn`에 타입이 필요하다. 테이블 스키마에서 찾는다. `createIndex`는 secondary index를 만들 때 primary index 이름을 요구한다.
- `addColumn`의 `type`은 문자열이고 `ColumnType.valueOf`로 다시 읽힌다 → `ColumnType.X.name`.

</details>

### 2단계 — 의사코드

<details>
<summary>열기</summary>

```text
createTable(s):
    defs       = s.items 중 ColumnDef 들
    constraint = s.items 중 PrimaryKeyConstraint 들
    pkNames    = 규칙 D9 (컬럼 PK 1개 xor 테이블 PK 1개, 아니면 42P16)
    pkNames 중 defs 에 없는 이름 -> 42703
    columns = defs 마다:
        type     = columnTypeOf(def.typeName)                        # 42704
        pkOrder  = pkNames.indexOf(def.name) 가 0 이상이면 그 값, 아니면 null
        RowColumn(def.name, type, nullable = !def.notNull && pkOrder == null, primaryKeyOrder = pkOrder)
    db.createTable(s.name, constraint?.name, RowSchema(columns))
    return UpdateResult(0)

createIndex(s):
    table  = db.loadTable(s.table)
    keys   = s.columns 마다 IndexColumn(c.column, table.rowSchema 에서 찾은 type, c.descending)
    db.createIndex(s.name, primary index 이름, s.table, isPrimary = false, s.unique, IndexKeySchema(keys))

dropTable / dropIndex / dropColumn -> db 의 같은 이름 함수
addColumn(s) -> db.addColumn(s.table, def.name, columnTypeOf(def.typeName).name, nullable = !def.notNull, null)
```

</details>

---

## 단계 8 — 정리

<details>
<summary>열기</summary>

- 실행기에서 새로 던지는 실패(값 개수 불일치, 모르는 타입, PK 규칙, 지원 안 하는 식)를 `DatabaseException(ErrorCode.X, SQLErrorDetail(...))`로 던지고 있는지 본다. 그러면 `sqlStateOf`를 고칠 일이 없다. 새 `ErrorCode`가 필요하면 `ErrorCode.kt`의 SQLSTATE 클래스 설명과 맞춘다.
- `Executor.kt`의 `@Suppress("Unused...")` 스텁 표시와 "Stub" KDoc을 지운다. `StatementResult.kt`의 "Draft"도 정한 대로 고친다.
- 설계 문서의 D1~D9를 "추천"에서 "결정"으로 바꾸고, 바꾼 이유를 한 줄씩.
- `ExecutorErrorTest`의 "(recommended)" 테스트는 추천과 다르게 정했다면 그 값으로 고친다.
- `./gradlew check`(ktlint, detekt 포함).

</details>
