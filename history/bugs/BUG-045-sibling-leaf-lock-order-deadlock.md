# BUG-045 쓰기와 Cursor 스캔이 형제 리프를 반대 순서로 잡아 교착

- **커밋:** `193a5ea` (PR #86)
- **날짜:** 2026-11-29
- **컴포넌트:** `BTree.kt` — `split`, `insert`, `update`, `handleUnderflow`; `BufferPoolManager.kt`, `StorageManager.kt` — `tryFetchPage`(신규)
- **상태:** 수정 완료 (재시도 방식은 BUG-046에서 다시 고침)
- **이슈:** #84

## 증상

같은 B-tree에서 쓰기(insert/delete/update)와 범위 스캔(`Cursor`)이 동시에 돌면 모든 스레드가 `fetchPage`에서 영원히 멈췄다.

## 원인

리프 레벨에서 형제를 잡는 방향이 서로 반대였다.

- **Cursor:** 현재 리프를 쥔 채 이웃을 잡는다. 정방향은 왼쪽 → 오른쪽, 역방향은 오른쪽 → 왼쪽.
- **split:** 리프 L을 쥔 채 오른쪽 이웃 R을 잡는다(BUG-043).
- **underflow:** 리프를 쥔 채 왼쪽·오른쪽 형제를 잡고, merge하면 그 오른쪽 이웃 R2까지 잡는다.

쓰기가 A를 쥐고 B를 기다리는 동안 Cursor가 B를 쥐고 A를 기다리면 교착한다. 읽기 잠금은 소유자가 기록되지 않아 JVM 교착 감지에도 잡히지 않았다.

## 수정

쓰기 쪽은 형제를 **기다리지 않고 시도만** 한다(`tryFetchPage`: latch를 `tryLock`으로만 잡고, 실패하면 pin을 되돌리고 `null`). Cursor는 그대로 두어 스캔이 중복·누락 없이 읽는 성질을 유지한다.

| 위치 | 못 잡으면 |
|---|---|
| split의 R | 아무것도 바꾸기 **전에** `SiblingBusyException`. 잠금을 모두 놓고 insert를 처음부터 다시 |
| underflow의 형제 | 없는 것으로 취급 |
| merge의 R2 | `merge()` 전에 시도. 실패하면 그 형제와는 merge하지 않음 |
| 형제를 하나도 못 씀 | 재조정을 건너뜀. underflow 노드가 남아도 트리는 올바름 |

update는 옛 항목을 이미 지운 뒤 split하므로, 다시 돌리지 않고 insert로 마무리한다.

## 테스트

- `BufferPoolTryFetchTest`: 아무도 안 잡은 페이지, 다른 스레드가 WRITE/READ로 잡은 페이지, 같은 스레드의 재진입.
- `BTreeConcurrentScanTest`: 쓰기 3종 × 스캔 방향 2종. 수정 전에는 insert 역방향, update 역방향, delete 양방향이 멈췄다.

## 남은 사항 (이후 해결)

- 재시도가 `Thread.yield()` 2000번 뒤 포기하는 방식이라 정상 경합에서도 실패할 수 있었다 → BUG-046(#88).
- 리프를 쥔 채 부모를 다시 잡는 경로(`propagateSeparatorUpdate`, `handleUnderflow`의 parent refetch)가 남아 있었다 → BUG-049(#99).

## 관련

- [btree-latch-crabbing.md](../../docs/index/btree-latch-crabbing.md) "형제 리프 잠금 - 쓰기 쪽은 기다리지 않는다"
