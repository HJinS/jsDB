# jsDB

디스크 기반 스토리지 엔진과 SQL 실행 엔진을 처음부터 직접 구현해보는 학습용 데이터베이스 프로젝트입니다.

## Stack

Kotlin 2.4 · JDK 25 · Gradle 9 · Kotest / MockK / JUnit5 · Kover · Log4j2

## Status

| Layer | 컴포넌트 | 상태 | 문서 |
|---|---|---|---|
| Disk I/O | `DiskManager` | 완료 | [DiskManager](./docs/disk/disk-manager.md) |
| Buffer Pool | `BufferPoolManager`, `Frame`, `FrameNodePolicy` / `GenerationalList` (Midpoint LRU) | 완료 | [Buffer Pool](./docs/buffer-pool/buffer-pool-manager.md) |
| Page | `SlottedPage`, `FreeSpaceManager` | 완료 | |
| Storage | `StorageManager` (page 할당/조회/삭제, free list 연동), `MetaPageManager` | 완료 | |
| Index | `BTree` (disk-based, Latch Crabbing: `LockManager` / `PageLock`). split·merge·redistribute는 키 개수와 함께 바이트 크기도 확인 | 완료 | [latch crabbing](./docs/index/btree-latch-crabbing.md) |
| Index (scan) | `Cursor`, 범위 검색 / prefix 검색 (`BTree.search(key, direction, boundGiven)`) | 완료 | [range scan 설계](./docs/index/range-scan-design.md) |
| Index (in-memory) | `index/btree/inMemory/*` | 완료 (page 기반 구현 이전 버전, 참고용) | |
| Encoding | `index/serializer/*` (byte-comparable 복합 키, ASC/DESC, NULL, `serializeUpper`), `BinaryRowSerializer` | 완료 | [encoding](./docs/encoding/key-value-encoding.md), [KEY-ENCODING-STORY](./history/KEY-ENCODING-STORY.md) |
| Catalog | `CatalogManager` (table / index / column 시스템 카탈로그) | 완료 | |
| Table / DataBase | `DataBase` (create/load/drop table, create/drop index, add/drop column), `Table` (insert / select / update / delete, `selectByRange`, `selectByPrefix`, `updateWhere`, `deleteWhere`) | 완료 | |
| Concurrency | 같은 테이블의 `Table` 객체들이 한 `BTree`를 공유하고, DROP·스키마 변경을 알아챔 (`SchemaRegistry`, [#42](https://github.com/HJinS/jsDB/issues/42), [#90](https://github.com/HJinS/jsDB/issues/90)) | 완료 | |
| Config | `SimpleConfig`, `ConfigLoader`, `IndexConfig` | 완료 | |
| SQL | Lexer / Parser (`sql/lexer`, `sql/parser`, AST `sql/ast`) | 완료 | |
| SQL | Binder (`sql/expr`: 식을 테이블 스키마에 바인딩, 타입 규칙, 3값 논리) | 완료 | |
| SQL | Planner (`sql/planner`: 인덱스 선택, `IndexScan` / `FullScan` → `Filter` → `Sort` → `Limit`) | 완료 | |
| SQL | Executor (Plan 실행) | 예정 — 지금은 테스트(`PlanExecutionTest`)에서만 실행 | |
| Runtime | End-to-end 실행 (SQL → 결과) | 예정 — 현재 `Main.kt`는 placeholder | |

## 범위

- **포함**: 스토리지 엔진(page / buffer pool / B+Tree), 시스템 카탈로그, 테이블·인덱스 API, SQL 파서와 실행기.
- **제외 (현재 계획에 없음)**: 트랜잭션, WAL, crash recovery, checkpoint.
  - 따라서 비정상 종료 시의 일관성은 보장하지 않습니다.

## 알려진 한계

- 정상 종료(`DataBase.close()`)는 dirty page를 flush하고, 다시 열었을 때 데이터가 남는지 테스트합니다(`DataBaseReopenTest`). 비정상 종료는 위 "범위"대로 보장하지 않습니다.
- 인덱스 하나로 좁힐 수 있는 조건은 "equality 컬럼들 + range 컬럼 최대 1개"입니다. 나머지 조건은 Planner가 `Filter`로, 인덱스 순서로 나오지 않는 `ORDER BY`(컬럼마다 방향이 섞인 경우 포함)는 `Sort`로 처리합니다.
- **레코드 크기 상한:** 인덱스 레코드 하나는 페이지에서 레코드가 쓸 수 있는 공간의 1/3까지입니다(4 KB 페이지에서 1346바이트, 슬롯 포함). 넘으면 `RECORD_TOO_LARGE`로 거부합니다. overflow 페이지는 없습니다([#96](https://github.com/HJinS/jsDB/issues/96)).
- **B-tree 높이는 줄지 않습니다:** 루트 페이지를 지우지 않으므로, 키를 거의 다 지워도 가장 높았을 때의 높이가 남습니다([#99](https://github.com/HJinS/jsDB/issues/99)).
- **알려진 동시성 버그:**
  - 루트가 split되는 순간 옛 루트 번호로 내려간 읽기·쓰기가 키를 놓칠 수 있습니다([#92](https://github.com/HJinS/jsDB/issues/92)).
  - merge가 지우는 페이지를 다른 스레드가 pin하고 있으면 드물게 `PAGE_IN_USE`가 납니다([#95](https://github.com/HJinS/jsDB/issues/95)).
- `CatalogManager.getIndexes`는 index catalog 전체를 훑습니다.

## 참고

- [docs 모음](./docs)
- [버그 히스토리](./history/bugs): 개발 중 만난 버그의 원인과 수정 기록

## 실행 / 테스트

```bash
./gradlew test               # Kotest + MockK 기반 단위 테스트
./gradlew koverHtmlReport     # 커버리지 리포트 (build/reports/kover)
./gradlew check              # 테스트 + 린트(ktlint, detekt)
./gradlew ktlintFormat       # 포맷 자동 수정
```

린트 규칙은 에디터가 아니라 프로젝트 파일에 있습니다.
- **ktlint (포맷)**: [`.editorconfig`](./.editorconfig). `intellij_idea` 스타일, 최대 줄 길이 120, 여러 줄 목록의 trailing comma, 와일드카드 import 금지.
- **detekt (코드 품질)**: [`config/detekt/detekt.yml`](./config/detekt/detekt.yml)에 기본 규칙과 다른 점만 둡니다. 기존 위반은 [`config/detekt/baseline.xml`](./config/detekt/baseline.xml)에 기록돼 있어 새 위반만 빌드를 막습니다. 리팩터링으로 고친 위반은 `./gradlew detektBaseline`으로 baseline에서 빼 주세요.

SQL은 파싱·바인딩·Plan 생성까지 있고, Plan을 실행해 결과를 돌려주는 엔드투엔드 경로는 아직 없습니다. `Main.kt`는 placeholder 상태입니다.
