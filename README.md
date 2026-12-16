<div align="center">

# jsDB

**디스크 기반 스토리지 엔진과 SQL 엔진을 처음부터 직접 만들어 보는 학습용 데이터베이스**

[English](./README.en.md) · **한국어**

[![CI](https://github.com/HJinS/jsDB/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/HJinS/jsDB/actions/workflows/ci.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-2.4-7F52FF?logo=kotlin&logoColor=white)
![JDK](https://img.shields.io/badge/JDK-25-ED8B00?logo=openjdk&logoColor=white)
![Gradle](https://img.shields.io/badge/Gradle-9-02303A?logo=gradle&logoColor=white)

</div>

페이지, 버퍼 풀, B+Tree 인덱스, 시스템 카탈로그, SQL 파서·플래너까지 외부 DB 라이브러리 없이 구현합니다.
설계를 정할 때마다 MySQL(InnoDB)·PostgreSQL·SQLite가 같은 문제를 어떻게 푸는지 비교하고, 그 근거를 [문서](./docs)로 남깁니다.
개발 중 만난 버그 50건은 원인과 수정 과정을 [버그 히스토리](./history/bugs)에 기록했습니다.

## 목차

- [핵심 구현](#핵심-구현)
- [아키텍처](#아키텍처)
- [진행 상황](#진행-상황)
- [남은 작업](#남은-작업)
- [범위와 알려진 한계](#범위와-알려진-한계)
- [시작하기](#시작하기)
- [프로젝트 구조](#프로젝트-구조)
- [문서](#문서)

## 핵심 구현

| 주제 | 내용 | 문서 |
|---|---|---|
| **B+Tree 동시성** | Latch Crabbing. 쓰기는 자식이 안전하면 조상 잠금을 풉니다. 쓰기는 형제 리프 잠금을 기다리지 않고 시도만 하며(반대 방향으로 도는 `Cursor`와의 교착 방지), 재조정은 위쪽 잠금을 다시 잡지 않습니다. 루트는 잠근 뒤 그대로인지 다시 확인하고, 빈 트리의 첫 루트는 compare-and-set으로 한 번만 만듭니다. split·merge·redistribute는 키 개수와 바이트 크기를 함께 확인합니다. | [latch crabbing](./docs/index/btree-latch-crabbing.md) |
| **키 인코딩** | 복합 키를 `memcmp`로 비교할 수 있는 바이트로 인코딩합니다(InnoDB 방식). ASC/DESC, NULL 정렬 위치가 인코딩 단계에서 끝나서 B+Tree는 바이트만 비교합니다. | [encoding](./docs/encoding/key-value-encoding.md), [KEY-ENCODING-STORY](./history/KEY-ENCODING-STORY.md) |
| **범위 / prefix 검색** | 범위 검색과 prefix 검색을 같은 "정렬된 바이트 구간"으로 다룹니다. 양방향 `Cursor`가 리프의 형제 링크를 따라 이동합니다. | [range scan](./docs/index/range-scan-design.md) |
| **버퍼 풀** | InnoDB의 Midpoint Insertion LRU(young/old 구간)로 풀스캔이 캐시를 오염시키는 걸 막습니다. 전역 latch 하나와 프레임별 읽기·쓰기 잠금으로 페이지 단위 동시 접근을 허용합니다. | [buffer pool](./docs/buffer-pool/buffer-pool-manager.md) |
| **디스크 I/O** | `MappedByteBuffer`의 2 GB 제한과 스레드 안전성 문제를 피하려고 `FileChannel` + direct buffer를 씁니다. 0번 페이지는 meta 페이지입니다. | [disk manager](./docs/disk/disk-manager.md) |
| **SQL** | Lexer / Parser를 파서 생성기 없이 직접 작성했습니다. Binder는 3값 논리(`TRUE`/`FALSE`/`UNKNOWN`)를 따르고, Planner는 조건에 맞는 인덱스를 고릅니다. | |

## 아키텍처

```mermaid
flowchart TD
    sql(["SQL 문자열"]) --> lexer["Lexer / Parser<br/>sql/lexer, sql/parser"]
    lexer --> binder["Binder<br/>sql/expr"]
    binder --> planner["Planner<br/>sql/planner"]
    planner -.->|"예정 #56"| executor["Executor"]
    executor -.-> db

    db["DataBase / Table<br/>database"] --> catalog["CatalogManager<br/>catalog"]
    db --> btree
    catalog --> btree["BTree · Cursor<br/>index/btree"]
    btree --> storage["StorageManager<br/>페이지 할당 · free list"]
    storage --> bpm["BufferPoolManager<br/>Midpoint LRU"]
    bpm --> disk["DiskManager<br/>FileChannel"]
    disk --> file[("DB 파일")]
```

점선은 아직 없는 경로입니다. 지금은 `PlanExecutionTest`가 Plan을 직접 실행해 검증합니다.

## 진행 상황

| 레이어 | 컴포넌트 | 상태 |
|---|---|---|
| Disk I/O | `DiskManager` | ✅ |
| Buffer Pool | `BufferPoolManager`, `Frame`, `FrameNodePolicy` / `GenerationalList` (Midpoint LRU) | ✅ |
| Page | `SlottedPage`, `FreeSpaceManager` | ✅ |
| Storage | `StorageManager` (페이지 할당·조회·삭제, free list 연동), `MetaPageManager` | ✅ |
| Index | `BTree` (디스크 기반, `LockManager` / `PageLock`), `Cursor` (범위·prefix 검색) | ✅ |
| Index (in-memory) | `index/btree/inMemory/*` — 페이지 기반 구현 이전 버전, 참고용 | ✅ |
| Encoding | `index/serializer/*` (byte-comparable 복합 키, ASC/DESC, NULL), `BinaryRowSerializer` | ✅ |
| Catalog | `CatalogManager` (table / index / column 시스템 카탈로그) | ✅ |
| Table / DataBase | `DataBase` (테이블·인덱스 생성/삭제, 컬럼 추가/삭제), `Table` (insert / select / update / delete, `selectByRange`, `selectByPrefix`, `updateWhere`, `deleteWhere`) | ✅ |
| Concurrency | 같은 테이블의 `Table` 객체들이 한 `BTree`를 공유하고, DROP·스키마 변경을 알아챔 (`SchemaRegistry`, [#42](https://github.com/HJinS/jsDB/issues/42), [#90](https://github.com/HJinS/jsDB/issues/90)) | ✅ |
| Config | `SimpleConfig`, `ConfigLoader`, `IndexConfig` | ✅ |
| SQL | Lexer / Parser / AST | ✅ |
| SQL | Binder (스키마 바인딩, 타입 규칙, 3값 논리) | ✅ |
| SQL | Planner (인덱스 선택, `IndexScan` / `FullScan` → `Filter` → `Sort` → `Limit`) | ✅ |
| SQL | Executor (Plan 실행, 결과 모델) | 🚧 [#56](https://github.com/HJinS/jsDB/issues/56) |
| Runtime | TCP 서버 / CLI 클라이언트 (SQL → 결과) | 🚧 [#67](https://github.com/HJinS/jsDB/issues/67), [#68](https://github.com/HJinS/jsDB/issues/68) |

<details>
<summary><b>파싱할 수 있는 SQL</b></summary>

| 분류 | 문장 |
|---|---|
| DDL | `CREATE TABLE` (컬럼 `NOT NULL` / `PRIMARY KEY`, 테이블 단위 `PRIMARY KEY (…)`), `CREATE [UNIQUE] INDEX … (col [ASC\|DESC], …)`, `DROP TABLE`, `DROP INDEX`, `ALTER TABLE … ADD / DROP COLUMN` |
| DML | `INSERT` (여러 행), `UPDATE … SET … [WHERE]`, `DELETE … [WHERE]` |
| 조회 | `SELECT … FROM <테이블 하나> [WHERE] [ORDER BY … ASC\|DESC] [LIMIT] [OFFSET]` — JOIN은 없습니다 |

</details>

## 남은 작업

| 이슈 | 내용 |
|---|---|
| [#56](https://github.com/HJinS/jsDB/issues/56) | Executor + 결과 모델 (`ResultSet`, 영향받은 행 수), 엔진 예외 → SQLSTATE 매핑 |
| [#67](https://github.com/HJinS/jsDB/issues/67) | TCP 서버: Executor를 감싸 SQL 요청을 받고 결과를 돌려줌 |
| [#68](https://github.com/HJinS/jsDB/issues/68) | CLI 클라이언트: 터미널 REPL, 결과를 표로 출력 |
| [#70](https://github.com/HJinS/jsDB/issues/70) | `Table` / `DataBase` 통합 테스트: 실제 `BTree`·`Cursor`·잠금으로 검증 |
| [#106](https://github.com/HJinS/jsDB/issues/106) | 버그: 해제된 페이지를 다시 받을 때 낡은 pin이 남아 있으면 `newPage`가 `PAGE_IN_USE`를 던지고, split 중이면 레코드가 사라질 수 있음 |

## 범위와 알려진 한계

**범위**

- **포함**: 스토리지 엔진(page / buffer pool / B+Tree), 시스템 카탈로그, 테이블·인덱스 API, SQL 파서와 실행기.
- **제외 (현재 계획에 없음)**: 트랜잭션, WAL, crash recovery, checkpoint. 따라서 비정상 종료 시의 일관성은 보장하지 않습니다.

**알려진 한계**

- **종료와 재시작:** 정상 종료(`DataBase.close()`)는 dirty page를 flush하고, 다시 열었을 때 데이터가 남는지 테스트합니다(`DataBaseReopenTest`). 비정상 종료는 위 범위대로 보장하지 않습니다.
- **인덱스 선택:** 인덱스 하나로 좁힐 수 있는 조건은 "equality 컬럼들 + range 컬럼 최대 1개"입니다. 나머지 조건은 Planner가 `Filter`로, 인덱스 순서로 나오지 않는 `ORDER BY`(컬럼마다 방향이 섞인 경우 포함)는 `Sort`로 처리합니다.
- **레코드 크기 상한:** 인덱스 레코드 하나는 페이지에서 레코드가 쓸 수 있는 공간의 1/3까지입니다(4 KB 페이지에서 1346바이트, 슬롯 포함). 넘으면 `RECORD_TOO_LARGE`로 거부합니다. overflow 페이지는 없습니다([#96](https://github.com/HJinS/jsDB/issues/96)).
- **B-tree 높이는 줄지 않습니다:** 루트 페이지를 지우지 않으므로, 키를 거의 다 지워도 가장 높았을 때의 높이가 남습니다([#99](https://github.com/HJinS/jsDB/issues/99)).
- **알려진 동시성 버그:** [#106](https://github.com/HJinS/jsDB/issues/106) (위 [남은 작업](#남은-작업) 참고).
- **카탈로그 조회:** `CatalogManager.getIndexes`는 index catalog 전체를 훑습니다.

## 시작하기

**요구 사항:** JDK 25. [SDKMAN!](https://sdkman.io)을 쓰면 [`.sdkmanrc`](./.sdkmanrc)로 JDK와 Gradle 버전을 맞출 수 있습니다(`sdk env`). Gradle은 wrapper(`./gradlew`)를 쓰면 따로 설치하지 않아도 됩니다.

```bash
./gradlew test               # Kotest + MockK 테스트
./gradlew koverHtmlReport    # 커버리지 리포트 (build/reports/kover)
./gradlew check              # 테스트 + 린트(ktlint, detekt)
./gradlew ktlintFormat       # 포맷 자동 수정
```

SQL은 파싱·바인딩·Plan 생성까지 있고, SQL 문자열을 넣어 결과를 받는 경로는 아직 없습니다([#56](https://github.com/HJinS/jsDB/issues/56)). `Main.kt`는 placeholder 상태입니다.

<details>
<summary><b>린트 규칙</b></summary>

린트 규칙은 에디터가 아니라 프로젝트 파일에 있습니다.

- **ktlint (포맷)**: [`.editorconfig`](./.editorconfig). `intellij_idea` 스타일, 최대 줄 길이 120, 여러 줄 목록의 trailing comma, 와일드카드 import 금지.
- **detekt (코드 품질)**: [`config/detekt/detekt.yml`](./config/detekt/detekt.yml)에 기본 규칙과 다른 점만 둡니다. 기존 위반은 [`config/detekt/baseline.xml`](./config/detekt/baseline.xml)에 기록돼 있어 새 위반만 빌드를 막습니다. 리팩터링으로 고친 위반은 `./gradlew detektBaseline`으로 baseline에서 빼 주세요.

</details>

## 프로젝트 구조

```text
src/main/kotlin
├── storageEngine/      DiskManager, BufferPoolManager, StorageManager, FreeSpaceManager, MetaPageManager
│   ├── page/           SlottedPage, Frame, PageLock
│   └── lru/            Midpoint LRU (GenerationalList, FrameNodePolicy)
├── index/
│   ├── btree/          디스크 기반 BTree, Cursor, LockManager, 노드 (inMemory/는 이전 버전)
│   ├── serializer/     byte-comparable 키 인코딩, BinaryRowSerializer
│   └── comparator/     키 비교
├── catalog/            시스템 카탈로그 (table / index / column)
├── database/           DataBase, Table, SchemaRegistry
├── schema/             Row, RowSchema, 인덱스 키 스키마 등 데이터 모델
├── sql/
│   ├── lexer/ parser/ ast/   SQL → AST
│   ├── expr/           Binder, 타입 규칙, 3값 논리
│   └── planner/        인덱스 선택, Plan 트리
├── config/             설정 로딩 (Hoplite)
├── exception/ util/    예외 계층, 에러 코드 (SQLSTATE 형식)
└── Main.kt             placeholder
```

## 문서

| 문서 | 내용 |
|---|---|
| [DiskManager](./docs/disk/disk-manager.md) | 페이지 I/O, `FileChannel` vs mmap 비교 |
| [Buffer Pool](./docs/buffer-pool/buffer-pool-manager.md) | InnoDB / PostgreSQL / SQLite 버퍼 풀 비교, 잠금·LRU·pin 설계 |
| [Latch Crabbing](./docs/index/btree-latch-crabbing.md) | B+Tree 동시성 설계와 결정 근거 |
| [Range Scan](./docs/index/range-scan-design.md) | 범위·prefix 검색, 경계 계산, `Cursor` 설계 |
| [Key/Value Encoding](./docs/encoding/key-value-encoding.md) | byte-comparable 인코딩 설계 |
| [KEY-ENCODING-STORY](./history/KEY-ENCODING-STORY.md) | 인코딩을 고치며 만난 문제 4가지 |
| [참고 자료](./docs/ref) | MySQL / PostgreSQL / SQLite 내부 구조 정리 (page, LRU, 잠금, latch crabbing, encoding) |
| [버그 히스토리](./history/bugs) | 개발 중 만난 버그 50건의 원인과 수정 기록 |

문서는 한국어로 작성되어 있습니다.
