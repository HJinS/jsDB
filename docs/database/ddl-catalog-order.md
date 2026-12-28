## DDL이 카탈로그에 쓰는 순서 (#126)

규칙 하나: **실패할 수 있는 검사는 모두 첫 카탈로그 쓰기 전에 한다.** WAL이 없어서(#47) 카탈로그에 한 번 쓴 행은 되돌릴 방법이 없다. 그래서 "검사 → 쓰기" 순서를 지키는 것이 지금 엔진이 할 수 있는 원자성의 전부다.

`createIndex`는 이미 이 규칙을 따른다(`DataBase.kt:173-177` 주석: 카탈로그 행·B+tree를 만들기 전에 유일성까지 검사). `createTable`과 `addColumn`이 따르지 않아서 #126이 생겼다.

| 함수 | #126 전 | 그 결과 |
|---|---|---|
| `createTable` | 테이블 행을 등록(`:349-350`)한 **뒤** nullable PK·PK 개수·PK 인덱스 이름을 검사 | 검사가 실패하면 `primaryIndexName = null`인 반쪽 테이블 행이 남는다. 같은 이름 재생성 `42P07`, `loadTable`·`dropTable` `42704` → 그 이름은 영구히 못 쓴다. 재오픈해도 남는다 |
| `addColumn` | 컬럼 행을 등록(`:536`)한 **뒤** 기존 행을 다시 씀(`:540-547`) | 다시 쓰기가 실패하면 컬럼 행만 남는다. 행은 N개 컬럼인데 스키마는 N+1개 → `selectByKey`가 `IndexOutOfBoundsException`, 같은 컬럼 재시도는 `42701` |

줄 번호는 이 브랜치를 만든 시점의 `main`(`304ac41`) 기준이다.

### 1. `createTable` 단계 순서

| # | 단계 | 실패 시 | 지금 위치 | 바꿀 순서 |
|---|---|---|---|---|
| 1 | 같은 이름 테이블 없음 (`resolveTable`) | `42P07` | `:325-331`, 등록 전 | 1 (그대로) |
| 2 | 중복 컬럼 이름 없음 | `42701` | `:332-348`, 등록 전 | 2 (그대로) |
| 3 | PK 컬럼(`primaryKeyOrder != null`)에 nullable 없음 | `23502` | `:351-362`, **등록 후** | 3 (등록 전으로) |
| 4 | PK 컬럼이 하나 이상 | `42P16` | 명시 검사 없음. `createIndex` → `registerNewIndex` → `catalog/Encoder.kt:21-27`이 우연히 잡음, **등록 후** | 4 (새 검사, 등록 전) |
| 5 | PK 인덱스 이름(`primaryIdxName ?: pk_<table>`)이 비어 있음 (`resolveIndex == null`) | `42710` | `createIndex` 첫 검사 `:126-131`, **등록 후** | 5 (새 검사, 등록 전) |
| — | *여기까지 카탈로그·메타 페이지에 아무것도 쓰지 않는다* | | | |
| 6 | `getNextId(NEXT_TABLE_ID)` | — | `:349` | 6 |
| 7 | `registerNewTable(tableId, name, null)` | (한계, 5절) | `:350` | 7 |
| 8 | 컬럼 행 등록 (`createColumn` × N) | (한계) | `:363-371` | 8 |
| 9 | `createIndex(primary)` — 인덱스 행 + B+tree | (한계) | `:378-387` | 9. 안에서 같은 검사를 다시 하지만 3~5를 통과했으면 실패하지 않는다 |
| 10 | `updatePrimaryIndexName` | (한계) | `:389` | 10. 여기까지 와야 반쪽이 아니다 |

- 3과 4는 동시에 걸릴 수 없다(PK가 없으면 nullable PK도 없다). 순서는 어느 쪽이어도 결과가 같다.
- 5는 `createIndex`의 검사와 같은 내용이지만 지우면 안 된다. `createIndex`는 보조 인덱스용으로 따로 불리므로 자기 검사를 그대로 가진다.
- 5에 쓰는 이름(`primaryIdxName ?: PRIMARY_KEY_IDX_NAME_PREFIX.format(tableName)`)을 지금은 `:378`에서 정한다. 검사보다 위로 올려야 한다.
- 6을 검사 뒤로 두면 실패한 호출이 `NEXT_TABLE_ID`·`NEXT_INDEX_ID`를 쓰지 않는다. id가 비는 것 자체는 버그가 아니지만, "실패하면 아무것도 바뀌지 않는다"가 더 단순한 규칙이다.

### 2. `addColumn` 단계 순서

| # | 단계 | 실패 시 | 지금 위치 | 바꿀 순서 |
|---|---|---|---|---|
| 1 | `nullable` 또는 `defaultValue != null` | `23502` | `:489-501`, 등록 전 | 1 (그대로) |
| 2 | 테이블 있음 | `42P01` | `:502-507` | 2 (그대로) |
| 3 | `primaryIndexName != null` (반쪽 테이블이 아님) | `42704` | `:508-513` | 3 (그대로) |
| 4 | 같은 이름 컬럼 없음 | `42701` | `:519-528` | 4 (그대로) |
| 5 | 옛 스키마 읽기 (`resolveIndexValueSchema`) | — | `:533` | 5 (그대로 — 반드시 등록 전, 기존 주석 `:530-532`) |
| 6 | `defaultValue`가 `type`에 맞는 JVM 타입 (`null`은 통과) | `42804` | 없음. 다시 쓰기 중 `BinaryRowSerializer`의 `as Int`가 `ClassCastException`(코드 없음), **등록 후** | 6 (새 검사, 등록 전) |
| 7 | 기존 행마다 새 값 바이트를 미리 만들고, 그 레코드가 페이지 한 칸(`BTree.maxRecordSpace`)에 들어감 | `54000` | 없음. 다시 쓰기 중 `BTree.update`의 `requireRecordFits`가 행마다 따로 검사, **등록 후**, 앞 행들은 이미 새 형식 | 7 (새 검사, 등록 전) |
| — | *여기까지 카탈로그·데이터 페이지에 아무것도 쓰지 않는다* | | | |
| 8 | `createColumn` — 컬럼 행 등록 | (한계) | `:536` | 8 |
| 9 | 7에서 만든 바이트로 기존 행 다시 쓰기 | (한계) | `:540-547` | 9. 7을 통과했으면 크기로는 실패하지 않는다 |
| 10 | `schemaRegistry.bumpVersion` | — | `:548` | 10 |

- 6은 테이블이 비어 있어도 한다. 빈 테이블이면 다시 쓸 행이 없어 지금은 틀린 기본값이 조용히 통과하는데, "기본값이 컬럼 타입에 맞는가"는 행 수와 무관한 규칙이다.
- 7의 바이트를 9에서 그대로 쓰면 직렬화를 두 번 하지 않는다. 기존 행은 이미 `traverse()`로 모두 메모리에 올리고 있으므로(`:542`) 메모리 사용은 지금과 같은 수준이다.
- `appendColumnToSchema`(`:676-680`)는 지금 `createColumn`이 돌려준 `ColumnRow`를 받는다. 7이 8보다 앞서야 하므로 새 스키마를 인자(`name`, `type`, `nullable`)로 만들어야 한다.
- SQL 경로(`Executor.executeAddColumn`, `sql/executor/Executor.kt:294`)는 지금 `defaultValue = null`만 넘긴다. 그래서 6·7은 `DataBase` API를 직접 부를 때만 걸린다. SQL `DEFAULT`가 생기면 그대로 이 검사를 탄다.
- `type` 문자열이 `ColumnType` 이름이 아니면 `registerNewColumn`이 `CORRUPTED_ROW`(XX000)를 던진다. 쓰기 전이라 흔적은 남지 않지만 SQLSTATE가 어색하다. #126 범위 밖(관찰만).

### 3. `dropTable`이 반쪽 행을 지우는 규칙

1·2절을 고치면 새 반쪽 행은 생기지 않는다. 하지만 **이미 만들어진 DB 파일**에는 남아 있을 수 있고, 지울 공개 API는 `dropTable`뿐이다.

| 테이블 상태 | `dropTable` |
|---|---|
| 없음 | `42P01` (그대로) |
| 정상 (`primaryIndexName != null`) | 지금 그대로: 보조 인덱스 → PK 인덱스 → 컬럼 행 → 테이블 행 |
| 반쪽 (`primaryIndexName == null`) | **새 규칙**: `loadIndex`를 부르지 않는다. 컬럼 행(`dropColumns(tableId)`) → 테이블 행(`dropTable(name)`) → `schemaRegistry.forgetTable(tableId)`. 지금은 `42704` |

- #126 전의 버그 경로 세 개는 인덱스 행·B+tree를 남기지 않는다. `42710`은 `registerNewIndex` 전 검사에서, `42P16`은 `registerNewIndex` 안 인코딩(삽입 전)에서 실패하기 때문이다. 그래서 반쪽 행을 지울 때 인덱스는 볼 필요가 없다.
- 반쪽 행에 컬럼 행이 있을 수도(42P16·42710 경로), 없을 수도(23502 경로) 있다. `dropColumns`는 행이 없으면 아무것도 하지 않으므로 두 경우를 나눌 필요가 없다.
- `loadTable`·`addColumn`·`dropColumn`은 반쪽 테이블에 지금처럼 `42704`를 던진다. 반쪽 테이블에 허용되는 일은 `dropTable`뿐이다.

### 4. 실패 경로별 SQLSTATE

| 호출 | 조건 | SQLSTATE (`ErrorCode`) | #126 전 | #126 뒤 |
|---|---|---|---|---|
| `createTable` | 같은 이름 테이블 있음 | `42P07` `DUPLICATE_TABLE` | 등록 전 | 같음 |
| `createTable` | 중복 컬럼 | `42701` `DUPLICATE_COLUMN` | 등록 전 (대조군) | 같음 |
| `createTable` | nullable PK | `23502` `NOT_NULL_VIOLATION` | 등록 후 → 반쪽 행 | 등록 전, 흔적 없음 |
| `createTable` | PK 없음 | `42P16` `INVALID_DEFINITION` | 등록 후 (인코더, `CatalogException`) → 반쪽 행 + 컬럼 행 | 등록 전 명시 검사, 흔적 없음 |
| `createTable` | PK 인덱스 이름이 이미 있음 | `42710` `DUPLICATE_OBJECT` | 등록 후 → 반쪽 행 + 컬럼 행 | 등록 전, 흔적 없음 |
| `addColumn` | NOT NULL인데 기본값 없음 | `23502` `NOT_NULL_VIOLATION` | 등록 전 | 같음 |
| `addColumn` | 같은 이름 컬럼 있음 | `42701` `DUPLICATE_COLUMN` | 등록 전 | 같음 |
| `addColumn` | 기본값 타입이 틀림 | `42804` `DATATYPE_MISMATCH` | `ClassCastException`(코드 없음, SQL 경계에서 `XX000`), 등록 후 → 테이블 읽기 불능 | 등록 전, 흔적 없음 |
| `addColumn` | 기본값을 더한 행이 너무 큼 | `54000` `RECORD_TOO_LARGE` | 등록 후, 일부 행만 새 형식 | 등록 전, 흔적 없음 |
| `addColumn`·`loadTable`·`dropColumn` | 반쪽 테이블 | `42704` `UNDEFINED_OBJECT` | 같음 | 같음 |
| `dropTable` | 반쪽 테이블 | — | `42704` | 성공 |

- `42804`는 SQL 쪽 값 변환(`sql/executor/ValueCoercion.kt`의 `mismatch`)과 같은 코드다. 같은 "값이 컬럼 타입에 안 맞음"이므로 맞췄다.
- 예외 클래스(`DatabaseException` / `CatalogException` / `IndexException`)는 테스트가 묻지 않는다. 테스트는 `CodedException`인지와 코드만 본다. `createTable`의 다른 검사가 모두 `DatabaseException`이므로 새 검사도 그쪽이 자연스럽다.

### 5. 남는 한계 (버그가 아니다)

WAL을 넣지 않기로 했으므로(#47) 아래는 #126 뒤에도 남는다. "검사 → 쓰기" 순서로 막을 수 있는 것은 **미리 알 수 있는 실패**뿐이다.

| 상황 | 결과 | 왜 한계인가 |
|---|---|---|
| `createTable` 7~10 사이 크래시 | 반쪽 행이 남을 수 있다 | 되돌릴 로그가 없다. 3절 규칙 덕분에 재오픈 뒤 `dropTable`로 지울 수 있다 |
| 카탈로그 insert 자체 실패 (예: 아주 긴 테이블·컬럼·인덱스 이름이 카탈로그 레코드 한도를 넘음 → `54000`) | 앞서 쓴 카탈로그 행이 남는다 | 레코드 크기를 미리 재는 검사를 넣을 수는 있지만 카탈로그 인코딩을 `DataBase`가 알아야 한다. 이번 범위 밖. 남은 행이 반쪽 테이블이면 3절로 지운다 |
| `createTable` 9에서 인덱스 행까지 쓰고 10 전에 크래시 | 반쪽 테이블 + 인덱스 행 | 3절 규칙은 인덱스 행을 보지 않으므로 인덱스 행이 남는다. 크래시로만 생긴다 |
| `addColumn` 9(다시 쓰기) 중 크래시 | 일부 행만 새 형식 | 되돌릴 로그가 없다 |
| `dropColumn`의 다시 쓰기 중 실패·크래시 | 일부 행만 새 형식 | 같은 원인. 검사는 이미 모두 변경 전이다. 크기는 줄기만 하므로 `54000`은 나지 않는다 |
| `createIndex` 백필 `insert` 중 실패 (`54000` 등) | 인덱스 행 + 일부만 채운 B+tree | 같은 원인. 백필 레코드 크기를 미리 재면 줄일 수 있지만 #126 범위 밖 |

### 6. 테스트

`src/test/kotlin/database/CatalogRegisterOrderTest.kt` (도우미: `src/test/kotlin/helper/DataBaseInternals.kt`, `CatalogRowCounts.kt`)

| 테스트 (Given / Then) | 무엇을 | 지금 |
|---|---|---|
| createTable 실패 4경로 × "흔적 없음" | 첫 호출의 SQLSTATE, 그 뒤 `resolveTable("t") == null`, 인덱스 행 없음, 세 카탈로그 행 수가 그대로 | 23502·42P16·42710 실패, 42701(대조군) 통과 |
| createTable 실패 4경로 × "바로 재생성" | 같은 이름을 올바르게 만들면 성공하고 insert·select가 된다 | 23502·42P16·42710 실패(`42P07`), 42701 통과 |
| addColumn 틀린 타입 × "등록 전 42804" | 코드 있는 예외, 컬럼 행 그대로 | 실패 (`ClassCastException`) |
| addColumn 틀린 타입 × "계속 읽힘" | 실패 뒤 `selectByKey`, 올바른 기본값으로 재시도 | 실패 (`IndexOutOfBoundsException`) |
| addColumn 너무 큰 기본값 | `54000`, 컬럼 행 그대로, 계속 읽힘 | 실패 (컬럼 행 `c`가 남음) |
| 반쪽 행 × 2 (테이블 행만 / 컬럼 행도) | `dropTable` 성공, 카탈로그 행 수 원래대로, 같은 이름 재생성 | 실패 (`42704`) |
| 파일 DB 재오픈 | 실패한 이름 재사용, 반쪽 행 `dropTable`, 한 번 더 재오픈해도 그대로 | 실패 (`42P07`) |

반쪽 행은 `registerHalfTableForTest`가 카탈로그에 직접 만든다. 고친 뒤에는 버그 경로로 만들 수 없기 때문이다.

### 7. 고친 뒤 함께 볼 곳

#56 실행기가 #126을 피하려고 넣은 것들이다. 고친 뒤에도 동작은 맞지만 설명이 바뀐다.

| 위치 | 지금 | 고친 뒤 |
|---|---|---|
| `sql/executor/Executor.kt:177`, `:212` KDoc | PK 검사를 실행기에서 미리 하는 이유로 #126을 든다 | 실행기 검사는 SQL 수준 메시지를 위해 남기되, "#126을 피하려고"는 지운다 |
| `ExecutorRulesTest.kt:42` | "the failure left nothing in the catalog (#126)" | 그대로 통과해야 한다. 이제 `DataBase` 자체가 보장한다 |
| `docs/sql/executor.md:294` (6절 1번) | #126을 열린 문제로 적음 | "#126에서 해결"로 고친다 |
