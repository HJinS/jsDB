<div align="center">

# jsDB

**A learning database that builds a disk-based storage engine and a SQL engine from scratch**

**English** · [한국어](./README.md)

[![CI](https://github.com/HJinS/jsDB/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/HJinS/jsDB/actions/workflows/ci.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-2.4-7F52FF?logo=kotlin&logoColor=white)
![JDK](https://img.shields.io/badge/JDK-25-ED8B00?logo=openjdk&logoColor=white)
![Gradle](https://img.shields.io/badge/Gradle-9-02303A?logo=gradle&logoColor=white)

</div>

Pages, the buffer pool, the B+Tree index, the system catalog, and the SQL parser and planner are all implemented without any external database library.
Each design decision starts by comparing how MySQL (InnoDB), PostgreSQL, and SQLite solve the same problem, and the reasoning is written up in the [docs](./docs).
The 50 bugs found during development are recorded, with their causes and fixes, in the [bug history](./history/bugs).

> The design docs and bug history are written in Korean.

## Contents

- [Highlights](#highlights)
- [Architecture](#architecture)
- [Status](#status)
- [Roadmap](#roadmap)
- [Scope and known limitations](#scope-and-known-limitations)
- [Getting started](#getting-started)
- [Project layout](#project-layout)
- [Docs](#docs)

## Highlights

| Topic | What it does | Docs |
|---|---|---|
| **B+Tree concurrency** | Latch crabbing: a writer releases its ancestors once the child is safe. Writers only *try* to latch a sibling leaf instead of waiting (this avoids deadlock with a `Cursor` moving the other way), and rebalancing never re-latches upward. The root is checked again after it is latched, and an empty tree's first root is set only once, by compare-and-set. Split, merge, and redistribute check byte size as well as key count. | [latch crabbing](./docs/index/btree-latch-crabbing.md) |
| **Key encoding** | Composite keys are encoded into bytes that compare correctly with `memcmp` (as InnoDB does). ASC/DESC and NULL ordering are settled during encoding, so the B+Tree only compares bytes. | [encoding](./docs/encoding/key-value-encoding.md), [KEY-ENCODING-STORY](./history/KEY-ENCODING-STORY.md) |
| **Range / prefix scans** | Range and prefix scans are the same thing: an interval of sorted bytes. A bidirectional `Cursor` walks the leaf sibling links. | [range scan](./docs/index/range-scan-design.md) |
| **Buffer pool** | InnoDB-style midpoint insertion LRU (young/old regions) keeps full scans from flushing the cache. One global latch plus a read-write latch per frame allows concurrent access at page granularity. | [buffer pool](./docs/buffer-pool/buffer-pool-manager.md) |
| **Disk I/O** | Uses `FileChannel` with direct buffers, avoiding the 2 GB limit and thread-safety problems of `MappedByteBuffer`. Page 0 is the meta page. | [disk manager](./docs/disk/disk-manager.md) |
| **SQL** | Hand-written lexer and parser (no parser generator). The binder follows three-valued logic (`TRUE`/`FALSE`/`UNKNOWN`), and the planner picks an index that matches the conditions. | |

## Architecture

```mermaid
flowchart TD
    sql(["SQL string"]) --> lexer["Lexer / Parser<br/>sql/lexer, sql/parser"]
    lexer --> binder["Binder<br/>sql/expr"]
    binder --> planner["Planner<br/>sql/planner"]
    planner -.->|"planned #56"| executor["Executor"]
    executor -.-> db

    db["DataBase / Table<br/>database"] --> catalog["CatalogManager<br/>catalog"]
    db --> btree
    catalog --> btree["BTree · Cursor<br/>index/btree"]
    btree --> storage["StorageManager<br/>page allocation · free list"]
    storage --> bpm["BufferPoolManager<br/>midpoint LRU"]
    bpm --> disk["DiskManager<br/>FileChannel"]
    disk --> file[("DB file")]
```

Dashed arrows are paths that don't exist yet. For now, `PlanExecutionTest` runs plans directly to verify them.

## Status

| Layer | Components | Status |
|---|---|---|
| Disk I/O | `DiskManager` | ✅ |
| Buffer Pool | `BufferPoolManager`, `Frame`, `FrameNodePolicy` / `GenerationalList` (midpoint LRU) | ✅ |
| Page | `SlottedPage`, `FreeSpaceManager` | ✅ |
| Storage | `StorageManager` (allocate / fetch / delete pages, free list), `MetaPageManager` | ✅ |
| Index | `BTree` (disk-based, `LockManager` / `PageLock`), `Cursor` (range and prefix scans) | ✅ |
| Index (in-memory) | `index/btree/inMemory/*` — the earlier, pre-page-based version, kept for reference | ✅ |
| Encoding | `index/serializer/*` (byte-comparable composite keys, ASC/DESC, NULL), `BinaryRowSerializer` | ✅ |
| Catalog | `CatalogManager` (table / index / column system catalogs) | ✅ |
| Table / DataBase | `DataBase` (create/drop tables and indexes, add/drop columns), `Table` (insert / select / update / delete, `selectByRange`, `selectByPrefix`, `updateWhere`, `deleteWhere`) | ✅ |
| Concurrency | `Table` objects for the same table share one `BTree` and notice DROP and schema changes (`SchemaRegistry`, [#42](https://github.com/HJinS/jsDB/issues/42), [#90](https://github.com/HJinS/jsDB/issues/90)) | ✅ |
| Config | `SimpleConfig`, `ConfigLoader`, `IndexConfig` | ✅ |
| SQL | Lexer / Parser / AST | ✅ |
| SQL | Binder (schema binding, type rules, three-valued logic) | ✅ |
| SQL | Planner (index selection, `IndexScan` / `FullScan` → `Filter` → `Sort` → `Limit`) | ✅ |
| SQL | Executor (run plans, result model) | 🚧 [#56](https://github.com/HJinS/jsDB/issues/56) |
| Runtime | TCP server / CLI client (SQL in, results out) | 🚧 [#67](https://github.com/HJinS/jsDB/issues/67), [#68](https://github.com/HJinS/jsDB/issues/68) |

<details>
<summary><b>SQL the parser accepts</b></summary>

| Kind | Statements |
|---|---|
| DDL | `CREATE TABLE` (column `NOT NULL` / `PRIMARY KEY`, table-level `PRIMARY KEY (…)`), `CREATE [UNIQUE] INDEX … (col [ASC\|DESC], …)`, `DROP TABLE`, `DROP INDEX`, `ALTER TABLE … ADD / DROP COLUMN` |
| DML | `INSERT` (multiple rows), `UPDATE … SET … [WHERE]`, `DELETE … [WHERE]` |
| Query | `SELECT … FROM <single table> [WHERE] [ORDER BY … ASC\|DESC] [LIMIT] [OFFSET]` — no JOINs |

</details>

## Roadmap

| Issue | Work |
|---|---|
| [#56](https://github.com/HJinS/jsDB/issues/56) | Executor + result model (`ResultSet`, affected row count), mapping engine exceptions to SQLSTATE |
| [#67](https://github.com/HJinS/jsDB/issues/67) | TCP server that wraps the executor, accepts SQL, and returns results |
| [#68](https://github.com/HJinS/jsDB/issues/68) | CLI client: a terminal REPL that prints results as tables |
| [#70](https://github.com/HJinS/jsDB/issues/70) | `Table` / `DataBase` integration tests against a real `BTree`, `Cursor`, and latches |
| [#106](https://github.com/HJinS/jsDB/issues/106) | Bug: when a freed page is handed out again while a stale pin remains, `newPage` throws `PAGE_IN_USE`, and during a split records can be lost |

## Scope and known limitations

**Scope**

- **In scope**: the storage engine (pages / buffer pool / B+Tree), system catalog, table and index API, SQL parser and executor.
- **Out of scope (not planned)**: transactions, WAL, crash recovery, checkpoints. Consistency after a crash is therefore not guaranteed.

**Known limitations**

- **Shutdown and restart:** a clean shutdown (`DataBase.close()`) flushes dirty pages, and `DataBaseReopenTest` checks that the data is still there after reopening. A crash is not covered, as stated in the scope above.
- **Index selection:** one index can narrow "equality columns + at most one range column". The planner handles the remaining conditions with `Filter`, and an `ORDER BY` the index can't produce (including mixed directions across columns) with `Sort`.
- **Record size limit:** one index record may use up to 1/3 of the space a page has for records (1346 bytes on a 4 KB page, slot included). Larger records are rejected with `RECORD_TOO_LARGE`. There are no overflow pages ([#96](https://github.com/HJinS/jsDB/issues/96)).
- **The B-tree never gets shorter:** the root page is never deleted, so after deleting almost every key the tree keeps its tallest height ([#99](https://github.com/HJinS/jsDB/issues/99)).
- **Known concurrency bug:** [#106](https://github.com/HJinS/jsDB/issues/106) (see [Roadmap](#roadmap)).
- **Catalog lookups:** `CatalogManager.getIndexes` scans the whole index catalog.

## Getting started

**Requirements:** JDK 25. With [SDKMAN!](https://sdkman.io), [`.sdkmanrc`](./.sdkmanrc) pins the JDK and Gradle versions (`sdk env`). Using the Gradle wrapper (`./gradlew`), you don't need to install Gradle.

```bash
./gradlew test               # tests (Kotest + MockK)
./gradlew koverHtmlReport    # coverage report (build/reports/kover)
./gradlew check              # tests + lint (ktlint, detekt)
./gradlew ktlintFormat       # auto-fix formatting
```

SQL goes as far as parsing, binding, and planning; there is no path yet from a SQL string to a result ([#56](https://github.com/HJinS/jsDB/issues/56)). `Main.kt` is a placeholder.

<details>
<summary><b>Lint rules</b></summary>

Lint rules live in project files, not in editor settings.

- **ktlint (formatting)**: [`.editorconfig`](./.editorconfig). `intellij_idea` style, max line length 120, trailing commas in multi-line lists, no wildcard imports.
- **detekt (code quality)**: [`config/detekt/detekt.yml`](./config/detekt/detekt.yml) holds only the differences from the default rules. Existing violations are recorded in [`config/detekt/baseline.xml`](./config/detekt/baseline.xml), so only new ones fail the build. When a refactor fixes a recorded violation, remove it from the baseline with `./gradlew detektBaseline`.

</details>

## Project layout

```text
src/main/kotlin
├── storageEngine/      DiskManager, BufferPoolManager, StorageManager, FreeSpaceManager, MetaPageManager
│   ├── page/           SlottedPage, Frame, PageLock
│   └── lru/            midpoint LRU (GenerationalList, FrameNodePolicy)
├── index/
│   ├── btree/          disk-based BTree, Cursor, LockManager, nodes (inMemory/ is the earlier version)
│   ├── serializer/     byte-comparable key encoding, BinaryRowSerializer
│   └── comparator/     key comparison
├── catalog/            system catalogs (table / index / column)
├── database/           DataBase, Table, SchemaRegistry
├── schema/             data model: Row, RowSchema, index key schema, ...
├── sql/
│   ├── lexer/ parser/ ast/   SQL → AST
│   ├── expr/           binder, type rules, three-valued logic
│   └── planner/        index selection, plan tree
├── config/             configuration loading (Hoplite)
├── exception/ util/    exception hierarchy, error codes (SQLSTATE-style)
└── Main.kt             placeholder
```

## Docs

All docs below are written in Korean.

| Doc | Covers |
|---|---|
| [DiskManager](./docs/disk/disk-manager.md) | Page I/O, `FileChannel` vs. mmap |
| [Buffer Pool](./docs/buffer-pool/buffer-pool-manager.md) | InnoDB / PostgreSQL / SQLite buffer pools compared; latching, LRU, and pin design |
| [Latch Crabbing](./docs/index/btree-latch-crabbing.md) | B+Tree concurrency design and the reasons behind it |
| [Range Scan](./docs/index/range-scan-design.md) | Range and prefix scans, bound calculation, `Cursor` design |
| [Key/Value Encoding](./docs/encoding/key-value-encoding.md) | Byte-comparable encoding design |
| [KEY-ENCODING-STORY](./history/KEY-ENCODING-STORY.md) | Four problems hit while fixing the encoding |
| [References](./docs/ref) | Notes on MySQL / PostgreSQL / SQLite internals (pages, LRU, locking, latch crabbing, encoding) |
| [Bug history](./history/bugs) | Causes and fixes for the 50 bugs found during development |
