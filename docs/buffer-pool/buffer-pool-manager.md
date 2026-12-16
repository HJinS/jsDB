## BufferPoolManager
> `DiskManager` 에서 `FileChannel`을 통해 읽은 데이터를 담아두는 곳을 `Frame`이라고 칭한다.
> `Frame`에서는 `ByteBuffer.allocateDirect`을 통해 데이터를 담아둔다.
> 이 `Frame`의 풀(pool)을 관리하는 역할을 이 `BufferPoolManager`가 하는 할이다.

> MySQL(InnoDB)/PostgreSQL/SQLite가 페이지 구조, lock, LRU, pin을 각각 어떻게 다루는지 정리하고, 이 프로젝트에서 선택한 구조에 대해서 이야기한다.
> 각 DB별 상세 내용은 `docs/ref/{엔진}/` 아래 별도 문서로 정리하였다.

MySQL, PostgreSQL, sqlite가 buffer pool을 동시성 환경에서 어떻게 보호하는지 정리하면 다음과 같다.

### MySQL(InnoDB) — 뮤텍스 분리

메타데이터는 뮤텍스 6종(`chunks_mutex`/`LRU_list_mutex`/`free_list_mutex`/`flush_state_mutex`/`zip_free`/`zip_hash`)으로 나눠 보호하고, 페이지 내용은 제어 블록마다 있는 CAS 기반 `rw_lock_t`(S/SX/X 3단계, 스레드 신원 추적, AIO용 `pass` 메커니즘)로 보호한다.
두 계층("짧은 메타데이터 뮤텍스" + "긴 프레임별 rw-lock")으로 나뉘어 있는 구조다.

- 뮤텍스 표, 메타데이터/콘텐츠 락 관계, CAS 상세 → **[innodb-lock.md](../ref/MySQL/innodb-lock.md)**
- 페이지/레코드 물리 구조(FIL_PAGE 헤더, sparse page directory, 레코드 연결리스트) → **[page.md](../ref/MySQL/page.md)**
- LRU(Midpoint Insertion) → **[lru.md](../ref/MySQL/lru.md)**

### PostgreSQL — 파티션 락 + Content Lock

Pin(참조 카운트)을 먼저 잡고, 페이지 내용은 content lock(버전에 따라 2~3단계)으로 보호한다.
메타데이터는 파티션 분할된 `BufMappingLock`(버퍼 태그→버퍼 매핑) + 전용 `buffer_strategy_lock`(victim 탐색)으로 InnoDB처럼 분리되어 있다.

흥미로운 점은 content lock이 항상 지금 모습이 아니었다는 것이다
> **PG16까지는 그냥 `LWLock`**(네이티브 모드 SHARE/EXCLUSIVE 2개뿐)이었고, **PostgreSQL 19**에서 `BufferDesc.state`(64bit 원자적 워드)에 패킹된 전용 구현으로 바뀌면서 `BUFFER_LOCK_SHARE_EXCLUSIVE`가 처음으로 진짜 3번째 모드가 됐다.
> AIO 도입 과정에서 "IO 진행 여부"와 "락을 잡을 수 있는지"를 레이스 없이 한 번의 CAS로 확인해야 할 필요성이 핵심 동기였다.

- 버퍼 접근 규칙, 메타데이터 락, 버전별 구조 차이, CAS/세마포어 상세, AIO 커밋 메시지 근거 → **[content-lock.md](../ref/PostgreSQL/content-lock.md)**
- 페이지/튜플 물리 구조(Page/Tuple Header, hint bit, heap vs index page) → **[page.md](../ref/PostgreSQL/page.md)**
- LRU(Clock-Sweep) → **[lru.md](../ref/PostgreSQL/lru.md)**

### sqlite(pcache1.c) — 단일 그룹 뮤텍스, 페이지 콘텐츠 락 없음

프로세스 전체가 `PGroup` 하나를 공유하고, LRU 리스트/해시 테이블을 **단일 뮤텍스**로 보호한다.
이 뮤텍스는 실제로 평범한 POSIX `pthread_mutex_t`다
> InnoDB/PostgreSQL처럼 커스텀 CAS 알고리즘을 짜지 않고 OS 뮤텍스에 그대로 위임한다.
> **InnoDB의 `rw_lock_t`, PostgreSQL의 content lock에 해당하는 "페이지 콘텐츠 전용 락" 자체가 없다**
> SQLite는 페이지 단위 동시성을 요구하지 않고, 실제 동시성 제어를 데이터베이스 파일/WAL 레벨 락으로 처리한다.

