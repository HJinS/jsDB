## B-tree 인덱스 동시성 — Latch Crabbing

> [buffer-pool-manager.md](../buffer-pool/buffer-pool-manager.md)가 "버퍼 프레임 하나를 어떻게 잠그는가"를 다뤘다면, 이 문서는 한 단계 위 질문이다.
>
> - **B-tree를 루트에서 리프까지 내려가며 여러 페이지를 순회할 때, 그 페이지들의 락을 어떤 순서로 잡고 놓는가.**
> - 이 기법을 보통 Latch Crabbing(= lock coupling, hand-over-hand locking)이라고 부른다.

- InnoDB(낙관/비관 2-모드, `mtr` 배치 해제) → **[ref/MySQL/latch-crabbing.md](../ref/MySQL/latch-crabbing.md)**
- PostgreSQL(Lehman & Yao, coupling 회피) → **[ref/PostgreSQL/latch-crabbing.md](../ref/PostgreSQL/latch-crabbing.md)**
- SQLite(애초에 불필요) → **[ref/SQLite/latch-crabbing.md](../ref/SQLite/latch-crabbing.md)**

### 교과서적 정의

락을 들고 자식으로 내려간 뒤, 그 자식이 "안전(safe)"하다고 판단되면 — 즉 지금 하려는 연산(삽입/삭제)이 이 노드에서 split/merge를 유발하지 않을 것이 확실하면 — 조상들의 락을 전부 풀어버리는 방식이다. 안전하지 않으면 조상 락을 계속 쥔 채로 더 내려간다(나중에 split/merge가 위쪽까지 전파될 수도 있으니).

### 결정 - Latch Crabbing의 정석에 가까운

학습용으로 시작한 프로젝트 이다 보니, 성능적인 우선순위보다는 난이도와, 기본 언리를 공부 할 수 있는지를 기준으로 결정하였다.

[LockManager.kt](../../src/main/kotlin/index/btree/LockManager.kt), [BTree.kt](../../src/main/kotlin/index/btree/BTree.kt) `searchLeafNode`, `releaseAboveParentIfSafe`, [LeafNode.kt](../../src/main/kotlin/index/btree/node/LeafNode.kt)·[InternalNode.kt](../../src/main/kotlin/index/btree/node/InternalNode.kt) `isSafeNode`

#### 내부 노드는 한 단계 늦게, 자식을 읽은 뒤 판단한다 (#96-c)

내부 노드가 split 때문에 받게 되는 것은 리프의 `(key, value)`가 아니라 **자식이 split되며 올려 보내는 `(승격 키, page id)`**다. 그래서 내부 노드가 안전한지는 그 아래 자식을 읽어야 알 수 있다. 처음에는 리프의 key로 판단했는데, 작은 키로 내려가면 큰 승격 키가 들어가지 않는 부모도 안전하다고 보고 그 위를 풀었고, split이 그 부모까지 올라가면 이미 풀린 조상에 써야 했다.

```kotlin
// BTree.kt — searchLeafNode() 하향 탐색 루프
is InternalNode -> {
    releaseAboveParentIfSafe(currentNode, lockManager, operationMode) // 부모가 이 노드의 승격 키를 받을 수 있으면 부모 위를 해제
    val nextLock = storageManager.fetchPage(nextPageId, lockManager.lockMode)
    lockManager.push(nextLock)                                         // 자식은 잡은 채로 다음 회차에 판단
}
is LeafNode -> {
    if (currentNode.isSafeNode(operationMode, key, value)) lockManager.releaseAncestor(currentLock) // 리프만으로 충분
    else releaseAboveParentIfSafe(currentNode, lockManager, operationMode)
}
```

