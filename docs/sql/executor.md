## Executor와 Result 모델 (#56)

> SQL 문자열 하나를 받아 파서 → 바인더 → 플래너를 거친 뒤, Plan을 실행하거나 DDL/DML을 `DataBase`/`Table` 호출로 이어서 결과를 돌려주는 마지막 단계의 설계 문서다. GitHub 이슈 #56.
>
> **상태: 준비만 됨.** 타입과 진입점은 `TODO("#56: ...")` 스텁이고, 테스트 64개는 지금 모두 실패한다. 아래 "설계 결정"은 정하지 않았고 추천만 적었다. 정하고 나면 이 문서의 해당 절을 "결정"으로 고친다.
>
> 힌트: [history/hints/ISSUE-56-executor.md](../../history/hints/ISSUE-56-executor.md)

---

### 1. 전체 흐름

```
SQL 문자열
  │ SqlParser.parse            ─ Lexer → Parser
  ▼
Statement (sealed: Select | Insert | Update | Delete | CreateTable | CreateIndex | DropTable | DropIndex | AddColumn | DropColumn)
  │ DataBase.loadTable(이름)   ─ 테이블의 RowSchema, 인덱스 목록(Table.indexes)
  │ bind(where, rowSchema)     ─ 컬럼 이름 → 위치, 타입 검사
  ▼
Predicate
  │ Planner(rowSchema, indexes).plan(select, where)   ─ SELECT
  │ Planner(...).planScan(where, emptyList())         ─ UPDATE / DELETE 의 대상 찾기
  ▼
Plan (Limit? ( Sort? ( Filter? ( IndexScan | FullScan ))))
  │ Executor  ← #56 (여기부터 비어 있음)
  ▼
StatementResult (ResultSet | UpdateResult)
```

| 단계 | 입력 → 출력 | 파일 | 지금 |
|---|---|---|---|
| 렉서 | `String` → `List<Token>` | `sql/lexer/Lexer.kt` | 있음. 따옴표 없는 이름은 소문자로 접는다(`text.lowercase()`), `"..."`는 그대로 |
| 파서 | `List<Token>` → `Statement` | `sql/parser/Parser.kt`, `SelectParser.kt`, `DmlParsers.kt`, `DdlParsers.kt`, 진입점 `sql/SqlParser.kt` | 있음 |
| 바인더 | `Expr` + `RowSchema` → `Predicate` | `sql/expr/Binder.kt` (`bind`) | WHERE 조건만. 값 식(SET 오른쪽, INSERT VALUES, select list)을 묶는 공개 함수는 없다(`Binder.value`는 private) |
| 플래너 | `Select` + `Predicate?` → `Plan` | `sql/planner/Planner.kt` (`plan`, `planScan`), `IndexMatcher.kt`, `BoundFactory.kt`, `Conjuncts.kt` | SELECT 전체, UPDATE/DELETE는 `planScan`으로 대상 범위만. Project 노드는 없다 |
| 실행기 | `Statement` / `Plan` → `StatementResult` | `sql/executor/Executor.kt` (스텁) | **없음** |
| 결과 | — | `sql/executor/StatementResult.kt` (초안) | 타입만 |
| SQLSTATE | `Throwable` → `String` | `sql/executor/SqlStates.kt` (`sqlStateOf`, 스텁) | **없음** |

#### 지금 파서가 받는 문장

| 문장 | AST | 비고 |
|---|---|---|
| `SELECT * \| expr, ... FROM t [WHERE] [ORDER BY c [ASC\|DESC], ...] [LIMIT n] [OFFSET n]` | `Select` | 테이블 하나. JOIN, GROUP BY, 별칭 없음. ORDER BY는 컬럼 이름만(`OrderItem.column`). LIMIT/OFFSET은 음수도 파싱된다(`expectSignedInteger`) |
| `INSERT INTO t [(c, ...)] VALUES (...), (...)` | `Insert` | 여러 행. 값은 `Expr`(보통 `Literal`, 음수는 `Unary(NEG, Literal)`) |
| `UPDATE t SET c = expr, ... [WHERE]` | `Update` | `Assignment(column, Expr)` |
| `DELETE FROM t [WHERE]` | `Delete` | |
| `CREATE TABLE t (c type [NOT NULL] [PRIMARY KEY], ..., [CONSTRAINT n] PRIMARY KEY (a, b))` | `CreateTable` | `ColumnDef.typeName`은 검사 안 된 문자열(소문자). 타입 이름 → `ColumnType` 변환은 어디에도 없다 |
| `CREATE [UNIQUE] INDEX n ON t (c [DESC], ...)` | `CreateIndex` | |
| `DROP TABLE t`, `DROP INDEX n` | `DropTable`, `DropIndex` | |
| `ALTER TABLE t ADD [COLUMN] c type ...`, `ALTER TABLE t DROP [COLUMN] c` | `AddColumn`, `DropColumn` | |

#### 비어 있는 곳 (#56이 채울 것)