- 단일 뮤텍스 구조, 왜 콘텐츠 락이 없어도 되는지 → **[pcache-lock.md](../ref/SQLite/pcache-lock.md)**
- 페이지 물리 구조(B-tree 페이지 헤더, dense cell pointer array, free block) → **[page.md](../ref/SQLite/page.md)** — 공식 문서([Database File Format](https://sqlite.org/fileformat2.html))가 있는 유일한 엔진이다.
- LRU(pure LRU) → **[lru.md](../ref/SQLite/lru.md)**

### BufferPoolManager(`globalLatch`) 및 Frame(`ReentrantReadWriteLock`)

[BufferPoolManager.kt](../../src/main/kotlin/storageEngine/BufferPoolManager.kt), [Frame.kt](../../src/main/kotlin/storageEngine/page/Frame.kt), [PageLock.kt](../../src/main/kotlin/storageEngine/page/PageLock.kt)

두 계층으로 나뉜다.

- **메타데이터 락**: `globalLatch: ReentrantLock`(`BufferPoolManager.kt:53`) 하나가 `pageTable`, `freeList`, `replacer`(LRU) 전체를 보호한다.
  - InnoDB(뮤텍스 분리)나 PostgreSQL(파티션 락 + 전용 strategy 락)처럼 세분화되어 있지 않고, sqlite의 단일 `PGroup` 뮤텍스와 개념적으로 가장 가깝다.
- **콘텐츠 락**: `Frame.latch: ReentrantReadWriteLock`(`Frame.kt:22`)가 프레임별로 하나씩 있어 페이지 데이터를 보호한다.
  - read/write 2단계뿐이며, PostgreSQL의 share-exclusive(힌트비트 갱신용) 같은 중간 단계는 없다.
  - 대신 `PageLock.downgradeLock()`(`PageLock.kt:89`)으로 write → read 다운그레이드만 지원한다.
- **pin**: `Frame.pinCount: AtomicInteger`(`Frame.kt:23`)가 refcount 역할을 한다.
  - `unpinPage()`에서 카운트가 0이 되는 순간에만 `replacer.unpin(frameId)`를 호출해 LRU 리스트로 되돌린다(`BufferPoolManager.kt:337-362`). 이때 pin을 기다리는 `newPage`도 깨운다(#106).
  - InnoDB의 buffer-fix count, PostgreSQL의 pin refcount와 같은 개념이다.

#### `ReentrantLock`/`ReentrantReadWriteLock` — 실제로는 뭘로 구현되어 있나

`globalLatch`도, `Frame.latch`도 결국 JDK `AbstractQueuedSynchronizer`(AQS) 위에 얹혀 있다.
InnoDB `rw_lock_t`/PostgreSQL content lock과 같은 "CAS 우선, 실패 시에만 OS 블로킹" 2단 구조를 그대로 따른다.

- **빠른 경로**: `state`라는 `int` 필드에 대한 CAS 한 번(`tryAcquire`/`tryAcquireShared`)으로 끝난다.
  - 시스템 콜 없는 순수 유저스페이스 연산 - `rw_lock_t.lock_word` CAS, `BufferDesc.state` CAS와 동일한 발상이다.
- **느린 경로**: CAS 실패 시 대기 노드를 만들어 AQS 내부 큐에 건 뒤, 큐 맨 앞일 때만 잠깐 스핀(`Thread.onSpinWait()`)하고, 그래도 안 되면 `LockSupport.park(this)`에서 블로킹한다.
- read-lock(`acquireShared`)과 write-lock(`acquire`)은 내부적으로 같은 큐/파킹 로직을 공유하고, `shared` 플래그로만 갈린다.

|                    | InnoDB                | PostgreSQL          | jsDB(JDK)            |
|--------------------|-----------------------|---------------------|----------------------|
| CAS 대상           | `lock_word`           | `BufferDesc.state`  | AQS `state`          |
| CAS 실패 시 블로킹 | `os_event_wait_low()` | `PGSemaphoreLock()` | `LockSupport.park()` |

**락 취득 순서** (`fetchPage()`·`tryFetchPage()`가 함께 쓰는 `fetch()`, `BufferPoolManager.kt:103-163`)
1. `globalLatch` 획득 → pageTable 조회/갱신, `replacer.pin()`, `pinCount` 갱신까지만 짧게 수행하고 해제.
2. (필요시) `frame.latch.writeLock()`을 잡은 채로 디스크 I/O 수행
   1. 이 구간은 `globalLatch` 밖에서 진행되어 다른 페이지에 대한 `fetchPage`/`unpinPage`를 막지 않는다.
3. `lockMode`에 따라 read/write 락을 최종적으로 잡고 `PageLock`을 반환.

> 이 "짧은 전역 메타락 → 해제 → 긴 프레임락" 순서는 InnoDB(LRU_list_mutex는 짧게, `block->lock`은 IO 동안 길게)와 PostgreSQL(BufMappingLock은 짧게, content lock은 IO 동안 길게) 모두가 따르는 패턴과 같은 철학이다.
> `fetchPage()`가 디스크 읽기 전에 `frame.latch.writeLock()`을 미리 잡는 것도, InnoDB가 AIO 읽기 시 X-lock을 거는 것과 같은 이유다
> - 디스크에서 버퍼로 데이터를 채우는 것 자체가 버퍼 입장에선 "쓰기"라서, 그 구간엔 아무도(읽기조차) 못 들어오게 막아야 한다.

**기다리지 않는 fetch** (`tryFetchPage`, #84)
- `fetchPage`와 같은 경로를 쓰되, 캐시된 프레임의 latch를 `tryLock`으로만 잡는다. 실패하면 pin을 되돌리고 `null`을 반환한다.
- B-tree의 쓰기가 형제 리프를 잡을 때 쓴다. 기다리지 않으므로 반대 방향으로 잡는 Cursor와 교착하지 않는다([btree-latch-crabbing.md](../index/btree-latch-crabbing.md) "형제 리프 잠금").

**한 pageId는 프레임 하나에만** (`newPage`, #82)

해제된 페이지는 free list의 다음 포인터를 읽느라 fetch되어 이미 프레임에 캐시돼 있을 수 있다. 예전에는 `newPage`가 그 위에 새 프레임을 잡고 `pageTable`을 덮어써서, 같은 pageId가 프레임 두 개에 걸렸다. 옛 프레임이 축출될 때 새 프레임의 매핑까지 지워져 `PAGE_NOT_FOUND_IN_CACHE`가 났다(BUG-044). 지금은 호출 시점의 상태에 따라 처리한다.

| pageId 상태 | `newPage` 처리 |
|---|---|
| 캐시에 없음 | 빈 프레임을 할당 |
| 캐시에 있음, pin 0 | 그 프레임을 재사용. 옛 사본은 곧 덮어쓰므로 dirty여도 디스크에 쓰지 않음 |
| 캐시에 있음, pin > 0 | pin이 풀릴 때까지 기다린 뒤 처음부터 다시 본다. 상한(`PIN_WAIT_TIMEOUT_MS` = 500ms)을 넘기면 아무 상태도 바꾸기 전에 `PAGE_IN_USE`를 던진다 (#106, 아래 #106 절) |

해제한 페이지는 free list에 넣을 때(`FreeSpaceManager.addFreePageID`) 타입을 `EMPTY`로 표시하므로, 옛 번호로 읽으면 버려진 노드를 조용히 읽지 않고 `INVALID_PAGE_TYPE`이 난다(#90). 해제해도 프레임은 버리지 않고 캐시에 남긴다(아래 #95).

**해제할 때 프레임을 버리지 않는다** (`StorageManager.deletePage`, #95)

예전 `StorageManager.deletePage`는 ① `addFreePageID` → ② `flushPage` → ③ `BufferPoolManager.deletePage`(프레임 버림) 순서였다. ③ 때문에 두 문제가 났다.
- **pin이 남아 있으면 `PAGE_IN_USE`.** `fetchPage`는 latch를 기다리기 *전에* pin을 올린다. 그래서 merge하는 쪽이 부모를 WRITE로 쥐고 있어도, `waitUntilFree`(#88)로 기다리는 스레드나 형제의 `tryFetchPage`(#84)가 pin을 남길 수 있다.
- **①과 ③ 사이에 같은 번호를 받은 새 페이지가 사라짐.** ①이 끝나면 다른 스레드의 `newPage`가 그 번호를 받고, #82 경로로 *같은 프레임*을 재사용한다. ③이 그 프레임을 비우면 디스크에 쓰이지 않은 새 노드가 사라지고, 다시 읽으면 `EMPTY`다.

③은 정확성에 필요한 일이 아니라 "곧 안 쓸 프레임을 미리 비우는" 최적화였다. 해제한 페이지는 이미 `EMPTY`로 표시되고 flush됐으므로, 프레임을 그대로 두면 pin이 풀린 뒤 깨끗한 캐시 페이지로 남고 LRU가 나중에 회수한다. 그래서 ③을 뺐다(방향 B).

| 해제 시점의 상황 | `StorageManager.deletePage` | 그 뒤 |
|---|---|---|
| 캐시에 있음, pin 0 (보통) | ①② 후 반환. 프레임은 캐시에 남고 깨끗하다(②가 씀) | LRU가 축출하거나, `newPage`가 같은 번호를 받으면 그 프레임을 재사용(#82) |
| 캐시에 있음, pin > 0 (기다리는 스레드, `tryFetchPage`) | 던지지 않음. ①② 후 반환 | pin한 쪽은 latch를 얻은 뒤 `StorageManager.fetchPage`/`tryFetchPage`의 타입 확인에서 lock을 닫아 pin을 내리고 `INVALID_PAGE_TYPE`을 받는다(#58, #90). 그 뒤는 위 행과 같다 |
| ① 뒤 다른 스레드가 같은 번호를 `newPage`로 받음 (pin 0) | 이어지는 ②는 새 노드를 디스크에 쓸 뿐이고, 프레임을 버리지 않으므로 새 노드가 살아남는다 | 새 노드로 정상 사용 |
| 같은 번호를 `newPage`로 받으려는데 낡은 pin이 아직 남음 | (해제와 무관) | `newPage`가 pin이 풀릴 때까지 기다린 뒤 그 프레임을 재사용한다. 상한을 넘기면 `PAGE_IN_USE` — 아래 #106 절 |

dirty 여부:
- ①이 페이지를 dirty로 만들고(`EMPTY` 표시와 free list 다음 포인터), ②가 디스크에 쓴 뒤 깨끗하게 한다. 프레임을 버리지 않으므로 B 뒤에는 ②가 정확성에 꼭 필요하지는 않다(축출할 때 dirty면 어차피 쓴다). 이번에는 남긴다.
- `newPage`가 같은 번호를 다시 받으면 옛 사본은 덮어쓸 것이므로 dirty여도 디스크에 쓰지 않는다(#82 표 2행 그대로).

함수별로 바뀌는 것:

| 함수 | B 뒤 |
|---|---|
| `StorageManager.deletePage` | ③(`bufferPoolManager.deletePage`) 호출을 뺐다. KDoc에는 3단계 대신 프레임을 버리지 않는 이유를 적었다 |
| `BufferPoolManager.deletePage` | 부르는 곳이 없어져 지웠다. 이 함수만 검사하던 `BufferPoolManagerTest`의 "delete page" 블록과 클래스 KDoc의 "Page reclamation"도 함께 지웠다 |
| `BufferPoolManager.newPage` (#82 경로) | 바꾸지 않는다. 캐시에 남은 프레임을 만나는 일이 늘어날 뿐, 처리 규칙은 위 #82 표 그대로 |
| `FreeSpaceManager.addFreePageID` | 바꾸지 않는다. "페이지가 버퍼 풀에 있을 때 불러야 한다"(BUG-018)는 조건은 그대로 |

알려진 남은 틈(이번 범위 밖): ①이 페이지를 닫은 뒤(pin 0) ②가 시작되기 전에 다른 스레드가 그 프레임을 축출하면, ②의 `flushPage`가 `PAGE_NOT_FOUND_IN_CACHE`를 던진다. B와 상관없이 원래 있던 틈이고, ②를 빼면 함께 사라진다.

테스트: `BTreeDeletePinnedPageTest`(merge 경로의 두 문제), `FreedPageFrameTest`(위 표 1·2행).

**pin된 프레임을 다시 받을 때 기다린다** (`newPage`, #106)

#95 뒤로 해제한 페이지의 프레임이 캐시에 남는다. 그래서 `newPage`가 free list에서 받은 번호의 프레임을 만났는데 아직 pin이 남아 있는 일이 늘었다. 이 pin은 낡은 pin이다. 쥔 쪽은 다음 둘이다.
- `waitUntilFree`(#88, `BTree.kt:147-153`): 아무것도 쥐지 않은 채 `fetchPage(WRITE)`로 기다린다. latch를 얻으면 `EMPTY`라서 `INVALID_PAGE_TYPE`을 받고 pin을 내린다.
- 형제의 `tryFetchPage`(#84, `BufferPoolManager.kt:155-161`): pin을 올린 뒤 `tryLock`이 실패하면 바로 내린다.

둘 다 다른 잠금을 기다리며 pin을 쥐고 있지 않으므로 곧 pin을 내린다. 그런데 #106 전의 `newPage`는 이 pin을 보면 바로 `PAGE_IN_USE`를 던졌다. 문제는 split이다. split은 노드를 **먼저 쪼갠 뒤** 새 페이지를 받는다.

| split 경로 | 쪼개기 → `newPage`                                  | `newPage`가 던지면                                                                           |
| -------- | ------------------------------------------------ | ---------------------------------------------------------------------------------------- |
| leaf     | `node.split()` → `newPage` (`BTree.kt:713-714`)  | `split()`이 `deleteData`로 지운 위쪽 절반이 어디에도 쓰이지 않는다. `catch`(`BTree.kt:715-718`)는 형제 잠금만 닫는다 |
| internal | `node.split()` → `newPage` (`BTree.kt:745-746`)  | 위와 같다. 옮길 키와 자식 포인터가 사라지고, 그 자식들로 가는 길도 끊긴다                                              |
| 루트       | 노드와 새 형제를 다 만든 뒤 새 루트 `newPage` (`BTree.kt:783`) | 새 형제에는 레코드가 있지만 그것을 가리키는 부모가 없다. 트리에서 닿을 수 없게 된다                                         |

실패한 쓰기 하나로 끝나지 않고 다른 레코드가 사라진다. CI stress job의 `BTreeConcurrentScanTest` "key-moving update vs FORWARD scans"가 이것으로 실패했다.

방향 **B-1** (구현됨): pin된 캐시 프레임을 만나면 바로 던지지 않는다. `globalLatch`를 놓고 pin이 0이 될 때까지 기다린 뒤, 다시 잡고 **처음부터** 다시 본다. 기다리는 사이에 프레임이 쫓겨나거나, 다른 페이지가 되거나, 같은 번호가 다른 프레임에 다시 올라와 pin될 수 있기 때문이다. 이 반복은 `newPage`(`BufferPoolManager.kt:223-300`)가 `globalLatch`를 쥔 채 부르는 `awaitUnpinnedCachedFrame`(`:313-329`)에 있다.

| `newPage`가 할 일                                   | 다시 볼 때 `pageTable[pageId]`와 프레임 상태          | 이유                                                                                                                                      |
| ------------------------------------------------ | ------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------- |
| 빈 프레임(free list 또는 축출)을 받는다. #82 표 1행과 같다        | 캐시에 없음                                      | 기다리는 사이 축출됐으면 옛 사본은 이미 없다. 새로 받으면 된다                                                                                                    |
| 그 프레임을 재사용한다. 옛 사본은 dirty여도 쓰지 않는다. #82 표 2행과 같다 | 캐시에 있음, pin 0                               | 한 번호는 한 프레임에만(#82). pin 0이면 latch를 쥔 사람도 없다(latch를 쥔 쪽은 pin도 쥐고 있다)                                                                     |
| 던지지 않는다. `globalLatch`를 놓고 기다린 뒤 맨 위 행부터 다시 본다   | 캐시에 있음, pin > 0, 상한 전                       | 낡은 pin은 곧 풀린다. `globalLatch`를 쥔 채 기다리면 `unpinPage`도 `globalLatch`가 필요하므로 아무도 pin을 내리지 못한다                                               |
| 1행으로 간다                                          | 기다리는 사이 그 프레임이 쫓겨남 (`pageTable`에 번호 없음)     | 깨어난 뒤 예전 `frameId`를 그대로 쓰면, 이제 다른 페이지가 든 프레임을 덮어쓴다. `frameId`와 pin은 다시 잡은 뒤에 새로 읽는다(`:316-317`)                                                  |
| 3행으로 간다. 다시 기다린다                                 | 기다리는 사이 같은 번호가 다른(또는 같은) 프레임에 다시 올라와 또 pin됨 | 예전 프레임의 pin만 보고 넘어가면 #82가 막은 "한 번호 두 프레임"이 다시 생긴다                                                                                       |
| `PAGE_IN_USE`를 던진다. 아무 상태도 바꾸기 전이다                | 상한(`PIN_WAIT_TIMEOUT_MS` = 500ms)까지 기다려도 pin > 0 | pin을 쥔 쪽이 낡은 대기자가 아니라 실제 사용자일 수 있다. 예: 같은 스레드가 그 번호를 쥐고 있음(`BufferPoolPageReuseTest`의 "still pinned by someone else"). 상한이 없으면 영원히 기다린다 |

상한은 한 번의 `newPage` 호출 전체에 걸린 시간이다. 다시 기다릴 때마다 새로 500ms를 주지 않고, `awaitNanos`가 돌려준 남은 시간으로 이어서 기다린다. 500ms는 CI처럼 느린 환경에서도 낡은 pin이 풀리기에 넉넉한 값으로 골랐다.

잠금 순서와 기다리는 동안 쥐고 있는 것:
- `newPage`는 `globalLatch` → (그 안에서) 프레임 `writeLock` 순서로 잡는다(`BufferPoolManager.kt:228`, `:233`). 기다림이 끝나 pin 0일 때만 `writeLock`을 잡으므로 `writeLock`에서는 기다리지 않는다. B-1은 이 순서를 바꾸지 않았다.
- 기다리는 동안에는 **`globalLatch`도 그 프레임의 latch도 쥐지 않는다.** 쥐고 있는 것은 호출한 쪽의 트리 잠금(쪼개는 노드, leaf면 옛 형제, 위쪽 조상)뿐이다.
- 그래도 교착이 없는 이유: 낡은 pin을 쥔 쪽은 해제된 페이지의 latch만 기다린다. 해제된 페이지의 latch는 아무도 오래 쥐지 않는다. 트리 잠금을 기다리며 pin을 쥐는 일은 없다. 다만 `fetchPage`는 latch를 기다리기 *전에* pin을 올리므로, 다른 사람의 latch를 기다리는 동안에도 pin이 남는다. 이 가정이 깨지면(누군가 해제된 페이지의 latch를 쥔 채 트리 잠금을 기다리면) 교착이 될 수 있다. 상한을 둔 이유 중 하나다.
- 기다리는 중에 같은 번호를 다른 `newPage`가 또 받는 일은 없다. `getFreePageID`가 메타 페이지 WRITE latch 아래서 번호를 하나씩만 내준다.

깨우는 방법:
- 조건 변수 `pinReleased`(`BufferPoolManager.kt:61`)는 `globalLatch`(`ReentrantLock`, `:53`)에서 `newCondition()`으로 만들었다. `awaitNanos()`는 `globalLatch`를 놓고 잠들었다가, 깨면 다시 잡은 상태로 돌아온다. "놓고 기다린 뒤 다시 잡기"가 한 번에 된다. Python의 `threading.Condition(lock)`의 `wait(timeout)`과 같다.
- 깨움을 놓치지 않으려면 pin을 바꾸는 곳이 모두 `globalLatch` 안이어야 한다. 지금 코드에서는 모두 그렇다: 올림 `:116`, `:129`, `:241` / 내림 `:183`, `:202`, `:267`, `:354`.
- 기다리는 쪽이 보는 것은 "pin이 0이 됨"과 "`pageTable[pageId]`가 바뀜" 둘이다. 그래서 다음 네 곳에서 `pinReleased.signalAll()`을 부른다.

| 깨우는 곳 | 줄 | 무엇이 바뀌었나 |
|---|---|---|
| `unpinPage` | `:357` | pin이 0이 됨 |
| `loadIntoFrame`, victim 쓰기 실패 롤백 | `:185` (`finally`) | pin을 내리고 매핑을 victim으로 되돌림 |
| `loadIntoFrame`, 읽기 실패 롤백 | `:206` (`finally`) | pin을 내리고 매핑을 지움 |
| `newPage`, victim 쓰기 실패 롤백 | `:269` (`finally`) | pin을 내리고 매핑을 victim으로 되돌림 |

- 롤백 세 곳은 `finally`에서 부르므로, 롤백 도중 예외가 나도 기다리는 쪽을 깨운다. 깨운 뒤 무엇이 바뀌었는지는 기다린 쪽이 다시 확인하므로, 넉넉하게 `signalAll()`해도 정확성은 같다.
- 고르지 않은 방법: `Frame`마다 조건을 두면 기다리는 사이 프레임이 바뀔 때 엉뚱한 프레임을 보고 있게 된다. `awaitNanos`로 짧게 자주 깨어 다시 확인하는 폴링은 단순하지만 늦게 깨어난다.

남은 것(오너가 정함):
- **기다리다 인터럽트됐을 때:** `awaitNanos`가 던진 `InterruptedException`은 지금 `newPage`의 `catch (e: Exception)`이 `UNEXPECTED`로 감싼다. 인터럽트 표시를 되살릴지(`Thread.currentThread().interrupt()`) 정해야 한다.
- **split 순서 변경(안전망):** 상한을 넘겨 `PAGE_IN_USE`가 나거나 I/O가 실패하면 split은 위 표처럼 여전히 레코드를 잃는다. `newPage`를 먼저 받고 쪼개면 되돌릴 것이 없다. 대신 쪼개기가 실패하면 받은 페이지를 돌려줘야 한다(`deletePage`). 루트 split(`BTree.kt:783`)은 노드를 쪼개기 전에 루트가 될지(`traceNode.isEmpty()`) 알 수 있으므로, 두 페이지를 먼저 받을 수 있다.
- **번호 누수:** `getFreePageID`가 번호를 free list에서 뺀 뒤 `newPage`가 상한 초과로 던지면 그 번호는 free list로 돌아가지 않는다.

함수별로 바뀐 것:

| 함수 | 바뀐 것 |
|---|---|
| `BufferPoolManager.newPage` (`:223-300`) | 던지는 검사 대신 `awaitUnpinnedCachedFrame`(`:313-329`)을 부른다. 돌려받은 `cachedFrameId`는 기다림이 끝난 뒤 새로 읽은 값이다 |
| `BufferPoolManager.unpinPage` (`:337-362`) | pin이 0이 되면 `pinReleased.signalAll()` |
| `BufferPoolManager.loadIntoFrame`, `newPage`의 롤백 (`:176-188`, `:196-209`, `:260-280`) | pin을 내리거나 매핑을 지운 뒤 `finally`에서 `pinReleased.signalAll()` |
| `BTree` split (`:713-714`, `:745-746`, `:783`) | 바뀌지 않음(안전망은 위 "남은 것") |

테스트:
- `NewPageStalePinTest`: 버퍼 풀 단위. 위 규칙 표의 3행(기다린 뒤 같은 프레임 재사용), 4행(기다리는 사이 축출되고 다른 페이지가 됨), 5행(다시 올라와 또 pin됨). 실행 순서는 sleep 없이 고정한다. 대기 중인지는 스레드 상태와 `globalLatch` 큐로 확인하고, 테스트 스레드가 `globalLatch`(재진입 가능)를 잡아 `newPage`가 다시 잡기 전의 순간을 만든다. `newPage`가 돌려준 페이지의 write latch는 그 백그라운드 스레드가 쥐므로(`ReentrantReadWriteLock`은 쥔 스레드만 풀 수 있다), 확인값 읽기·쓰기·닫기도 그 스레드에서 한다. 각 경우는 낡은 pin을 만든 뒤 500ms 상한 안에 끝나야 한다.
- `BTreeSplitStalePinTest`: leaf split이 해제된 번호를 받을 때 낡은 pin이 있으면, #106 전에는 split이 옮긴 레코드가 사라졌다(64개 중 32개). 이제 split의 `newPage`가 기다리고, 테스트가 pin을 내리면 모든 키가 남는다.
- `BufferPoolPageReuseTest` "still pinned by someone else": 같은 스레드가 pin을 쥔 채 `newPage`를 부른다. 아무도 pin을 내리지 않으므로 500ms를 기다린 뒤 `PAGE_IN_USE`를 받는다.

단계별 힌트: [history/hints/ISSUE-106-newpage-stale-pin.md](../../history/hints/ISSUE-106-newpage-stale-pin.md)

---

## 부록. 버퍼 풀의 스코프 — 서버/프로세스 전역 vs 커넥션별

지금까지는 "버퍼 풀 안에서 락을 어떻게 거냐"를 비교했다면, 이건 한 단계 더 위 질문이다
- **버퍼 풀 인스턴스 자체가 몇 개나 떠 있는가?** 커넥션(세션)마다 따로 있는지, 아니면 서버 프로세스 전체에 하나뿐인지는 엔진마다 다르다.

|                        | InnoDB                                 | PostgreSQL                                                                              | SQLite                                                                                       |
|------------------------|----------------------------------------|-----------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------|
| 서버 모델              | 서버 프로세스 1개, 커넥션 = **스레드** | 서버가 커넥션마다 **프로세스**를 fork                                                   | 서버 자체가 없음 — 앱에 링크되는 **라이브러리**                                              |
| 버퍼 풀 개수           | 서버 프로세스당 1개(전역)              | 서버 인스턴스(cluster)당 1개(전역)                                                      | 기본: **커넥션(+ATTACH된 DB)마다 1개**                                                       |
| 여러 DB/스키마 간 공유 | 공유(같은 프로세스 메모리)             | 공유 — `BufferTag`에 `dbOid`가 있어 여러 DB 페이지가 한 풀에 공존                       | 공유 안 함(각자 독립)                                                                        |
| 공유 메커니즘          | 같은 프로세스 주소공간 → 포인터 공유   | 명시적 OS 공유 메모리(`shared_buffers`, postmaster 시작 시 1회 할당) + 세마포어 기반 락 | 없음(기본) / opt-in shared-cache는 **같은 프로세스 내로 한정**, 프로세스 경계는 절대 못 넘음 |

**요지**
- **InnoDB/PostgreSQL**: "서버 프로세스(인스턴스) 하나 = 버퍼 풀 하나"가 원칙이다. PostgreSQL은 커넥션이 스레드가 아니라 별도 OS 프로세스인데도 공유 메모리로 억지로(?) 하나의 풀을 공유하게 만든 것이라, 그만큼 프로세스 간 동기화 프리미티브(세마포어)가 필요해진다 — [content-lock.md](../ref/PostgreSQL/content-lock.md)에서 다룬 CAS/세마포어 구조가 바로 이 대가다.
- **SQLite**: 애초에 "서버"라는 개념이 없어서 비교 축 자체가 다르다. 기본값은 커넥션마다(그리고 `ATTACH`된 DB마다) 독립된 `PCache`이고, 서로의 캐시 내용을 전혀 모른다. opt-in인 shared-cache mode조차 프로세스 경계를 못 넘는다 — 공식 문서가 "obsolete, discouraged"라고 명시할 정도로 권장되지 않는 기능이다([sharedcache.html](https://sqlite.org/sharedcache.html)). 여러 프로세스가 같은 파일을 건드릴 때의 정합성은 버퍼 풀 공유가 아니라 [pcache-lock.md](../ref/SQLite/pcache-lock.md)에서 다룬 파일 락 5단계(`UNLOCKED~EXCLUSIVE`, [lockingv3.html](https://sqlite.org/lockingv3.html))가 대신 처리한다.
- **jsDB**: `BufferPoolManager`가 프로세스 전역 싱글턴 하나다 — InnoDB/PostgreSQL과 같은 모델이고, SQLite식 "커넥션별 독립 캐시"와는 다른 철학이다.

**참고 자료**
- [PostgreSQL: shared_buffers 설정](https://www.postgresql.org/docs/current/runtime-config-resource.html#GUC-SHARED-BUFFERS)
- [PostgreSQL: Architecture (커넥션당 backend 프로세스 fork)](https://www.postgresql.org/docs/current/tutorial-arch.html)
- [MySQL: InnoDB Buffer Pool](https://dev.mysql.com/doc/refman/8.4/en/innodb-buffer-pool.html)
- [SQLite: Shared-Cache Mode(obsolete, 프로세스 경계 못 넘음)](https://sqlite.org/sharedcache.html)

---

## 종합 비교

### 페이지 구조

|                         | InnoDB                                             | PostgreSQL                        | SQLite                                      | jsDB                               |
|-------------------------|----------------------------------------------------|-----------------------------------|---------------------------------------------|------------------------------------|
| 헤더 계층               | 2겹(FIL_PAGE 공통 + PAGE_HEADER 인덱스 전용)       | 1겹(`PageHeaderData`)             | 1겹(리프 8B/인테리어 12B)                   | 1겹(`HEADER_SIZE=56`)              |
| 슬롯/디렉토리           | **Sparse**(4~8개 레코드당 1개) + 레코드 연결리스트 | **Dense**(`ItemId`, 레코드당 1개) | **Dense**(cell pointer array, 레코드당 1개) | **Dense**(슬롯 배열, 레코드당 1개) |
| heap/index 구분         | 없음("모든 페이지는 index")                        | 있음(heap page ≠ index page 포맷) | 해당 없음(B-tree 리프에 직접 저장)          | 없음(B+tree 리프에 직접 저장)      |
| 형제 페이지 포인터 위치 | 공통 헤더(`FIL_PAGE_PREV/NEXT`)                    | special space(`BTPageOpaqueData`) | 별도 개념 없음(포인터 배열로 트리 구성)     | 공통 헤더에 고정 필드              |
| 공식 문서               | 사실상 없음(예전 Internals Manual 폐기)            | 있음(Database Page Layout)        | **가장 상세함**(Database File Format)       | —                                  |

**장단점**
- **Sparse(InnoDB)**: directory 공간을 아낄 수 있고 삽입이 그룹 안에서는 `next` 포인터 갱신만으로 끝나지만, 탐색이 "이진탐색+짧은 선형탐색" 2단계라 상수 비용이 붙고 역방향 접근이 불가능하다.
- **Dense(PostgreSQL/SQLite/jsDB)**: 슬롯 배열 자체로 바로 이진탐색이 끝나 구현이 단순하지만, 슬롯이 레코드 수만큼 필요해 공간을 더 쓴다.
- **heap/index 통합(InnoDB/jsDB)**: 별도 heap 저장소가 없어 구조가 단순하고 clustered index로 지역성이 좋지만, secondary index 갱신 비용이 PK 변경에 민감해진다.
- **heap/index 분리(PostgreSQL)**: 인덱스가 가벼워지고(포인터만) 구조가 유연하지만, 별도 저장소 관리 오버헤드가 생긴다(bloat, VACUUM 필요 등).

> 구현 난이도를 고려하여, 별도의 힙을 두거나, InnoDb처럼 sparse의 형태를 두지 않고 SQLite와 비슷한 구조를 결정했다.

### Lock(콘텐츠 락)

|               | InnoDB                             | PostgreSQL                                            | SQLite                         | jsDB                                       |
|---------------|------------------------------------|-------------------------------------------------------|--------------------------------|--------------------------------------------|
| 메타데이터 락 | 뮤텍스 6종 분리                    | 파티션 `BufMappingLock` + 전용 `buffer_strategy_lock` | 단일 `pthread_mutex_t`         | 단일 `globalLatch`                         |
| 콘텐츠 락     | CAS 기반 `rw_lock_t`(S/SX/X 3단계) | CAS 기반 LWLock/전용 구현(2~3단계, 버전별 상이)       | **없음**(파일/WAL 레벨로 위임) | `ReentrantReadWriteLock`(read/write 2단계) |
| 구현 방식     | 커스텀 lock-free                   | 커스텀 lock-free                                      | OS 뮤텍스 위임                 | JDK 표준 락                                |

**장단점**
- **세분화(InnoDB/PostgreSQL)**: 컨텐션을 잘게 분산해 고동시성에 유리하지만, 구현/디버깅 복잡도가 매우 높다(CAS 재시도 루프, 스레드 신원 추적, 재진입 처리 등).
- **단일 락(SQLite/jsDB)**: 구현이 단순하고 정합성 버그 낼 여지가 적지만, 메타데이터 접근이 몰리면 병목이 될 여지가 있다(단, 임계구역이 짧으면 실사용 영향은 제한적).
- **콘텐츠 락 없음(SQLite)**: 버퍼 계층 코드가 훨씬 단순해지지만, 페이지 단위 동시 접근을 지원 못 해 상위(파일/커넥션) 레벨에서 동시성을 희생한다.
- **2단계(jsDB) vs 3단계(InnoDB/PostgreSQL)**: 구현은 단순하지만 hint-bit류 최적화(읽기와 배타적이지 않은 쓰기)를 못 한다 — 지금 jsDB엔 그런 최적화 대상 자체가 없어서 당장은 문제가 안 된다.

> 구현 난이도를 고려하여 Lock 자체를 세부적으로 나누지는 않았다. 다만 SQLite처럼 파일 레벨단위로 관리하는 것도 어려움이 있어 보여 크게 2가지로 Lock을 가져가는 것으로 결정했다.

### LRU

| 항목               | InnoDB                                                     | PostgreSQL                      | SQLite                     | jsDB                                                          |
|--------------------|------------------------------------------------------------|---------------------------------|----------------------------|---------------------------------------------------------------|
| 알고리즘           | Midpoint Insertion(segmented)                              | Clock-sweep(usage counter)      | Pure LRU(단일 리스트)      | Midpoint Insertion(segmented)                                 |
| 자료구조           | 이중연결리스트 + `LRU_old` 포인터                          | 원형 배열 + `nextVictimBuffer`  | 원형 이중연결리스트        | 이중연결리스트 + `midPoint` 포인터                            |
| 스캔 저항          | old/young 서브리스트 + 재접근 시간(`old_blocks_time`) 체크 | 별도의 소형 buffer ring 분리    | 없음                       | old/young 서브리스트 + 재접근 시간(`lruOldBlocksTimeMs`) 체크 |
| 승격 조건          | old 영역에서 시간 조건 만족 후 재접근 시 young으로 이동    | pin될 때마다 usage counter 증가 | 없음(항상 head로 이동)     | old 영역에서 시간 조건 만족 후 재접근 시 young으로 이동       |
| pinned 페이지 처리 | 리스트에 남고 스캔 시 skip                                 | 배열에 남고 skip                | **리스트에서 물리적 제거** | **리스트에서 물리적 제거**                                    |

**장단점**
- **Midpoint Insertion(InnoDB/jsDB)**: old/young 서브리스트와 재접근 시간 체크로 read-ahead/풀스캔에 의한 캐시 오염을 잘 막지만, 구현이 세 방식 중 가장 복잡하다(비율 조정, 서브리스트 경계 유지).
- **Clock-sweep(PostgreSQL)**: 리스트 재배치 자체가 없어(원형 포인터 이동 + usage count 감쇠만) 가장 가볍지만, 진짜 LRU의 근사치일 뿐이고 스캔 저항은 별도의 buffer ring으로 따로 구현해야 한다.
- **Pure LRU(SQLite)**: 구현이 세 방식 중 가장 단순하지만, 스캔 저항 메커니즘이 아예 없어 read-ahead/풀스캔에 캐시 전체가 오염될 수 있다.
- **pinned 페이지를 리스트에 남기는 방식(InnoDB/PostgreSQL)**: evict 스캔 시 pinned 여부를 매번 확인(skip)해야 하는 대신, pin/unpin 자체는 리스트 연산이 없어 저렴하다.
- **pinned 페이지를 리스트에서 물리적으로 빼는 방식(SQLite/jsDB)**: evict 후보를 고를 때 pinned 여부를 확인할 필요가 없어 `removeOldest()`가 단순해지지만, pin/unpin이 호출될 때마다 리스트 연산이 추가로 발생한다.

> InnoDB의 Midpoint Insertion의 형식을 많이 빌렸다. 다만 pinnedPage 처리를 물리적으로 제거하는 방식으로 변경했다.(난이도 고려)
> 일반 LRU를 안쓴 이유는 `Midpoint Insertion` 알고리즘 자체가 복잡해 보이지 않았고, 학습 용도로 적합해 보였기 때문이다.

자세한 코드 딥다이브는 각 엔진별 [lru.md](../ref/MySQL/lru.md) 문서 참고.

### Pin

|              | InnoDB                                       | PostgreSQL                   | SQLite                                           | jsDB                        |
|--------------|----------------------------------------------|------------------------------|--------------------------------------------------|-----------------------------|
| 자료형       | `buf_fix_count`(atomic counter)              | pin refcount(atomic counter) | **없음** — 리스트 멤버십(`pLruNext==0`)으로 판별 | `AtomicInteger pinCount`    |
| LRU와의 관계 | pin 중에도 LRU 리스트 멤버십 유지(skip만 함) | 배열 슬롯 유지(skip만 함)    | pin=리스트에서 제거 그 자체                      | pin=리스트에서 제거 그 자체 |

**장단점**
- **별도 카운터(InnoDB/PostgreSQL/jsDB)**: "몇 번 pin 됐는지"를 정확히 알 수 있어 중첩 pin에 안전하지만, 필드가 하나 더 필요하다.
- **리스트 멤버십으로 대체(SQLite)**: 별도 카운터가 필요 없어 자료구조가 가볍지만, "pin"이라는 상태가 곧 "리스트에 없음"과 동치라 표현력이 떨어진다(예: pin 카운트 자체를 조회할 방법이 없음).

> pinCount자체는 관리를 하지만, skip 하는 방식의 경우 난이도를 고려해서 제외하였다.

---

## 이 프로젝트에서는

- **페이지 구조**: dense 슬롯 배열(PostgreSQL/SQLite 계열)을 택했다. InnoDB의 sparse directory+연결리스트는 공간은 아끼지만 구현 복잡도(그룹 분할/병합, 2단계 탐색)가 이 프로젝트 규모에 비해 과했다.
  - 형제 페이지 포인터를 페이지 헤더에 직접 두는 건 InnoDB식을 따랐다
  - B-tree 전용 special space를 따로 만들 필요 없이 구조가 단순해진다.
- **Lock**: 단일 `globalLatch` + 프레임별 2단계 rw-lock을 택했다. InnoDB/PostgreSQL의 세분화된 lock-free 설계는 컨텐션 분산엔 유리하지만, 그만큼 CAS 재시도/스레드 신원 추적/재진입 처리 같은 복잡도를 감당해야 한다
  - 이 프로젝트 규모에서는 컨텐션보다 정합성과 구현 단순성이 우선이었다. sqlite의 단일 뮤텍스 설계와 같은 절충이다. 다만 sqlite와 달리 페이지 콘텐츠 락(`Frame.latch`)은 유지했다
  - SQLite처럼 상위(파일/커넥션) 레벨에서 동시성을 희생하는 대신, 페이지 단위 동시 읽기/쓰기를 지원하고 싶었기 때문이다.
- **LRU**: InnoDB의 Midpoint Insertion을 택했다. Clock-sweep(PostgreSQL) 대비 구현이 직관적이고, 순수 LRU(SQLite) 대비 read-ahead/풀스캔에 의한 캐시 오염을 막을 수 있기 때문이다.
- **Pin**: `AtomicInteger` 카운터(InnoDB/PostgreSQL식) + pin 시 LRU 리스트에서 물리적 제거(SQLite식)를 조합했다. 카운터가 있어야 중첩 pin을 정확히 추적할 수 있고, 리스트 제거를 병행하면 evict 후보를 고를 때 pinned 여부를 매번 skip 처리할 필요가 없어 `removeOldest()` 구현이 단순해진다.
