## DDL이 카탈로그에 쓰는 순서 (#126)

규칙 하나: **실패할 수 있는 검사는 모두 첫 카탈로그 쓰기 전에 한다.** WAL이 없어서 카탈로그에 한 번 쓴 행은 되돌릴 방법이 없다. 그래서 "검사 → 쓰기" 순서를 지키는 것이 지금 엔진이 할 수 있는 원자성의 전부다.

`createIndex`는 처음부터 이 규칙을 따랐다(카탈로그 행·B+tree를 만들기 전에 유일성까지 검사). #126 전에는 `createTable`과 `addColumn`이 따르지 않았다.

| 함수 | #126 전 | 그 결과 |
|---|---|---|
| `createTable` | 테이블 행을 등록한 **뒤** nullable PK·PK 개수·PK 인덱스 이름을 검사 | 검사가 실패하면 `primaryIndexName = null`인 반쪽 테이블 행이 남았다. 같은 이름 재생성 `42P07`, `loadTable`·`dropTable` `42704` → 그 이름은 영구히 못 썼다. 재오픈해도 남았다 |
| `addColumn` | 컬럼 행을 등록한 **뒤** 기존 행을 다시 씀 | 다시 쓰기가 실패하면 컬럼 행만 남았다. 행은 N개 컬럼인데 스키마는 N+1개 → `selectByKey`가 `IndexOutOfBoundsException`, 같은 컬럼 재시도는 `42701` |

검사 도우미는 `database/DdlSupport.kt`에 있다. 모두 읽기만 하므로 DDL이 첫 쓰기 전에 몰아서 부를 수 있다.

### 1. `createTable` 단계 순서

| # | 단계 | 실패 시 |
|---|---|---|
| 1 | 같은 이름 테이블 없음 (`resolveTable`) | `42P07` |
| 2 | 중복 컬럼 이름 없음 | `42701` |
| 3 | PK 컬럼(`primaryKeyOrder != null`)에 nullable 없음 | `23502` |
| 4 | PK 컬럼이 하나 이상 | `42P16` |
| 5 | PK 인덱스 이름(`primaryIdxName ?: "<table>_PK_IDX"`, `PRIMARY_KEY_IDX_NAME_PREFIX`)이 비어 있음 (`resolveIndex == null`) | `42710` |
| — | *여기까지 카탈로그·메타 페이지에 아무것도 쓰지 않는다* | |
| 6 | `getNextId(NEXT_TABLE_ID)` | — |
| 7 | `registerNewTable(tableId, name, null)` | (한계, 5절) |
| 8 | 컬럼 행 등록 (`createColumn` × N) | (한계) |
| 9 | `createIndex(primary)` — 인덱스 행 + B+tree | (한계). 안에서 같은 검사를 다시 하지만 3~5를 통과했으면 실패하지 않는다 |
| 10 | `updatePrimaryIndexName` | (한계). 여기까지 와야 반쪽이 아니다 |

- 3과 4는 동시에 걸릴 수 없다(PK가 없으면 nullable PK도 없다). 순서는 어느 쪽이어도 결과가 같다.
- 5는 `createIndex`의 검사와 같은 내용이지만 지우면 안 된다. `createIndex`는 보조 인덱스용으로 따로 불리므로 자기 검사를 그대로 가진다.
- 인덱스 이름은 DB 전체에서 하나다. 다른 테이블이 이미 `t_PK_IDX`라는 인덱스를 가졌으면 `t`를 기본 이름으로 만들 수 없다(`42710`).
- 6을 검사 뒤로 두어서 실패한 호출은 `NEXT_TABLE_ID`·`NEXT_INDEX_ID`를 쓰지 않는다. id가 비는 것 자체는 버그가 아니지만, "실패하면 아무것도 바뀌지 않는다"가 더 단순한 규칙이다.

### 2. `addColumn` 단계 순서

| # | 단계 | 실패 시 |
|---|---|---|
| 1 | `nullable` 또는 `defaultValue != null` | `23502` |
| 2 | 테이블 있음 (`requireTable`) | `42P01` |
| 3 | `primaryIndexName != null` (반쪽 테이블이 아님, `requirePrimaryIndexName`) | `42704` |
| 4 | 같은 이름 컬럼 없음 | `42701` |
| 5 | `type`이 `ColumnType` 이름 (`parseColumnType`) | `42704` |
| 6 | `defaultValue`가 `type`에 맞는 JVM 타입 (`requireDefaultFits`, `ColumnType.accepts`. `null`은 통과) | `42804` |
| 7 | 옛 스키마 읽기 (`resolveIndexValueSchema`) | — (반드시 등록 전: 등록 뒤에는 N+1개 컬럼 스키마를 읽는다) |
| 8 | **1차 순회 — 검사만**: 기존 행마다 새 값 바이트를 만들어 그 레코드가 페이지 한 칸에 들어가는지 확인 (`BTree.requireRecordsFit` → `requireRecordFits`). 바이트는 버린다 | `54000` |
| — | *여기까지 카탈로그·데이터 페이지에 아무것도 쓰지 않는다* | |
| 9 | `createColumn` — 컬럼 행 등록 | (한계) |
| 10 | **2차 순회 — 쓰기**: 새 값 바이트를 다시 만들어 `update` | (한계). 8을 통과했으면 크기로는 실패하지 않는다 |
| 11 | `schemaRegistry.bumpVersion` | — |