1. Plan을 실제 행으로 바꾸는 실행. 테스트 코드 안에 최소 실행기가 이미 있다: `src/test/kotlin/sql/planner/PlanExecutionTest.kt`의 `execute(table, plan)` (KDoc: "just enough to run a Plan the way the real one (#56) will").
2. select list → 출력 컬럼(Project). Plan에 노드가 없고, `Planner.plan` KDoc이 "projection is the executor's job"이라고 적어 두었다.
3. 타입 이름 → `ColumnType`, 리터럴(`Long`/`BigDecimal`/`String`/`Boolean`) → 컬럼의 JVM 타입(`Int`, `Short`, ...) 변환. 인덱스 경계용 `coerceLiteral`(BoundFactory.kt)은 있지만 "못 바꾸면 null"이라 INSERT 값 검사에는 그대로 못 쓴다(에러를 내야 한다).
4. 문장 → `DataBase`/`Table` 호출 연결과 결과 모델.
5. 예외 → SQLSTATE.

---

### 2. 설계 결정 (오너가 정할 것)

각 결정은 "선택지 / 장단점 / 추천"이다. **추천은 결정이 아니다.** 테스트는 어느 쪽을 골라도 성립하게 `Executor.execute`와 `StatementResult`만 본다. 실패 보고 방식(D6)만 테스트가 가정하는데, 그 가정은 `ExecutorFixture.failingState` 한 곳에 모아 두었다.

#### D1. Plan 실행 방식

근거부터: **`Table.selectByRange`는 이미 `List<Row>`를 한 번에 돌려준다.** KDoc: "returns every matching row eagerly as a [List] (never a lazy [index.btree.Cursor])". 이유는 잠금이다. 스캔 전체가 `readLock.withLock { ... }` 안에서 돌고, `Cursor`는 `cursor.use { }`로 그 안에서 닫힌다. 그래서 실행기가 받는 것은 이미 잠금이 풀린, 메모리에 다 올라온 목록이다. 대신 `filter`, `limit`, `offset` 인자가 있어서 그 셋은 잠금 안의 한 번의 순회에서 처리된다(`limit`에 닿으면 cursor를 더 당기지 않는다).

| 선택지 | 장점 | 단점 |
|---|---|---|
| **A. Volcano** (`interface Operator { open(); next(): Row?; close() }`, 노드마다 클래스) | 교과서 모양. 나중에 스트리밍 스캔이 생기면 그대로 이어진다 | 맨 아래 스캔이 이미 List라 지금은 이득이 없다. 클래스 5개 + 상태 관리. `close` 누락 같은 버그 자리만 생긴다 |
| **B. Kotlin `Sequence`** (`fun run(plan): Sequence<Row>`) | 코드가 짧고 `filter`/`drop`/`take`가 게으르다. Python 제너레이터와 같은 감각. A보다 훨씬 작다 | 맨 아래가 List라 게으름은 메모리 위에서만 의미가 있다. Sequence를 잠금 밖으로 넘기면 "어디서 실제로 도는지"가 흐려진다(지금은 문제없음: List를 감쌀 뿐) |
| **C. 노드마다 다 모으기** (`fun run(plan): List<Row>`, 재귀 `when`) | 가장 단순. `PlanExecutionTest`의 최소 실행기가 이 모양이다. 디버깅 쉽다 | 노드마다 리스트 하나씩 더 만든다. `Limit`가 위에서 잘라도 아래는 이미 다 읽었다 |

**추천: C + 밀어 넣기(pushdown).** 스캔이 이미 eager라 A·B의 장점이 지금은 거의 없다. 대신 `Limit`/`Filter`가 스캔 바로 위에 있을 때(사이에 `Sort`가 없을 때) `selectByRange(..., filter, limit, offset)` 인자로 내려 보내면, 잠금 안에서 일찍 멈추는 진짜 이득을 얻는다. 나중에 스트리밍 스캔이 생기면 `List` → `Sequence`로 바꾸는 건 작은 일이다.

#### D2. Sort와 Limit

