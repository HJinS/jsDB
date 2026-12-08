# BUG-047 Table이 루트 변경·DROP·스키마 변경을 모름

- **커밋:** `f3d23b7` (PR #93)
- **날짜:** 2026-11-30
- **컴포넌트:** `DataBase.kt`, `SchemaRegistry.kt`(신규), `Table.kt`, `BTree.kt` — `rootPageId`; `FreeSpaceManager.kt` — `addFreePageID`
- **상태:** 수정 완료
- **이슈:** #90

## 증상

미리 받아 둔 `Table` 객체가 그 뒤의 변경을 몰랐다.

- **루트 변경:** 한 `Table`로 3000행을 넣어도, 다른 `Table`은 한 행도 찾지 못했다. 그 `Table`로 insert하면 루트를 새로 만들어 한 인덱스가 트리 두 개로 갈라졌다.
- **DROP:** DROP TABLE/INDEX 뒤 오래된 `Table`이 해제된 페이지를 읽거나 썼다. 해제된 페이지가 디스크에서 여전히 정상 노드처럼 보여 에러 없이 버려진 데이터를 읽었다.
- **스키마 변경:** createIndex 뒤 insert가 새 인덱스에 들어가지 않았고, add/dropColumn 뒤에는 옛 행 스키마로 읽었다.

## 원인

`loadIndex`가 부를 때마다 새 `BTree`를 만들고, 그 시점의 루트 페이지 번호를 객체 안에 복사해 두었다. 같은 인덱스를 가리키는 `BTree`가 여러 개였고, 서로의 변경을 몰랐다.

## 수정

- **`SchemaRegistry`:** `DataBase`가 메모리에 두는 캐시다(기준은 카탈로그).
  - 인덱스 id별 `BTree` 하나: `loadIndex`가 같은 객체를 돌려준다.
  - 테이블 id별 스키마 버전: createIndex, dropIndex, addColumn, dropColumn이 올리고 DROP TABLE이 지운다.
- **`BTree.rootPageId`:** 여러 스레드가 같은 `BTree`를 보므로 `@Volatile`.
- **`Table`:** 스키마·인덱스·버전을 `TableSnapshot` 하나로 묶어 통째로 교체한다. 모든 연산이 `readLock` 안에서 버전을 먼저 확인해, DROP됐으면 `UNDEFINED_TABLE`, 바뀌었으면 다시 읽고 진행한다. DDL은 같은 잠금의 쓰기 쪽을 잡는다.
- **해제한 페이지를 `EMPTY`로 표시:** 막지 못한 경로가 있어도 버려진 노드를 조용히 읽지 않고 `INVALID_PAGE_TYPE`으로 드러나게 하는 안전장치다.

## 테스트

- `StaleTableTest`: 변경 전에 받은 `Table`을 변경 뒤에 쓴다. 루트 split, 두 `Table`의 동시 insert, DROP 뒤 `UNDEFINED_TABLE`과 같은 이름의 새 테이블, 인덱스·컬럼 변경.
- `FreedPageTypeTest`: 해제한 페이지를 옛 번호로 읽으면 `INVALID_PAGE_TYPE`, 다시 받은 페이지는 요청한 타입.

## 남은 사항

- #92: 한 `BTree` 안에서 루트가 split되는 순간 옛 루트 번호로 내려간 읽기·쓰기. → BUG-051(#92)에서 해결.

## 관련

- BUG-034: `rootPageId` 영속화