- 6은 테이블이 비어 있어도 한다. 빈 테이블이면 다시 쓸 행이 없어 예전에는 틀린 기본값이 조용히 통과했다. "기본값이 컬럼 타입에 맞는가"는 행 수와 무관한 규칙이다.
- 새 스키마는 등록 결과(`ColumnRow`) 없이 `name`·`type`·`nullable`로 만든다(`RowSchema.withColumnAppended`). 그래야 8이 9보다 앞설 수 있다.
- **8과 10에서 행을 두 번 읽고 두 번 직렬화한다.** 8의 바이트를 들고 있다가 10에서 쓰면 직렬화는 한 번이지만 테이블 전체를 메모리에 올려야 한다. 테이블이 메모리에 들어간다는 보장이 없으므로 직렬화를 한 번 더 하는 쪽을 골랐다. `ADD COLUMN`은 자주 하는 연산이 아니다.
- 8과 10은 모두 `DataBase`의 쓰기 잠금 안이다. 두 순회 사이에 행이 바뀌지 않으므로 8의 결과가 10에서도 맞다.
- 키는 바뀌지 않으므로 B+tree 내부 노드 항목(downlink) 크기는 그대로다. `requireRecordFits`가 downlink도 보지만 항상 통과한다.
- SQL 경로(`Executor.executeAddColumn`)는 지금 `defaultValue = null`만 넘긴다. 그래서 6·8은 `DataBase` API를 직접 부를 때만 걸린다. null 기본값이면 행이 커지는 양은 null 비트맵 1바이트뿐이다. SQL `DEFAULT`가 생기면 그대로 이 검사를 탄다.

### 3. `dropTable`이 반쪽 행을 지우는 규칙

1·2절로 새 반쪽 행은 생기지 않는다. 하지만 **#126 전에 만든 DB 파일**에는 남아 있을 수 있고, 지울 공개 API는 `dropTable`뿐이다.

| 테이블 상태 | `dropTable` |
|---|---|
| 없음 | `42P01` |
| 정상 (`primaryIndexName != null`) | 보조 인덱스 → PK 인덱스 → 컬럼 행 → 테이블 행 |
| 반쪽 (`primaryIndexName == null`) | `loadIndex`를 부르지 않는다. 컬럼 행(`dropColumns(tableId)`) → 테이블 행(`dropTable(name)`) → `schemaRegistry.forgetTable(tableId)` |

- #126 전의 버그 경로 세 개는 인덱스 행·B+tree를 남기지 않았다. `42710`은 `registerNewIndex` 전 검사에서, `42P16`은 `registerNewIndex` 안 인코딩(삽입 전)에서 실패했기 때문이다. 그래서 반쪽 행을 지울 때 인덱스는 볼 필요가 없다.
- 반쪽 행에 컬럼 행이 있을 수도(42P16·42710 경로), 없을 수도(23502 경로) 있다. `dropColumns`는 행이 없으면 아무것도 하지 않으므로 두 경우를 나눌 필요가 없다.
- `loadTable`·`addColumn`·`dropColumn`은 반쪽 테이블에 `42704`를 던진다. 반쪽 테이블에 허용되는 일은 `dropTable`뿐이다.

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
| `addColumn` | `type`이 `ColumnType` 이름이 아님 | `42704` `UNDEFINED_OBJECT` | `registerNewColumn`의 `CORRUPTED_ROW`(`XX000`), 쓰기 전 | 등록 전, 흔적 없음 |
| `addColumn` | 기본값 타입이 틀림 | `42804` `DATATYPE_MISMATCH` | `ClassCastException`(코드 없음, SQL 경계에서 `XX000`), 등록 후 → 테이블 읽기 불능 | 등록 전, 흔적 없음 |
| `addColumn` | 기본값을 더한 행이 너무 큼 | `54000` `RECORD_TOO_LARGE` | 등록 후, 일부 행만 새 형식 | 등록 전, 흔적 없음 |
| `addColumn`·`loadTable`·`dropColumn` | 반쪽 테이블 | `42704` `UNDEFINED_OBJECT` | 같음 | 같음 |
| `dropTable` | 반쪽 테이블 | — | `42704` | 성공 |