- **Sort는 어느 방식이든 다 모아야 한다.** 마지막 행을 보기 전에는 첫 행을 정할 수 없다. 그래서 `Limit(Sort(...))`는 일찍 멈출 수 없다. (Top-N 힙으로 `LIMIT k`개만 들고 정렬하는 최적화는 가능하지만 #56 범위 밖으로 추천)
- **Limit가 일찍 멈출 수 있는 경우**: 플래너 모양이 `Limit(Filter?(IndexScan|FullScan))`, 즉 사이에 Sort가 없을 때. 인덱스가 ORDER BY를 이미 만족하면 플래너가 Sort를 안 붙이므로(`Planner.planScan` 3단계) `ORDER BY id LIMIT 10`도 여기에 들어간다. 이때 `selectByRange(limit = , offset = , filter = )`로 넘기면 된다. 순서는 `selectByRange` KDoc대로 "bound check → filter → offset → limit"이라 SQL 의미(WHERE 다음 OFFSET/LIMIT)와 같다.
- 밀어 넣지 않고 위에서 `drop`/`take`해도 결과는 같다. 테스트는 결과만 본다.

#### D3. Result 모델

초안(`StatementResult.kt`):

```kotlin
sealed interface StatementResult
data class ResultColumn(val name: String, val type: ColumnType, val nullable: Boolean)
data class ResultSet(val columns: List<ResultColumn>, val rows: List<List<Any?>>) : StatementResult
data class UpdateResult(val affectedRows: Int) : StatementResult
```

| 정할 것 | 선택지 | 추천 |
|---|---|---|
| 이름 | `Result` / `StatementResult` / `QueryResult` | `StatementResult`. `kotlin.Result`가 모든 파일에 기본 import돼 있어서 `Result`로 지으면 쓸 때마다 헷갈린다 |
| 계층 | sealed interface 하나 / 따로 노는 두 클래스 | sealed. `when (result)`가 빠짐없는지 컴파일러가 확인해 준다(Python의 `match` + 타입 검사기) |
| 컬럼 메타 | 이름만 / 이름+타입 / +nullable / +원래 테이블 이름 | 이름+타입+nullable. #67 프로토콜이 행 설명(Postgres `RowDescription`)을 보낼 때 필요한 최소. 테이블 이름은 JOIN이 없어 지금은 필요 없음 |
| rows 타입 | `List<List<Any?>>` / `List<Row>` / `Sequence` | `List<List<Any?>>`. `Row`는 테이블 `RowSchema`에 묶여 있어서 `SELECT name, id`처럼 투영된 행을 담으려면 가짜 스키마를 만들어야 한다. 값은 컬럼 타입의 JVM 값(`INT` → `Int`)이고 null은 SQL NULL |
| DDL 결과 | `UpdateResult(0)` / 별도 `CommandResult(tag)` | 지금은 `UpdateResult(0)`(JDBC `executeUpdate` 관례). #67에서 Postgres처럼 `CommandComplete("CREATE TABLE")` 태그가 필요해지면 그때 나눈다. 테스트는 DDL 결과를 검사하지 않는다 |

#### D4. Projection(select list)을 어디서

- `Plan`에는 Project 노드가 없다. 이슈 본문 체크리스트에는 "Plan 실행기 (Scan/Filter/**Project**/Sort/Limit)"라고 적혀 있다.
- 선택지: (a) 실행기가 Plan을 돌린 뒤 select list대로 값을 골라낸다. (b) 플래너에 `Project(child, columns)` 노드를 추가한다.
- Sort는 select list에 없는 컬럼으로도 정렬할 수 있어야 하므로(`SELECT id ... ORDER BY age`) 어느 쪽이든 Project는 **Sort 위**(그리고 Limit 위든 아래든 상관없음)에 와야 한다.
- select list 항목: `AllColumns`(`*`) → 테이블 컬럼 순서 전부, `ExprItem(ColumnRef)` → 그 컬럼. 그 밖의 식(`SELECT 1`, `SELECT a + 1`)은 값 식 바인딩이 없어서 지금은 못 한다.
- **추천: (a) 실행기에서, `*`와 컬럼 참조만.** 다른 식은 `0A000`(FEATURE_NOT_SUPPORTED). 이름이 없는 컬럼은 `RowSchema.columnIndex`가 이미 `42703`을 던진다. 플래너를 건드리지 않아 #56 범위가 작다.

#### D5. Cursor·잠금 수명

- 지금: `DataBase`가 `ReentrantReadWriteLock` 하나를 갖고, DDL은 write lock, `Table`의 모든 연산은 read lock을 **호출 하나 동안만** 잡는다. `Cursor`는 `selectByRange` 안에서 열리고 닫힌다. 그래서 실행기가 결과를 다 읽기 전까지 잠금을 쥐는 일은 지금 구조로는 생기지 않는다.
- 대신 **문장 하나가 Table 호출 여러 번에 걸친다.** `loadTable` → `bind`(컬럼 위치를 박아 넣음) → `plan`(인덱스 이름을 박아 넣음) → `selectByRange`. 그 사이에 다른 스레드의 DDL이 끼면:
  - `DROP INDEX`: 계획한 `IndexScan`의 인덱스가 없어짐 → `Table.resolveIndex`가 `42704`(UNDEFINED_INDEX).
  - `ALTER TABLE DROP COLUMN`: `Table`은 버전을 보고 새 스냅샷을 다시 읽지만(#90), 바인딩된 `ColumnExpr(index)`는 옛 위치를 가리킨다 → **다른 컬럼으로 필터링될 수 있다.**
- 선택지: (a) 지금은 받아들이고 문서에 적는다(단일 스레드 사용). (b) 문장 전체를 DB read lock 안에서 돌린다(`ReentrantReadWriteLock`의 read lock은 재진입되므로 안쪽 `Table` 호출과 충돌하지 않는다). `DataBase`에 `fun <T> readStatement(block: () -> T): T` 같은 입구가 필요하다. (c) 스캔 직전에 스키마 버전을 다시 보고 바뀌었으면 재계획.
- **#67 TCP 서버로 넘어갈 때**: 결과를 클라이언트에 흘려보내는(streaming) 동안 잠금을 쥐면, 느린 클라이언트 하나가 그동안 모든 DDL을 막는다. 그래서 "잠금 안에서 다 모으고 → 잠금 풀고 → 보낸다"가 안전하다. D1의 C(List)는 이 점에서 자연스럽다.
- **추천: #56은 (a), 문서에 한계로 적기.** (b)는 동시 실행이 실제로 생기는 #67에서. 단, (b)를 고르더라도 결과는 잠금 안에서 List로 다 모은 뒤 반환한다.

#### D6. 예외 → SQLSTATE를 어디서

지금 상태(확인함): **모든 엔진 예외가 이미 SQLSTATE를 들고 있다.** `exception/CodedException.kt`의 `CodedException { val code: ErrorCode; val detail: ErrorDetail }`를 `TableException`, `DatabaseException`, `CatalogException`, `IndexException`, `StorageEngineException`, `SqlSyntaxException` 여섯이 모두 구현하고, `util/ErrorCode.kt`의 각 상수가 `ErrorCode(val sqlState: String)`이다. 메시지도 `[SQLSTATE/CODE_NAME] ...` 모양이다(`ErrorDetail.toMessage`). 이슈 본문의 "SqlState 활용"은 별도 `SqlState` 타입이 아니라 이 `ErrorCode.sqlState`를 말하는 것으로 읽었다.

| 선택지 | 장점 | 단점 |
|---|---|---|
| **a. 경계 함수 하나** `sqlStateOf(e)`: `CodedException`이면 `code.sqlState`, 아니면 `XX000` | 한 곳, 한 줄. 각 계층이 이미 정한 값을 그대로 씀 | 실행기에서 생기는 새 실패(값 개수 불일치 등)는 실행기가 `CodedException`으로 던져야 한다 |
| b. 실행기가 모든 예외를 `SqlException(sqlState, message, cause)` 하나로 감싸 던짐 | 바깥(#67)이 예외 타입 하나만 알면 됨 | 감싸는 코드가 한 겹 더. 원래 예외는 `cause`로 |
| c. 던지지 않고 `StatementResult`에 `ErrorResult(sqlState, message)` 추가 | 프로토콜 응답과 모양이 같음 | 성공 경로 코드가 매번 결과를 검사해야 함. Kotlin에선 예외가 더 자연스럽다 |

**정함: a** (`SqlStates.kt`의 `sqlStateOf`). #67에서 프로토콜 `ErrorResponse`를 만들 때 b나 c로 바꿔도 테스트는 `ExecutorFixture.failingState` 한 줄만 고치면 된다. `CodedException`이 아닌 것(버그로 새어 나온 `ClassCastException`, `IllegalArgumentException` 등)은 `ErrorCode.UNEXPECTED.sqlState`(`XX000`, internal_error)로. `UNEXPECTED`는 이때 공용 코드로 옮겼다(`ErrorCode.kt` 맨 위 common 구역).

#### D7. 타입 이름과 값 변환

- `ColumnDef.typeName`은 소문자 문자열(`"int"`). 선택지: (a) `ColumnType` 이름만(`int`, `long`, `string`, `boolean`, `byte`, `short`, `float`, `double`, `local_date`, ...). (b) (a) + SQL 별칭(`integer`, `bigint`, `smallint`, `text`, `varchar`, `bool`, `real`, `double precision`는 두 단어라 파서가 못 받음).
- **정함: (a) + 별칭 표**(`ValueCoercion.kt`의 `TYPE_ALIASES`). 별칭을 먼저 보고, 없으면 `ColumnType` 이름(대소문자 무시)으로 찾는다. 모르는 이름은 `42704`(UNDEFINED_OBJECT, Postgres의 "type ... does not exist"와 같은 코드). 테스트는 (a)의 `int`, `string`, `boolean`만 쓴다.

  | ColumnType | 별칭 |
  |---|---|
  | INT | `integer`, `int4` |
  | LONG | `bigint`, `int8` |
  | SHORT | `smallint`, `int2` |
  | BYTE | `tinyint` (MySQL) |
  | FLOAT | `real`, `float4` |
  | DOUBLE | `float8` |
  | STRING | `text`, `varchar` |
  | BOOLEAN | `bool` |
  | LOCAL_DATE | `date` |
  | LOCAL_DATE_TIME | `timestamp` |
  | INSTANT | `timestamptz` |
  | BYTES | `bytea`, `blob` |

  - 한 단어 이름만: 파서가 타입 이름을 식별자 하나로 읽으므로 `double precision`, `character varying`, `varchar(255)`는 파싱에서 `42601`.
  - `float`는 별칭이 아니라 `ColumnType.FLOAT`(32비트). Postgres의 `float`(= `double precision`, 64비트)와 다르다.
  - `char`는 넣지 않음: 고정 길이·공백 채움 의미가 STRING과 다르다.
  - 날짜·UUID·바이트 타입은 컬럼은 만들 수 있지만 값 리터럴 문법이 없어 INSERT/SET 값은 `0A000`(아래 값 변환).
- **주의**: `DataBase.addColumn(type: String)`은 타입을 문자열로 받아 카탈로그에 그대로 저장하고, 나중에 `ColumnType.valueOf(...)`로 읽는다. 그래서 `ColumnType.INT.name`(대문자 `"INT"`)을 넘겨야 한다.
- 값 변환(INSERT 값, SET 값): 파서는 숫자를 `Long`/`BigDecimal`로만 만든다. 컬럼이 `INT`면 `Int`로 바꿔야 저장된다(직렬화기가 컬럼 타입으로 캐스팅한다 — `coerceLiteral` KDoc 참고). 규칙 추천:
  - 정수 컬럼 ← 정수 리터럴: 범위 안이면 변환, 밖이면 `22003`(NUMBER_OUT_OF_RANGE).
  - 정수 컬럼 ← 소수 리터럴 / 문자열 / 불리언: `42804`(DATATYPE_MISMATCH).
  - `FLOAT`/`DOUBLE` ← 숫자: 변환.
  - `STRING` ← 문자열, `BOOLEAN` ← 불리언: 그대로. 그 밖은 `42804`.
  - NULL: 그대로 null. NOT NULL 검사는 `Table.insertRow`/`updateRow`가 이미 한다(`23502`).
  - 날짜·UUID·바이트 컬럼: 리터럴 문법이 없으므로 `0A000`.
- 값 식: `Literal`과 `Unary(NEG, 숫자 Literal)`만. 컬럼 참조(`SET a = b`)나 산술은 `0A000`. (Binder가 `-1`을 접는 규칙과 같게: `Binder.negatedNumber`)

#### D8. 여러 행 INSERT의 원자성

- `Table.insertRow`는 행 하나 단위다. `INSERT ... VALUES (1), (1)`에서 두 번째가 `23505`로 실패하면 첫 번째는 이미 들어가 있다. WAL이 없어서 되돌릴 방법이 없다(버그가 아니라 한계).
- 선택지: (a) 그대로(앞 행은 남음). (b) 모든 행을 먼저 변환·검사(개수, 타입, NOT NULL)한 뒤 넣기 → 타입·개수 오류로는 부분 삽입이 생기지 않음. 중복 키는 여전히 중간에 터질 수 있음.
- **정함: (b)** (`Executor.executeInsert`). 값 개수(`42601`)와 값 변환(`42804`/`22003`/`0A000`)은 모든 행을 먼저 끝낸 뒤 넣는다. `Table.updateWhere`가 "Validation before any write"로 같은 방향을 택했다.
- 남는 한계(KDoc에도 적음): NOT NULL(`23502`)과 PK/UNIQUE 중복(`23505`)은 `Table.insertRow`가 행마다 검사하므로, 중간 행에서 실패하면 앞 행들은 남는다.

#### D9. PRIMARY KEY 규칙

- jsDB는 인덱스 조직 테이블이라 행이 primary index에 저장된다. **PK 없는 테이블은 만들 수 없다**(`createTable`이 빈 key로 `createIndex`를 부르면 `42P16` INVALID_DEFINITION).
- PRIMARY KEY 컬럼은 NOT NULL이어야 한다. `DataBase.createTable`은 nullable PK 컬럼을 `23502`로 거절한다. SQL에서는 `PRIMARY KEY`가 NOT NULL을 뜻하므로(Postgres와 같음) **실행기가 PK 컬럼을 `nullable = false`로 만들어 넘겨야 한다.** 안 그러면 `CREATE TABLE t (a int, b int, PRIMARY KEY (a, b))`가 실패한다(테스트 있음).
- 추천: 컬럼 PK와 테이블 PK가 둘 다 있거나 컬럼 PK가 둘 이상이면 `42P16`(Postgres: "multiple primary keys ... are not allowed"). PK가 없으면 `42P16`. 둘 다 `DataBase`를 부르기 **전에** 검사한다(아래 "확인 필요" 1번).
- `CONSTRAINT 이름 PRIMARY KEY (...)`의 이름은 `createTable(primaryIdxName = 이름)`으로. 없으면 null → 기본 `"<table>_PK_IDX"`(`PRIMARY_KEY_IDX_NAME_PREFIX`).

---

### 3. 규칙 표

#### 3.1 Plan 노드

| 노드 | 무엇을 부르나 | 돌려주는 것 | 근거 |
|---|---|---|---|
| `IndexScan(indexName, lower, upper, orderBy)` | `table.selectByRange(indexName, lower, upper, orderBy)` | 범위 안의 행, `orderBy` 순서(비어 있으면 인덱스 순서) | `Plan.kt` IndexScan KDoc: "`Table.selectByRange(indexName, lower, upper, orderBy)`". `lower`/`upper`는 이미 인덱스 byte 순서 |
| `FullScan(orderBy)` | `table.fullScan(orderBy)` (= primary index에 `Bound(null)` 양쪽) | 테이블의 모든 행 | `Plan.kt`: "Every row of the table. [Planner] always leaves [orderBy] empty". `Table.fullScan` KDoc |
| `Filter(child, predicate)` | child를 돌리고 `predicate.test(row).isTrue`인 행만 | TRUE인 행. **FALSE와 UNKNOWN은 버림** | `Plan.kt`: "FALSE and UNKNOWN are dropped". `TriBool` KDoc: "A WHERE keeps a row only when its condition is [TRUE]" |
| `Sort(child, orderBy)` | child를 다 모아 정렬 | `orderBy` 순서. **NULL은 ASC에서 맨 앞, DESC에서 맨 뒤** | `Plan.kt`: "NULL sorts first in an ascending column and last in a descending one." 인덱스 byte 순서와 같아서, 인덱스로 정렬했을 때와 Sort로 정렬했을 때 결과가 같다 |
| `Limit(child, limit, offset)` | child 결과에서 `offset`개 건너뛰고 `limit`개 | 잘린 행 | `Plan.kt`: "null means no skip / no cap". LIMIT 0 → 빈 결과 |

Sort의 값 비교는 `compareSqlValues`(`sql/expr/TypeRules.kt`)를 쓴다: 숫자는 타입이 달라도 값으로, 문자열은 `String.compareTo`, `false < true`. 정렬은 안정 정렬(Kotlin `sortedWith`)로 — 같은 값끼리 순서가 흔들리지 않게.

Filter 밀어 넣기(선택): `Filter(IndexScan|FullScan)`이면 `selectByRange(..., filter = { predicate.test(it).isTrue })`로 넘겨도 된다. `Limit`도 사이에 Sort가 없으면 마찬가지(D2).

#### 3.2 SELECT

1. `db.loadTable(select.table)` — 없으면 `42P01`.
2. `select.where?.let { bind(it, table.rowSchema) }` — 없는 컬럼 `42703`, 타입 불일치 `42804`, LIKE·산술 `0A000`.
3. `Planner(table.rowSchema, table.indexes).plan(select, where)` — ORDER BY의 없는 컬럼 `42703`, 음수 LIMIT/OFFSET `2201W`/`2201X`.
4. Plan 실행(3.1) → `List<Row>`.
5. select list로 투영(D4) → `ResultSet(columns, rows)`. `columns`는 행이 없어도 채운다.

#### 3.3 문장별

| 문장 | 호출 | 결과 | 경계·검사 |
|---|---|---|---|
| `CREATE TABLE` | 항목 → `RowSchema(List<RowColumn(name, type, nullable, primaryKeyOrder)>)`, `db.createTable(name, pk 제약 이름 or null, schema)` | `UpdateResult(0)` | 타입 이름(D7) `42704`, PK 규칙(D9) `42P16`, 같은 이름 `42P07`(DataBase), 컬럼 이름 중복 `42701`(DataBase), 테이블 PK가 없는 컬럼을 가리킴 `42703` |
| `CREATE [UNIQUE] INDEX` | `table = db.loadTable(t)`; `IndexKeySchema(columns.map { IndexColumn(name, 테이블에서 찾은 type, descending) })`; `db.createIndex(name, primary index 이름, t, isPrimary = false, isUnique, keySchema)` | `UpdateResult(0)` | 없는 테이블 `42P01`, 없는 컬럼 `42703`, 같은 인덱스 이름 `42710`(DataBase). primary index 이름은 `table.indexes.first { it.isPrimary }.indexName` |
| `DROP TABLE` | `db.dropTable(name)` | `UpdateResult(0)` | 없으면 `42P01` |
| `DROP INDEX` | `db.dropIndex(name)` | `UpdateResult(0)` | 없으면 `42704`, primary index면 `2BP01`(DataBase) |
| `ALTER TABLE ADD` | `db.addColumn(t, name, type.name, nullable = !notNull, defaultValue = null)` | `UpdateResult(0)` | NOT NULL이면 `23502`(DataBase: 기본값 미지원). `PRIMARY KEY` 붙으면 `0A000` 추천. 새 컬럼은 맨 뒤, 기존 행은 NULL |
| `ALTER TABLE DROP` | `db.dropColumn(t, name)` | `UpdateResult(0)` | |
| `INSERT` | 행마다 값 → 테이블 컬럼 순서의 `List<Any?>` → `table.insertRow(Row(table.rowSchema, values))` | `UpdateResult(넣은 행 수)` | 컬럼 목록이 있으면 그 순서로 배치, 빠진 컬럼은 null. 값 개수 ≠ 대상 컬럼 수 `42601`(추천, Postgres와 같음). 목록에 같은 컬럼 두 번 `42701`. 값 변환 D7. NOT NULL `23502`, PK/UNIQUE 중복 `23505`(Table). 원자성 D8 |
| `UPDATE` | `where` 바인딩 → `planScan(where, emptyList())` → `table.updateWhere(인덱스, lower, upper, filter, assign)` | `UpdateResult(updateWhere가 돌려준 수)` | SET 컬럼 없음 `42703`, 값 변환 D7, PK 변경 `0A000`, NOT NULL `23502`, UNIQUE `23505`(모두 Table이 쓰기 전에 검사). 일치 0행 → 0 |
| `DELETE` | `where` 바인딩 → `planScan(where, emptyList())` → `table.deleteWhere(인덱스, lower, upper, filter)` | `UpdateResult(deleteWhere가 돌려준 수)` | WHERE 없으면 전부. 일치 0행 → 0 |

UPDATE/DELETE에서 Plan → 인자 변환: `planScan`의 결과는 `Filter?(IndexScan | FullScan)`이다(ORDER BY를 빈 리스트로 주므로 Sort가 붙지 않는다). `IndexScan`이면 그 `indexName`/`lower`/`upper`, `FullScan`이면 primary index 이름과 `Bound(null, true)` 양쪽. `Filter`가 있으면 그 predicate를 `filter = { p.test(it).isTrue }`로.

#### 3.4 경계 사례

| 경우 | 규칙 | 근거 |
|---|---|---|
| WHERE가 UNKNOWN | 행을 버린다(FALSE와 같게). `NOT UNKNOWN`도 UNKNOWN이라 버린다 | `TriBool` KDoc, `Not` KDoc |
| `a = NULL` | 모든 행에서 UNKNOWN → 빈 결과. `IS NULL`만 NULL을 TRUE로 본다 | `Comparison` KDoc: "UNKNOWN if either side is NULL (even `NULL = NULL`)", `IsNullPredicate` KDoc |
| 인덱스 범위 조건과 NULL | 범위 조건(`<`, `>`)은 인덱스가 써도 Filter에 남는다. 한쪽만 열린 범위는 NULL 행도 걸어 지나가기 때문 | `IndexMatch.consumed` KDoc |
| Sort의 NULL | ASC 맨 앞, DESC 맨 뒤 (Postgres 기본값 `NULLS LAST`(ASC)와 **반대** — 인덱스 순서에 맞춤) | `Plan.Sort` KDoc |
| ORDER BY 없음 | 행 순서 약속 없음 | 테스트는 순서 무시 비교 |
| LIMIT / OFFSET null | 자르지 않음 / 건너뛰지 않음 | `Plan.Limit` KDoc |
| LIMIT 0 | 빈 결과, 컬럼 메타는 있음 | `selectByRange` KDoc: "`limit = 0` returns nothing" |
| OFFSET이 행 수보다 큼 | 빈 결과 | |
| 음수 LIMIT/OFFSET | 실행 전에 플래너가 `2201W`/`2201X` | `Planner.plan` KDoc 3번 |
| LIMIT > `Int.MAX_VALUE` | `Int.MAX_VALUE`로 | `Planner.plan` KDoc 3번 |
| WHERE 다음에 OFFSET | OFFSET은 WHERE를 통과한 행만 센다 | `selectByRange` KDoc |
| 빈 결과 | `rows = []`, `columns`는 그대로 | `ResultSet` KDoc |
| 없는 테이블 | `42P01` | `DataBase.loadTable` → `snapshotOf` |
| 대소문자 | 따옴표 없는 이름은 소문자로 접힘 → `CREATE TABLE Users` 는 `users`. 컬럼 메타 이름도 소문자 | `Lexer` (`text.lowercase()`) |

---

### 4. 에러 매핑

| 실패 | 예시 | 던지는 곳 | ErrorCode | SQLSTATE |
|---|---|---|---|---|
| 문법 오류 | `SELEC id FROM t` | Parser | `UNEXPECTED_TOKEN` | `42601` |
| 닫히지 않은 문자열 | `WHERE a = 'x` | Lexer | `UNTERMINATED_STRING` | `42601` |
| 없는 테이블 | `SELECT * FROM nope`, `DROP TABLE nope` | `DataBase.loadTable` / `dropTable` | `UNDEFINED_TABLE` | `42P01` |
| 없는 컬럼 | WHERE, select list, ORDER BY, SET, INSERT 컬럼 목록 | `RowSchema.columnIndex`(Binder, Planner, 실행기) | `UNDEFINED_COLUMN` | `42703` |
| 타입 불일치(조건) | `WHERE id = 'x'` | Binder | `DATATYPE_MISMATCH` | `42804` |
| 타입 불일치(값) | INT 컬럼에 `'x'` | **실행기(새로)** | `DATATYPE_MISMATCH` | `42804` |
| 숫자 범위 초과 | INT 컬럼에 `3000000000` | **실행기(새로)** | `NUMBER_OUT_OF_RANGE` | `22003` |
| NOT NULL | NOT NULL 컬럼에 NULL(직접, 생략, SET) | `Table.insertRow` / `updateWhere` | `NOT_NULL_VIOLATION` | `23502` |
| PK / UNIQUE 중복 | 같은 id, 같은 unique 값 | `Table.insertRow` / `updateWhere` | `UNIQUE_VIOLATION` | `23505` |
| 같은 이름 테이블 | `CREATE TABLE` 두 번 | `DataBase.createTable` | `DUPLICATE_TABLE` | `42P07` |
| 같은 이름 인덱스 | `CREATE INDEX` 두 번 | `DataBase.createIndex` | `DUPLICATE_OBJECT` | `42710` |
| 모르는 타입 이름 (추천) | `CREATE TABLE t (a foo ...)` | **실행기(새로)** | `UNDEFINED_OBJECT` | `42704` |
| 음수 LIMIT / OFFSET | `LIMIT -1` | Planner | `NEGATIVE_LIMIT` / `NEGATIVE_OFFSET` | `2201W` / `2201X` |
| PK 변경 | `UPDATE t SET id = 10` | `Table.updateWhere` | `PRIMARY_KEY_UPDATE_NOT_SUPPORTED` | `0A000` |
| 지원 안 하는 식 | `LIKE`, 산술, select list의 식 | Binder / **실행기** | `FEATURE_NOT_SUPPORTED` | `0A000` |
| INSERT 값 개수 불일치 (추천) | `VALUES (1, 'a')` (컬럼 4개) | **실행기(새로)** | 새 코드 필요(예: `INSERT_VALUE_COUNT_MISMATCH("42601")`) | `42601` |
| PK 없음 / PK 둘 이상 (추천) | `CREATE TABLE t (a int)` | **실행기(새로)** | `INVALID_DEFINITION` | `42P16` |
| 엔진 내부 오류 / 그 밖의 예외 | 버그로 새어 나온 JDK 예외 | — | (없음) | `XX000` |

"실행기(새로)"는 실행기가 `DatabaseException(ErrorCode.X, SQLErrorDetail(...))`처럼 기존 예외 타입으로 던지면 D6-a 하나로 다 매핑된다. 새 ErrorCode를 추가하면 `ErrorCode.kt` 상단의 SQLSTATE 클래스 설명과 맞는지 본다.

---

### 5. 테스트

`src/test/kotlin/sql/executor/` (Kotest BehaviorSpec, 태그 없음 — 동시성 테스트가 아니다)

| 파일 | 내용 | 준비 |
|---|---|---|
| `ExecutorFixture.kt` | 임시 DB, `query`/`update`/`ddl`/`failingState`, `planOf`(경로 확인용 전제), `seedUsers`(DataBase API로 직접 채운 표) | — |
| `ExecutorSelectTest.kt` (27) | SELECT: 컬럼 메타, 투영, 전체 스캔/인덱스 경로, NULL·UNKNOWN, Sort의 NULL 순서, 인덱스 순서, LIMIT/OFFSET, 빈 결과 | DataBase API로 채움 → **SELECT만 되면 통과** |
| `ExecutorRoundTripTest.kt` (21) | SQL만으로 CREATE → INSERT → SELECT → UPDATE/DELETE(영향 행 수) → SELECT, 인덱스·테이블 DDL | CREATE TABLE, INSERT가 먼저 필요 |
| `ExecutorErrorTest.kt` (16) | 4절 표의 SQLSTATE, 실패 후 표가 그대로인지 | 대부분 DataBase API로 채운 표 |

```sh
./gradlew test --tests 'sql.executor.*'
```

`planOf` 전제는 지금도 통과한다(플래너만 씀). 그래서 지금 64개는 모두 `NotImplementedError: #56: ...`로 실패한다. 전제가 깨지면(플래너가 바뀌어 다른 경로를 고르면) 실패 메시지가 `NotImplementedError`가 아니라 타입 불일치로 바뀐다.

---

### 6. 확인 필요 / 관찰

1. **`DataBase.createTable`은 검사 전에 카탈로그에 등록한다.** `registerNewTable`이 nullable PK 검사(`23502`)와 빈 PK의 `createIndex` 실패(`42P16`)보다 먼저 돈다. 실패하면 테이블 행이 카탈로그에 남아, 같은 이름으로 다시 만들면 `42P07`이 날 수 있다재현 확인 후 #126으로 올림(PK 인덱스 이름 충돌 `42710` 경로, `addColumn`의 같은 패턴 포함). #56은 실행기가 PK 개수·PK 컬럼 이름·중복을 미리 검사해서 피하고(D9), 근본 수정은 #126.
2. 이슈 본문의 "SqlState 활용" — 별도 `SqlState` 타입은 없고 `ErrorCode.sqlState`가 그 역할이다(D6).
3. 이슈 본문의 "Project" — Plan에 노드가 없다(D4).
4. 동시 DDL과 바인딩된 컬럼 위치(D5) — #56에서 한계로 둘지, `DataBase`에 문장 단위 잠금 입구를 만들지.
5. DDL 결과 모양(D3), 값 개수 불일치·PK 없음의 SQLSTATE(4절 "추천") — 테스트는 추천값으로 적혀 있으니 다르게 정하면 `ExecutorErrorTest`의 해당 줄을 고친다.