- 루트는 위에 잡은 부모가 없으므로 판단할 것이 없다. 루트는 루프 전에 `latchRoot`로 잡아 둔다(아래 [루트는 잠근 뒤 다시 확인한다](#루트는-잠근-뒤-다시-확인한다-92) 참고).
- 부모 자신은 계속 쥔다. 지금 노드가 split되면 부모는 어차피 바뀌기 때문이다.
- SELECT 경로(`search`, `traverse`, `findExtremeLeafPageId`)는 판단 없이 항상 조상을 푼다.

연산 종류별 "안전"은 노드마다 다르게 정의된다.

| 연산 | 리프 `isSafeNode(mode, key, value)` | 내부 노드 `isSafeNode(mode) { 자식의 promotionKey }` |
|---|---|---|
| INSERT | `(key, value)`가 split 없이 들어감 | 자식의 승격 키가 들어감(`canTakeDownlink`), 또는 자식이 너무 작아 split할 수 없음(null) |
| DELETE | 키가 남음(`hasSurplusKey`) | 키가 남음 |
| UPDATE | 둘 다(제자리 교체인지 delete+insert인지 아직 모름) | 둘 다 |
| SELECT | 항상 | 항상 |

- `Node.promotionKey`는 지금 split하면 부모로 올라갈 키다. split이 실제로 고르는 지점(`promotionKeyIdx`)으로 계산하므로 판단과 split이 어긋나지 않는다.
- `InternalNode.canTakeDownlink`는 split이 승격 키를 부모에 넣기 직전의 확인(#96-b)과 같은 함수다. 둘의 기준이 다르면, 내려갈 때 풀어 버린 부모를 split이 바꿔야 하는 일이 다시 생긴다.
- 승격 키를 찾으려면 자식의 레코드를 훑어야 하므로, 람다로 넘겨 INSERT와 UPDATE(키가 남을 때)에서만 계산한다.

`LockManager.releaseAncestor()`(`LockManager.kt`)는 지금 쥔 락 큐에서 **가장 최근 것만 남기고 그 앞의 조상들을 순서대로(FIFO) `close()`**한다

```kotlin
// LockManager.kt
fun releaseAncestor(lock: PageLock): PageLock {
    while (lockQueue.isNotEmpty() && lockQueue.first() !== lock) lockQueue.removeFirst().close()
    return lockQueue.first()
}
```

`PageLock.downgradeLock()`은 이 흐름과는 별개로, write로 내려갔다가 실제로는 읽기만 하면 되는 것으로 판명 났을 때 write → read로 낮추는 용도다(락 해제/재획득 없이 단일 호출로 전환).

### 형제 리프 잠금 - 쓰기 쪽은 기다리지 않는다 (#84)

하향 탐색은 언제나 위에서 아래로 잠그지만, 리프 레벨에서는 옆으로도 잠근다.

- **Cursor**(범위 스캔): 현재 리프를 쥔 채 다음 리프를 잡고 나서 현재 리프를 놓는다(hand-over-hand). 정방향이면 왼쪽 → 오른쪽, 역방향이면 오른쪽 → 왼쪽.
- **split**: 리프 L을 쥔 채 기존 오른쪽 이웃 R을 잡는다(`R.left`를 새 리프로 바꿔야 하므로, #78).
- **underflow**: 리프 C를 쥔 채 왼쪽·오른쪽 형제를 잡고, merge하면 삭제되는 리프의 오른쪽 이웃 R2까지 잡는다.

방향이 서로 반대인 쌍이 생기므로(예: split은 L → R, 역방향 Cursor는 R → L), 양쪽 모두 쥔 채로 기다리면 교착한다. 읽기 latch는 소유자가 기록되지 않아 JVM 교착 감지에도 잡히지 않는다.

규칙은 **쓰기 쪽은 형제를 기다리지 않고 시도만 한다**(`StorageManager.tryFetchPage`)이다. Cursor는 그대로 두므로, 스캔이 중복·누락 없이 읽는 성질도 유지된다.

| 위치 | 못 잡으면 |
|---|---|
| split의 R | 아무것도 바꾸기 **전에** `SiblingBusyException` → 잠금을 모두 놓고, 그 페이지가 풀릴 때까지 기다린 뒤(아무것도 쥐지 않고 기다리므로 교착 없음) insert를 처음부터 다시(#88). update는 옛 항목을 이미 지웠으므로 insert로 마무리 |
| underflow의 형제 | 없는 것으로 취급 |
| merge의 R2 | `merge()` **전에** 시도. 실패하면 그 형제와는 merge하지 않음 |
| 형제가 바쁘거나, 합치면 한 페이지를 넘어서(#89) 하나도 못 씀 | 재조정을 건너뛰고 멈춤. underflow 노드가 남아도 트리는 올바르고, 다음 delete가 다시 시도 |
| 형제가 아예 없음(부모의 자식이 하나뿐) | 바쁜 게 아니므로 부모로 올라가 부모를 재조정(#88) |

경합이 없으면 시도가 실패할 일이 없으므로, 단일 스레드에서의 동작은 기다리며 잡던 때와 같다.

Lehman-Yao(PostgreSQL)처럼 Cursor 쪽에서 해결하지 않은 이유: 그 방식은 "항목은 오른쪽으로만 옮겨지고, 삭제된 페이지는 바로 재사용되지 않는다"는 전제가 필요한데, 이 트리는 redistribute가 양방향이고 해제 페이지를 즉시 재사용한다(#82).

### 재조정은 위쪽을 다시 잡지 않는다 (#99)

다른 스레드는 모두 위에서 아래로 잠근다. 그래서 **아래쪽 페이지를 쥔 채 위쪽 페이지를 기다리면** 교착할 수 있다. delete와 update 뒤의 재조정에서 이런 경로가 세 곳 있었고, 모두 없앴다(BUG-049).

| 경로 | 예전 | 지금 |
|---|---|---|
| 구분 키 갱신 | 리프의 첫 키를 지우면 조상의 구분 키를 고쳤고, 조상이 풀려 있으면 리프를 쥔 채 다시 잡았다 | 갱신하지 않는다. 탐색에는 `왼쪽 < 구분 키 ≤ 오른쪽` 경계만 필요해서, 구분 키가 예전 값으로 남아도 결과가 올바르다 |
| merge 뒤 부모 | 한 단계 올라가면 현재 노드가 underflow인지 보기 **전에** 부모부터 다시 잡았다 | underflow가 아니면 거기서 멈춘다. underflow면 내려올 때 쥔 부모 잠금을 그대로 쓴다 |
| 루트 축소 | 루트에 자식이 하나만 남으면 루트 페이지를 지웠다. 루트에는 보호해 주는 부모가 없어 기다리던 스레드와 엉켰다 | 루트 페이지는 지우지 않는다. 트리 높이는 줄지 않고, 다 비우면 빈 리프가 루트로 남는다 |

"부모를 다시 잡을 필요가 없다"는 crabbing 규칙에서 나온다. 내려갈 때 조상을 푸는 조건이 "키가 남는다"(DELETE의 `hasSurplusKey`)이므로, 부모가 풀려 있으면 그 아래 노드는 underflow일 수 없다. underflow인데 부모를 WRITE로 쥐고 있지 않으면 규칙이 깨진 것이므로 `INVALID_TRACE_OBJECT`를 던진다.

`delete`와 `update`는 `LockManager(...).use { }`로 감싸서, 중간에 예외가 나도 쥔 잠금과 pin을 모두 놓는다(#89). 예전에는 `insert`만 그랬다.

### 루트는 잠근 뒤 다시 확인한다 (#92)

부모 잠금을 쥔 채 자식을 잠그므로, 자식 번호를 읽은 뒤 그 자식이 split되는 틈은 없다. 루트만 예외다. 루트 번호(`rootPageId`)는 잠금 없이 읽는 유일한 포인터라서, 번호를 읽고 그 페이지를 잠그는 사이에 루트가 split될 수 있다. 그러면 잠근 페이지는 이제 트리의 왼쪽 절반일 뿐이다(BUG-051).

[BTree.kt](../../src/main/kotlin/index/btree/BTree.kt) `latchRoot`, `createRootIfEmpty`

```kotlin
// BTree.kt — latchRoot()
while (true) {
    if (rootPageId.get() == INVALID_PAGE_ID) return null
    val rootLock = storageManager.fetchPage(rootPageId.get(), lockMode)
    if (rootLock.pageId == rootPageId.get()) return rootLock // 잠근 뒤에도 루트면 진행
    rootLock.close()                                         // 그 사이 split됐으면 놓고 다시
}
```

- **잠근 뒤 다시 읽으면 충분한 이유:** split은 옛 루트의 쓰기 잠금을 쥔 채 `rootPageId`를 바꾼다. 그래서 옛 루트의 잠금을 얻은 시점에는 바뀐 값이 이미 보인다.
- **끝나는 이유:** 루트는 커지기만 한다(#99). 다시 시도하는 횟수는 그 사이에 루트가 split된 횟수를 넘지 않는다.
- **옛 번호가 해제된 페이지를 가리키지 않는 이유:** 옛 루트는 split 뒤에도 그 층의 맨 왼쪽 노드로 남고, merge는 오른쪽 페이지만 해제한다.
- **쓰이는 곳:** `searchLeafNode`(조회, insert, delete, update, 범위가 있는 스캔)와 `findExtremeLeafPageId`(범위 없는 스캔)가 여기서 시작한다.

빈 트리에는 잠글 페이지가 없다. 그래서 첫 루트는 `createRootIfEmpty`가 compare-and-set으로 한 번만 정한다.

| 스레드 | 하는 일 |
|---|---|
| 이긴 쪽 | 새 리프의 잠금을 쥔 채 `onRootChanged`를 불러 카탈로그에 저장한 뒤 놓는다 |
| 진 쪽 | 잠금을 놓고 자기 페이지를 지운다. 페이지 번호는 놓기 전에 받아 둔다(놓은 뒤에는 프레임이 다른 페이지에 다시 쓰일 수 있다) |

`insertOnce`는 맨 앞에서 이 함수를 부르고, 그 뒤로는 빈 트리든 아니든 같은 하향 경로로 키를 넣는다. 빈 트리용 갈래를 따로 두면, 그 갈래가 다시 잠금 없이 읽은 루트로 판단하게 된다.

B-link tree(Lehman–Yao)는 쓰지 않았다. 잠금 없이 읽는 포인터가 루트 하나뿐이라, high key와 오른쪽 링크를 페이지 형식에 넣고 모든 탐색 경로를 바꿀 이유가 없다.

### 비교

|                   | InnoDB                                   | PostgreSQL                             | SQLite                           | jsDB                                |
| ----------------- | ---------------------------------------- | -------------------------------------- | -------------------------------- | ----------------------------------- |
| 전략              | 2-모드(낙관/비관) 배치 해제              | coupling 회피(right-link로 사후 복구)  | **불필요**(단일 스레드만 순회)   | 레벨마다 `isSafeNode()` 실시간 판단 |
| 안전성 판단 시점  | 연산 시작 전 미리(모드 선택)             | 판단 자체가 없음(detect-and-recover)   | 해당 없음                        | 매 레벨, 자식을 읽은 뒤 그 부모를(리프는 자기 자신을 먼저) |
| 실패 시           | 낙관적 실패 → 비관적으로 처음부터 재탐색 | 실패 개념 없음(항상 성공, 필요시 우회) | 해당 없음                        | 형제 리프가 바쁘면 split은 처음부터 재시도, underflow는 재조정 생략 |
| 최대 동시 보유 락 | O(트리 높이) (비관 모드)                 | 보통 2개, ascent 시 최대 3개           | 0 (트리 전체가 커넥션 뮤텍스 뒤) | O(안전하지 않은 조상 수)            |

### 장단점

- **InnoDB식(미리 정한 낙관/비관 + 재시도)**: 대부분의 삽입/삭제가 split을 유발하지 않는다는 경험적 사실을 이용해 "일단 가볍게, 실패하면 무겁게"로 평균 비용을 낮춘다. 다만 실패 시 루트부터 재탐색하는 비용이 있고, 모드 선택 로직 자체가 복잡하다.
- **PostgreSQL식(coupling 회피)**: 락을 아예 겹쳐 쥐지 않아 데드락 가능성 자체가 구조적으로 줄고 락 보유 시간이 최소화되지만, high key/right-link라는 알고리즘적 장치를 페이지 포맷에 내장해야 해서 구현 복잡도가 가장 높다.
- **SQLite식(불필요)**: B-tree 코드가 가장 단순해지지만, 커넥션 전체가 사실상 직렬화되어 있다는 전제를 깔고 가는 것이라 진짜 병렬 B-tree 순회 자체가 불가능하다.
- **jsDB식(교과서적 crabbing)**: 구현이 직관적이고 안전성 판단이 노드 단위로 정확하지만, InnoDB의 "낙관적 우선 시도"가 주는 이점(대부분의 경우 조상 락을 아예 잡을 필요조차 없이 빠르게 통과하는 최적화)은 없다 — 매번 자식을 lock하고 나서야 안전성을 검사한다.