- `42804`는 SQL 쪽 값 변환(`sql/executor/ValueCoercion.kt`의 `mismatch`)과 같은 코드다. 같은 "값이 컬럼 타입에 안 맞음"이므로 맞췄다.
- `type`의 `42704`는 SQL 쪽 타입 이름 변환(`columnTypeOf`)과 같은 코드다.
- 예외 클래스(`DatabaseException` / `CatalogException` / `IndexException`)는 테스트가 묻지 않는다. 테스트는 `CodedException`인지와 코드만 본다.

### 5. 남는 한계 (버그가 아니다)

WAL을 넣지 않기로 했으므로 아래는 #126 뒤에도 남는다. "검사 → 쓰기" 순서로 막을 수 있는 것은 **미리 알 수 있는 실패**뿐이다.

| 상황 | 결과 | 왜 한계인가 |
|---|---|---|
| `createTable` 7~10 사이 크래시 | 반쪽 행이 남을 수 있다 | 되돌릴 로그가 없다. 3절 규칙 덕분에 재오픈 뒤 `dropTable`로 지울 수 있다 |
| 카탈로그 insert 자체 실패 (예: 아주 긴 테이블·컬럼·인덱스 이름이 카탈로그 레코드 한도를 넘음 → `54000`) | 앞서 쓴 카탈로그 행이 남는다 | 레코드 크기를 미리 재는 검사를 넣을 수는 있지만 카탈로그 인코딩을 `DataBase`가 알아야 한다. 이번 범위 밖. 남은 행이 반쪽 테이블이면 3절로 지운다 |
| `createTable` 9에서 인덱스 행까지 쓰고 10 전에 크래시 | 반쪽 테이블 + 인덱스 행 | 3절 규칙은 인덱스 행을 보지 않으므로 인덱스 행이 남는다. 크래시로만 생긴다 |
| `addColumn` 10(다시 쓰기) 중 크래시 | 일부 행만 새 형식 | 되돌릴 로그가 없다 |
| `dropColumn`의 다시 쓰기 중 실패·크래시 | 일부 행만 새 형식 | 같은 원인. 검사는 이미 모두 변경 전이다. 크기는 줄기만 하므로 `54000`은 나지 않는다 |
| `createIndex` 백필 `insert` 중 실패 (`54000` 등) | 인덱스 행 + 일부만 채운 B+tree | 같은 원인. 백필 레코드 크기를 미리 재면 줄일 수 있지만 #126 범위 밖 |

### 6. 테스트

`src/test/kotlin/database/CatalogRegisterOrderTest.kt` (도우미: `src/test/kotlin/helper/DataBaseInternals.kt`, `CatalogRowCounts.kt`)

| 테스트 (Given / Then) | 무엇을 |
|---|---|
| createTable 실패 4경로 × "흔적 없음" | 첫 호출의 SQLSTATE, 그 뒤 `resolveTable("t") == null`, 인덱스 행 없음, 세 카탈로그 행 수가 그대로 |
| createTable 실패 4경로 × "바로 재생성" | 같은 이름을 올바르게 만들면 성공하고 insert·select가 된다 |
| addColumn 틀린 타입 × "등록 전 42804" | 코드 있는 예외, 컬럼 행 그대로 |
| addColumn 틀린 타입 × "계속 읽힘" | 실패 뒤 `selectByKey`, 올바른 기본값으로 재시도 |
| addColumn 너무 큰 기본값 | `54000`, 컬럼 행 그대로, 계속 읽힘 |
| 반쪽 행 × 2 (테이블 행만 / 컬럼 행도) | `dropTable` 성공, 카탈로그 행 수 원래대로, 같은 이름 재생성 |
| 파일 DB 재오픈 | 실패한 이름 재사용, 반쪽 행 `dropTable`, 한 번 더 재오픈해도 그대로 |

반쪽 행은 `registerHalfTableForTest`가 카탈로그에 직접 만든다. 고친 뒤에는 버그 경로로 만들 수 없기 때문이다.

### 7. 실행기 쪽

#56 실행기는 #126을 피하려고 PK 개수·PK 컬럼 이름·중복을 `DataBase.createTable` 전에 검사했다(D9). 이제 `DataBase`가 스스로 흔적을 남기지 않으므로, 실행기 검사는 SQL 수준 오류(`42P16`, `42703`, `42701`)를 내려고 남긴다. `ExecutorRulesTest`의 "the failure left nothing in the catalog (#126)"은 이제 `DataBase` 자체가 보장한다.
