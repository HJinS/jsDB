## 보조 인덱스 항목 만들기와 UNIQUE 검사를 한 곳으로 (#135)

목표: "보조 인덱스 키를 어떻게 만들고, 값에 무엇을 넣고, 키/값에서 PK를 어떻게 꺼내고, UNIQUE를 어떻게 검사하나"를 **한 곳**에 모은다. **동작은 바꾸지 않는다.** 바로 다음 #125가 이 한 곳만 고치면 되도록 경계를 잡는 것이 핵심이다.

- 기준 코드: `e874e14` (main, #140 머지 직후). 아래 "지금" 설명은 모두 이 커밋 기준이고 위치는 함수 이름으로 적는다.
- 관련: #125(non-unique 보조 인덱스 키 충돌), #124(`updateRow` 정리), 상위 #114.
- WAL·행 잠금은 없다. 쓰기 도중 실패로 생기는 불일치는 이 문서의 범위가 아니다(버그가 아니라 한계).

### 1. 지금 흩어진 곳

#### 1.1 항목을 만들거나 읽는 곳

| 위치 | 키 뽑기·직렬화 | 값 만들기 | PK 다시 읽기 | UNIQUE 검사 | 오류 만들기 |
|---|---|---|---|---|---|
| `Table.insertRow` (PK) | `primaryIndex.extractKey(row)` → `keySerializer` | 행 전체 (`primaryIndex.valueSerializer`) | — | `primaryTree.search(pk) != null` | `TableException(UNIQUE_VIOLATION, PRIMARY_INDEX, …)` 직접 |
| `Table.insertRow` (보조, 검사) | `handle.extractKey(row)` → `handle.keySerializer` | — | — | unique면 `btree.search(key) != null` | `TableException(UNIQUE_VIOLATION, INDEX, …)` 직접 |
| `Table.insertRow` (보조, 쓰기) | 위와 같은 키를 **다시** 직렬화 | `handle.valueSerializer.serialize(primaryKey)` (`row`의 PK) | — | — | — |
| `Table.updateRow` | 옛 행·새 행에서 각각 `extractKey` → 직렬화 | `handle.valueSerializer.serialize(key)` (**매개변수 `key`**) | — | `checkUniqueness(listOf(old to new))` | (`checkUniqueness` 안) |
| `Table.updateWhere` | — | — | — | `checkUniqueness(배치 전체)` 후 행마다 `updateRow` (그 안에서 한 번 더 검사) | (`checkUniqueness` 안) |
| `Table.checkUniqueness` | 옛 키·새 키 직렬화 | — | — | 키가 같으면 건너뜀, `claimedKeys` + `btree.search` | `TableException(UNIQUE_VIOLATION, INDEX, …)` 직접 |
| `Table.deleteRow` | 저장된 행에서 `extractKey` → 직렬화 | — | — | — | — |
| `DataBase.createIndex` 백필 | `keySchema.indexColumns.map { row[it.name] }` → `keySerializer` | `valueSerializer.serialize(primaryHandle.extractKey(row))` | — | unique면 NULL 없는 키만 정렬해서 이웃 비교 | `TableException(UNIQUE_VIOLATION, INDEX, reason = …)` 직접 |
| `Table.extractData` (보조) | — | — | `index.valueSerializer.deserialize(value)` → `primaryIndex.keySerializer.serialize` → `primary.btree.search` | — | 못 찾으면 `CORRUPTED_INDEX` |
| `Table.selectByIndex` | 조회 키를 `keySerializer`로 직렬화 | — | `extractData` | — | — |
| `Table.selectByRange` (보조) | 경계를 `keySerializer`/`serializeUpper`로 | — | 커서 값마다 `extractData` | — | — |

#### 1.2 무엇이 같고 무엇이 다른가

같은 것:
- **키 바이트**: 다섯 곳 모두 "인덱스 컬럼 값을 인덱스 순서로 → `MultiColumnKeySerializer`"다. 백필만 `IndexHandle.extractKey` 대신 `keySchema.indexColumns`로 직접 뽑지만 결과는 같다(`IndexHandle.columnNames` = `metadata.keyColumns`의 이름).
- **값 바이트**: 모두 "PK 값을 `BinaryRowSerializer`(PK 컬럼만의 `RowSchema`)로"다. `keySerializer`가 아니다(`Table.updateRow` KDoc에 그 버그 이야기가 있다).
- **unique / non-unique**: 지금은 항목 모양이 같다. 다른 것은 UNIQUE 검사를 하느냐뿐이다.
- **오류**: 네 곳 모두 `TableException(ErrorCode.UNIQUE_VIOLATION, SQLErrorDetail(...))`를 손으로 만든다.

다른 것:

| 차이 | 내용 | 관찰되나 |
|---|---|---|
| UPDATE 값의 출처 | `updateRow`는 보조 인덱스 값을 매개변수 `key`로 만든다. 나머지는 행의 PK로. `validateUpdate`가 두 PK의 **키** 바이트가 같음을 강제한다 | collation 있는 STRING PK처럼 키는 같고 값 인코딩은 다를 수 있는 경우에만 저장 바이트가 달라진다. `extractData`는 어느 쪽이든 같은 PK 키 바이트로 돌아가므로 조회 결과는 같다 |
| **NULL 규칙** | INSERT·UPDATE: 인코딩된 NULL 바이트를 그대로 찾으므로 **NULL = NULL** (두 번째 NULL은 `23505`). 백필: 키 컬럼 중 하나라도 NULL인 행은 검사에서 빼므로 **NULL ≠ NULL** | 관찰된다. 두 NULL 행 위에 unique 인덱스를 만들면 성공하고, 그 뒤 세 번째 NULL INSERT는 `23505`. 9절 1번 |
| 배치 안 중복 | `checkUniqueness`는 `claimedKeys`(바이트 집합)로, 백필은 정렬 후 이웃 비교로 찾는다 | 결과는 같다("같은 키 둘"이면 실패). 방식만 다르다 |
| 오류 `reason` | 백필만 `"Existing rows already violate uniqueness on this column set."` | 메시지만 다르다 |
| 키가 그대로인 UPDATE | 검사에서는 건너뛰지만, 쓰기에서는 `btree.update(oldKey, oldKey, value)`로 **다시 쓴다** | `TableTest`가 이 호출을 고정한다. #124가 건너뛰기로 바꿀 예정 |

### 2. 목표 구조

새 타입 두 개와 함수 하나. 이름은 가칭이다(9절 6번).

| 타입 (파일) | 책임 | B+tree를 아나 |
|---|---|---|
| `IndexEntry` (`database/SecondaryIndexLayout.kt`) | 보조 인덱스 레코드 하나 `(key: ByteArray, value: ByteArray)` | 아니오 |
| `SecondaryIndexLayout` (같은 파일) | **항목 모양의 유일한 주인.** 행 → 항목, 항목 → PK 바이트, 백필 항목 + 백필 UNIQUE 검사, 이 인덱스의 `23505` | 아니오 — 백필이 B+tree가 생기기 전에 쓰므로 |
| `uniqueViolation(...)` (같은 파일, 최상위 함수) | `23505` `TableException`을 만드는 유일한 곳. PK 검사도 이것을 쓴다 | 아니오 |
| `RowChange` (`database/SecondaryIndex.kt`) | UNIQUE 검사 입력 하나 `(before: Row?, after: Row)`. `before == null`이면 INSERT | 아니오 |
| `SecondaryIndex` (같은 파일) | `layout` + 그 B+tree. `Table`이 보조 인덱스에 하는 쓰기·UNIQUE 검사를 모두 맡는다 | 예 |

#### 2.1 공개 시그니처

```kotlin
class IndexEntry(val key: ByteArray, val value: ByteArray)

class SecondaryIndexLayout(
    val indexName: String,
    val isUnique: Boolean,
    val keyColumnNames: List<String>,
    private val keySerializer: KeySerializer<List<Any?>>,
    private val valueSerializer: ValueSerializer<List<Any?>>,
    private val primary: IndexHandle,          // PK 컬럼(값 만들기)과 PK 키 직렬화(다시 읽기)
) {
    fun entryOf(row: Row): IndexEntry
    fun primaryKeyBytesOf(entry: IndexEntry): ByteArray      // primary.btree.search에 바로 넣을 바이트
    fun entriesForBackfill(rows: List<Row>): List<IndexEntry> // unique면 백필 규칙으로 검사
    fun uniqueViolation(reason: String? = null): TableException
    companion object { fun of(handle: IndexHandle, primary: IndexHandle): SecondaryIndexLayout }
}

fun uniqueViolation(entityType: EntityType, indexName: String, tableName: String,
                    columnNames: List<String>, reason: String? = null): TableException

data class RowChange(val before: Row?, val after: Row)

class SecondaryIndex(val layout: SecondaryIndexLayout, private val btree: BTree) {
    fun insert(row: Row)
    fun delete(row: Row)
    fun replace(before: Row, after: Row)
    fun checkUnique(changes: List<RowChange>)
    companion object { fun of(handle: IndexHandle, primary: IndexHandle): SecondaryIndex }
}
```

설계 판단:
- **`primaryKeyBytesOf`는 값이 아니라 바이트를 돌려준다.** 호출자(`extractData`)가 원하는 것은 primary B+tree 검색 키다. #125의 non-unique 키는 그 바이트를 키 뒤에 그대로 품게 되므로 꺼내기만 하면 된다. 값으로 돌려주면 키를 다시 값으로 풀어야 하는데, collation 있는 STRING은 풀 수 없다(`IndexColumn.collation` KDoc).
- **layout과 B+tree를 나눈 이유는 백필 하나다.** `createIndex`는 #126 원칙(검사 → 쓰기)대로 카탈로그 행·B+tree를 만들기 **전에** 항목을 만들고 검사한다. 그때는 `IndexHandle`도 `IndexRow`도 없으므로, layout은 이름·컬럼·직렬화기만으로 만들 수 있어야 한다.
- **INSERT와 UPDATE의 UNIQUE 검사는 하나(`checkUnique`)로 합친다.** INSERT는 `before = null`인 변경 하나다. "키가 그대로면 건너뛰기"는 `before`가 있을 때만 적용되고, `claimedKeys`는 변경이 하나면 항상 통과하므로 INSERT 동작이 그대로다.
- **백필 검사는 합치지 않는다.** NULL 규칙이 다르기 때문이다(1.2). #135는 동작을 바꾸지 않으므로 `entriesForBackfill`이 자기 규칙을 가진다. 합칠지는 9절 1번.
- **범위 조회 경계(`serializeBound`)와 `selectByIndex`의 조회 키 직렬화는 옮기지 않는다.** 둘 다 "인덱스 컬럼 값의 앞부분 → 키 바이트"이고, #125 뒤에도 그대로다(3절). 항목 모양이 아니라 조회 경계의 일이다.
- **PK 인덱스는 이 구조에 넣지 않는다.** PK 쪽은 오류 만들기만 `uniqueViolation`을 같이 쓴다. PK 행 저장까지 묶는 일은 #114의 Table/DataBase 책임 분리에서 다룬다.

#### 2.2 누가 누구를 부르나 (구현 뒤)

```
Table.insertRow(row)
  NOT NULL 검사
  PK 검사: primaryTree.search → 있으면 uniqueViolation(PRIMARY_INDEX, …)
  secondaries.forEach { it.checkUnique(listOf(RowChange(null, row))) }
  primaryTree.insert
  secondaries.forEach { it.insert(row) }

Table.updateRow(key, newRow)
  validateUpdate → oldRow 읽기 (없으면 ROW_NOT_FOUND)
  secondaries.forEach { it.checkUnique(listOf(RowChange(oldRow, newRow))) }
  primaryTree.update
  secondaries.forEach { it.replace(oldRow, newRow) }

Table.updateWhere(...)
  수집 → assign → validateUpdate 전부
  secondaries.forEach { it.checkUnique(changes) }          // 배치 전체
  행마다 updateRow                                          // 지금처럼 그 안에서 한 번 더 검사

Table.deleteRow(key)
  oldRow 읽기 → secondaries.forEach { it.delete(oldRow) } → primaryTree.delete

Table.extractData(index, key, value)        // 보조 인덱스면
  primaryTree.search(secondary.layout.primaryKeyBytesOf(IndexEntry(key, value))) ?: CORRUPTED_INDEX
  (selectByRange는 커서의 (key, value)를, selectByIndex는 검색한 키 바이트와 결과 값을 넘긴다)

DataBase.createIndex(..., isPrimary = false, ...)
  기존 검사(이름·테이블·컬럼)
  layout = SecondaryIndexLayout(indexName, isUnique, keySchema 컬럼 이름, keySerializer, valueSerializer, primaryHandle)
  rows = primaryHandle.btree.traverse()를 Row로 (행 해석은 DataBase에 남는다)
  entries = layout.entriesForBackfill(rows)                 // 여기서 23505면 아무것도 안 썼다
  ── 여기부터 쓰기 ──
  getNextId → registerNewIndex → BTree → registerBTree → bumpVersion
  entries.forEach { index.insert(it.key, it.value) }
```

- 검사 순서는 지금과 같다: `checkUniqueness`는 "인덱스 바깥 루프, 변경 안쪽 루프"였고 `secondaries.forEach { checkUnique(changes) }`도 같다. 그래서 여러 인덱스가 동시에 위반되면 지금처럼 `secondaryIndexes` 순서로 첫 인덱스가 보고된다.
- `Table`이 `SecondaryIndex`를 어디서 만들지는 9절 4번.

### 3. #125가 이 구조에서 바꿀 곳

#125 확정 설계: non-unique 키 = (보조 컬럼…, PK…), 값 = 비움 / unique 키 = (보조 컬럼…), 값 = PK(지금 그대로) / unique의 NULL은 지금처럼 NULL끼리 같다 / `selectByIndex`는 unique 전용.

| 바꿀 곳 | 내용 |
|---|---|
| `SecondaryIndexLayout.entryOf` | non-unique면 키 = `keySerializer.serialize(보조 컬럼)` **뒤에** `primary.keySerializer.serialize(PK)`를 붙인다, 값 = 빈 배열. `MultiColumnKeySerializer`는 컬럼마다 인코딩해서 이어 붙일 뿐 머리말이 없으므로, 이어 붙인 결과는 "보조 컬럼 + PK 컬럼" 스키마로 한 번에 직렬화한 것과 바이트가 같다 |
| `SecondaryIndexLayout.primaryKeyBytesOf` | non-unique면 키에서 보조 컬럼 부분을 건너뛴 **나머지 바이트**를 돌려준다. 건너뛸 길이를 알려면 컬럼 단위로 읽어야 한다 → `MultiColumnKeySerializer`에 "앞 n개 컬럼이 몇 바이트인가" 도우미가 하나 필요하다(`BaseKeySerializer.unpackKeyItem`이 이미 소비 바이트 수를 돌려준다) |
| `Table.selectByIndex` | non-unique 인덱스면 거부(오류 코드는 #125에서 정한다) |
| 테스트 | `DataBaseTest`의 "non-unique 백필 500행" 테스트가 `selectByIndex`로 non-unique 인덱스를 읽는다 → `selectByPrefix`로 바꿔야 한다. #125 회귀 테스트 추가 |

바꾸지 않아도 되는 곳:
- `SecondaryIndex.insert/delete/replace`: 키가 행마다 유일해지므로 `delete(key)`가 정확히 그 행의 항목을 가리킨다. 코드는 그대로다.
- `SecondaryIndex.checkUnique`, `entriesForBackfill`: unique 인덱스만 검사하고, unique 항목 모양은 그대로다.
- `Table.insertRow/updateRow/updateWhere/deleteRow/deleteWhere`, `DataBase.createIndex`: layout/SecondaryIndex만 부르므로 그대로.
- `selectByRange`·`selectByPrefix`의 경계: 보조 컬럼 앞부분의 바이트는 저장 키의 앞부분과 같다. `serializeUpper(prefix)`는 그 앞부분을 가진 모든 키(PK 꼬리 포함) 뒤를 가리킨다(#41 prefix 규칙).
- 카탈로그의 인덱스 키 스키마(`IndexRow.keyColumns`): 이어 붙이기 방식이면 바꾸지 않아도 된다. 다만 **기존 DB 파일의 non-unique 인덱스는 PK 꼬리가 없으므로 비호환**이다(재생성 필요).

이어 붙이기 대신 카탈로그 키 스키마 자체를 (보조 + PK) 컬럼으로 바꾸는 길도 있다(#125 본문 1안). 그러면 `DataBase.loadIndex`/`createIndex`의 직렬화기 구성과 `CatalogMapper`까지 바뀌어 "한 곳"이 깨진다. 9절 5번.

`replace`에서 키가 그대로인 경우: #125 뒤에는 non-unique 키에 PK가 들어가므로 키가 같으면 정말 같은 항목이다. 그래서 `btree.update(key, key, 빈 값)`은 해가 없다(다른 행을 덮을 수 없다). 건너뛸지는 #124의 몫이다.

### 4. 세부 규칙

#### 4.1 UNIQUE 검사 (`SecondaryIndex.checkUnique`, INSERT·UPDATE)

| # | 규칙 | 지금 위치 | 특성 테스트 |
|---|---|---|---|
| U1 | non-unique 인덱스는 B+tree를 찾아보지도 않는다 | `insertRow`의 `isUnique &&`, `checkUniqueness`의 `continue` | `TableTest` "a table with a non-unique secondary index that already has that key", "a non-unique secondary index whose key changes on update" |
| U2 | INSERT: 새 키가 B+tree에 있으면 `23505` (`INDEX`, reason 없음) | `insertRow` | `SecondaryIndexCharacterizationTest` "a key a unique index already holds…" |
| U3 | UPDATE: 옛 키와 새 키의 **바이트**가 같으면 건너뛴다(자기 자신과 충돌하지 않음) | `checkUniqueness` | "unchanged keys still find the row…" |
| U4 | UPDATE: 바뀐 새 키가 B+tree에 있으면 `23505` | `checkUniqueness` | "moving to a unique key another row holds…" |
| U5 | 같은 배치 안에서 두 변경이 같은 새 키를 가지면 B+tree에 없어도 `23505` (`claimedKeys`) | `checkUniqueness` | "two rows given the same new unique key…", `TableTest` "updateWhere that would give two rows the same unique secondary key" |
| U6 | 배치의 맞바꾸기·밀기는 거부한다(쓰기 전 상태를 보므로). 보수적이지만 지금 동작이다 | `checkUniqueness` KDoc | "swapping two unique keys in one batch…" |
| U7 | NULL은 값처럼 인코딩되므로 NULL끼리 같다 (INSERT·UPDATE 모두) | 인코딩 결과 | "a second NULL in a unique column…", "setting a unique column to NULL while another row holds NULL…" |
| U8 | 모든 검사가 첫 쓰기 전에 끝난다. 위반이면 어느 인덱스에도 쓰지 않는다 | `insertRow`, `updateRow`, `updateWhere` | U2·U4·U5 테스트의 "실패 뒤 상태" 확인, `TableTest` "updateWhere where only the last row's new key is taken…" |
| U9 | 여러 인덱스가 위반되면 `secondaryIndexes` 순서의 첫 인덱스를 보고한다 | 루프 순서 | (테스트 없음. 순서는 `Map` 구현에 달려 있어 고정하지 않았다) |
| U10 | `updateWhere`는 배치 전체를 검사한 뒤, 행마다 `updateRow`가 그 한 행을 다시 검사한다 | `updateWhere` → `updateRow` | 동작 결과로는 구분되지 않는다 |

#### 4.2 백필 (`SecondaryIndexLayout.entriesForBackfill`)

| # | 규칙 | 특성 테스트 |
|---|---|---|
| B1 | 모든 기존 행의 항목을 만든다(non-unique는 중복 허용) | `DataBaseTest` "creating a non-unique secondary index on 'email' after the data already exists" |
| B2 | unique면 키 컬럼 중 **하나라도 NULL**인 행은 검사에서 뺀다(NULL ≠ NULL) | `DataBaseTest` "creating a UNIQUE secondary index on a nullable column where every existing row is NULL", 특성 "the backfill lets several NULLs into a unique index…" |
| B3 | 나머지 키 중 바이트가 같은 둘이 있으면 `23505`, reason = "Existing rows already violate…" | `DataBaseTest` "creating a UNIQUE secondary index on a column with duplicate existing values", 특성 "a failed unique backfill…" |
| B4 | 검사는 카탈로그 행·B+tree·id를 만들기 전. 실패하면 흔적 없음, 같은 이름 재사용 가능 | 같은 두 테스트 (`loadIndex` → `42704`, 같은 이름으로 다시 만들기) |
| B5 | 백필된 unique 인덱스는 이후 INSERT·UPDATE 검사에 그대로 쓰인다 | 특성 "a unique index built over existing rows…" |

#### 4.3 쓰기 (`SecondaryIndex.insert/delete/replace`)

| # | 규칙 | 특성 테스트 |
|---|---|---|
| W1 | INSERT: 키 = 인덱스 컬럼, 값 = PK (`valueSerializer`) | `TableTest` "the secondary index should store the primary key", 특성 "the row is found through…" |
| W2 | DELETE: 저장된 행에서 만든 키로 `btree.delete(key)` | `TableTest` "a table with a row to delete", 특성 "deleteRow removes the row…" |
| W3 | UPDATE, 키가 그대로: `btree.update(key, key, value)` (건너뛰지 않음) | `TableTest` "a table with a row whose secondary key stays the same after update" |
| W4 | UPDATE, 키가 바뀜: `delete(옛 키)` 다음 `insert(새 키, 값)` | `TableTest` "a table with a row whose secondary key changes after update", 특성 "a changed unique key moves the entry…" |
| W5 | PK 다시 읽기에서 primary에 없으면 `CORRUPTED_INDEX` (`Table.extractData`에 남는다) | `TableTest` "a prefix search whose secondary index points at a missing primary key" |

### 5. 테스트

| 파일 | 종류 | 지금 |
|---|---|---|
| `src/test/kotlin/database/SecondaryIndexCharacterizationTest.kt` | 특성 테스트 19개 — 실제 `DataBase`로 INSERT/UPDATE/DELETE/백필 뒤 조회와 `23505` 뒤 상태 | **통과**. 리팩토링 뒤에도 고치지 않고 통과해야 한다 |
| `src/test/kotlin/database/SecondaryIndexTest.kt` | 스텁 단위 테스트 — 함수별 기대 동작. 기대 바이트는 지금 `Table`/`createIndex`가 만드는 방식 그대로 | **`NotImplementedError`로 실패** |
| `TableTest`, `DataBaseTest`, `DuplicateKeyScanTest`, `DataBaseReopenTest`, `ExecutorErrorTest` | 이미 있는 테스트(4절 표에 이름) | 통과. 리팩토링 뒤에도 그대로 통과해야 한다 |

- 특성 테스트는 UPDATE·DELETE에 쓰는 non-unique 키를 항상 한 행만 갖게 했다. 같은 키 두 행에서 UPDATE·DELETE를 하면 #125 버그가 나므로, 그 결과를 기대값으로 고정하지 않는다.
- `TableTest`는 mock B+tree에 대한 호출을 고정한다. 리팩토링 뒤에도 같은 호출이 나가야 통과한다(W3가 대표적).

### 6. 바뀌지 않는 것

- 저장 바이트(키·값), SQLSTATE, 오류의 `entityType`/`entityName`/`columnNames`/`reason`.
- 검사 → 쓰기 순서, `ROW_NOT_FOUND` 처리, 잠금(`readLock`), 스냅샷 갱신(`checkSnapshot`).
- `CatalogManager`의 카탈로그 인덱스(자기 스키마, 별개).

### 7. 한계 (그대로 둔다)

- 쓰기 도중 실패(저장소 오류)나 다른 스레드의 끼어들기로 인한 불일치. WAL·행 잠금이 없다.
- non-unique 인덱스의 같은 키 행끼리 UPDATE·DELETE가 다른 행의 항목을 건드린다 — #125.

### 8. 작업 순서 (힌트 파일의 task와 같다)

1. `uniqueViolation` 최상위 함수와 `SecondaryIndexLayout.uniqueViolation`.
2. `SecondaryIndexLayout.entryOf`, `primaryKeyBytesOf`, `of`.
3. `SecondaryIndexLayout.entriesForBackfill`.
4. `SecondaryIndex` 쓰기(`insert`, `delete`, `replace`, `of`).
5. `SecondaryIndex.checkUnique`.
6. `Table` 연결: `insertRow`, `updateRow`, `updateWhere`, `deleteRow`, `extractData`; `checkUniqueness` 지우기.
7. `DataBase.createIndex` 연결.
8. 정리: 옛 KDoc(`Table` 클래스·`insertRow`·`updateRow`의 "valueSerializer" 설명) 옮기기, `./gradlew check`.

### 9. 오너가 정할 것

| # | 질문 | 선택지 | 내 추천 |
|---|---|---|---|
| 1 | **NULL 규칙이 두 개다.** INSERT·UPDATE는 NULL = NULL, 백필은 NULL ≠ NULL. 두 NULL 행 위에 unique 인덱스를 만들 수 있지만, 그 뒤 NULL INSERT는 실패한다. #125 설계 메모의 "unique NULL은 지금처럼 NULL끼리 같다"는 INSERT·UPDATE 쪽만 맞다 | (a) #135는 그대로 두고 별도 이슈로 통일 (b) #135에서 백필을 NULL = NULL로 바꿈(동작 변경, `DataBaseTest` all-NULL 테스트가 바뀐다) (c) INSERT·UPDATE를 NULL ≠ NULL로 바꿈(SQL 표준 쪽) | (a). #135는 동작을 바꾸지 않는 이슈다. 통일 방향은 #125 설계("NULL끼리 같다")를 따르면 (b) |
| 2 | `replace(before, after)`의 새 값을 무엇으로 만드나 | (a) `after`의 PK (`entryOf(after)`) (b) 매개변수 `key`를 따로 넘김 | (a). 관찰되는 차이가 없고(1.2), 시그니처가 단순하다. #124의 "key로 행 찾기"와도 충돌하지 않는다(행 찾기는 `Table`에 남는다) |
| 3 | 키가 그대로인 UPDATE에서 `btree.update`를 계속 부르나 | (a) 그대로(지금, `TableTest` W3) (b) 건너뜀(#124 1번) | #135는 (a). #124에서 `SecondaryIndex.replace` 한 곳만 바꾸면 된다 |
| 4 | `Table`이 `SecondaryIndex`를 어디서 만드나 | (a) `TableSnapshot`에 `val secondaries by lazy { … }` (b) 연산마다 `secondaryIndexes.map { SecondaryIndex.of(it, primary) }` (c) `DataBase.snapshotOf`가 만들어 넣음 | (a). 스냅샷은 통째로 바뀌므로 인덱스 목록과 항상 맞고, 연산마다 다시 만들지 않는다. (c)는 `TableSnapshot` 생성자와 테스트 도우미가 바뀐다 |
| 5 | #125의 non-unique 키를 어떻게 만드나 | (a) layout 안에서 보조 키 바이트 + PK 키 바이트 이어 붙이기 (b) 카탈로그 키 스키마를 (보조 + PK) 컬럼으로 | (a). 바뀌는 곳이 layout(+직렬화기 도우미 하나)에 머문다. (b)는 `loadIndex`/`createIndex`/카탈로그까지 바뀐다 |
| 6 | 이름 | `SecondaryIndexLayout`/`SecondaryIndex`/`IndexEntry`/`RowChange` 대신 `IndexEntryBuilder`/`IndexWriter`(이슈 본문 예) 등 | 가칭 그대로. "모양"과 "모양 + 트리"가 이름에서 갈리면 된다 |
| 7 | `IndexEntry`를 `data class`로 할까 | `ByteArray`는 참조 비교라 `data class`의 `equals`가 쓸모없다 | 일반 `class`(스텁 그대로). 비교가 필요하면 `contentEquals` |
| 8 | 파일 위치 | `database` 패키지(스텁) / 새 `database.index` 패키지 / `schema`의 `IndexHandle` 옆 | `database`. `Table`과 `DataBase`만 쓰고, `TableException`을 던진다 |
