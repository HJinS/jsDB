# BUG-051 잠금 없이 읽은 루트 번호로 읽기·쓰기가 키를 놓침

- **커밋:** 이 문서와 같은 PR(수정, insert의 중복 leaf 잠금 정리)
- **날짜:** 2026-12-08
- **컴포넌트:** `BTree.kt` — `rootPageId`, `latchRoot`(신규), `createRootIfEmpty`(신규), `insertOnce`, `searchLeafNode`, `findExtremeLeafPageId`
- **상태:** 수정 완료
- **이슈:** #92

## 증상

1. **루트 split 도중:** 루트가 split되는 순간 옛 루트 번호로 내려간 연산이 트리의 왼쪽 절반만 보았다.
   - 조회: 오른쪽 새 노드로 옮겨진 키를 찾지 못했다.
   - 범위 없는 역방향 스캔: 옛 루트 쪽 리프를 맨 오른쪽 리프로 알고 시작해 왼쪽 절반만 읽었다.
   - insert: 오른쪽 범위의 키를 왼쪽에 넣어, 그 뒤로는 조회해도 그 키를 찾지 못했다.
2. **빈 트리의 첫 insert:** 두 스레드가 동시에 첫 insert를 하면 둘 다 루트를 만들었고, 나중에 설정된 루트만 남아 다른 쪽 키가 사라졌다.

`DataBase` 잠금은 DML에서 읽기 쪽만 잡으므로 `Table`을 거쳐도 일어난다.

## 원인

`rootPageId`는 이 트리에서 잠금 없이 읽는 유일한 포인터다. 내려갈 때는 부모 잠금을 쥔 채 자식 잠금을 잡고(latch crabbing), 자식을 split하는 쓰기도 그 부모 잠금을 쥐어야 한다. 그래서 자식 번호를 읽은 뒤 그 자식이 split되는 틈은 없다. 루트에는 그런 부모가 없다.

1. 탐색은 `rootPageId`를 읽은 **다음에** 그 페이지를 잠갔고, 잠근 뒤 루트가 그대로인지 확인하지 않았다. 그 사이에 다른 스레드가 루트 R을 split하면, R은 새 루트 N 아래 왼쪽 자식이 된다.
2. 빈 트리에는 잠글 페이지가 없어서, `insertOnce`가 `rootPageId == INVALID_PAGE_ID`를 확인하고 루트를 만드는 사이를 막을 방법이 없었다.

## 수정

- **`latchRoot`:** `rootPageId`를 읽어 그 페이지를 잠근 뒤 다시 읽는다. 같으면 그 잠금을 돌려주고, 다르면 놓고 처음부터 다시 한다. 트리가 비었으면 null.
  - split은 옛 루트의 쓰기 잠금을 쥔 채 `rootPageId`를 바꾼다. 그래서 옛 루트의 잠금을 얻었을 때는 바뀐 값이 이미 보인다.
  - 루트는 커지기만 한다(#99). 그래서 다시 시도하는 횟수는 그 사이에 루트가 split된 횟수를 넘지 않는다.
  - 읽어 둔 옛 루트 번호가 해제된 페이지를 가리키는 일은 없다. 옛 루트는 split 뒤에도 그 층의 맨 왼쪽 노드로 남고, merge는 오른쪽 페이지만 해제한다.
  - `searchLeafNode`와 `findExtremeLeafPageId`가 여기서 시작한다.
- **`createRootIfEmpty`:** 새 리프 페이지를 만든 뒤 `rootPageId`를 compare-and-set(`INVALID_PAGE_ID` → 새 번호)으로 바꾼다.
  - 이긴 스레드: 새 페이지의 잠금을 쥔 채 `onRootChanged`를 부른다. 카탈로그에 루트 번호가 먼저 저장되고 페이지가 아직 준비되지 않은 상태는 보이지 않는다.
  - 진 스레드: 잠금을 놓은 뒤 자기 페이지를 지운다. 페이지 번호는 **잠금을 놓기 전에** 받아 둔다. `PageLock.pageId`는 프레임에서 매번 읽으므로, 놓은 뒤에는 프레임이 쫓겨나 다른 페이지를 가리킬 수 있다. 그러면 남의 페이지를 지우게 된다.
  - 이를 위해 `rootPageId`를 `@Volatile var`에서 `AtomicLong`으로 바꿨다.
- **`insertOnce`:** 맨 앞에서 `createRootIfEmpty`를 부르고 빈 트리 갈래를 지웠다. 모든 insert가 `searchLeafNode`로 내려가 리프 안에서 자리를 찾아 넣는다.
  - 처음 수정에서는 갈래를 남겨 두었고, 이 갈래에 문제가 셋 있었다. 진 스레드가 `insertAt(0)`으로 키를 맨 앞에 넣어 순서가 뒤집혔다. 루트를 잠금 없이 다시 읽어 `changeRootPageId`로 옛 페이지로 되돌릴 수 있었다. split된 뒤라면 내부 노드에 리프 형식으로 쓸 수 있었다.
- **정리:** `insertOnce`가 `searchLeafNode`가 이미 쥔 리프를 `fetchPage`로 한 번 더 잡고 있었다. 잠금이 재진입 가능하고 둘 다 닫혀서 결과는 맞았다. delete·update처럼 `lockManager.last`를 쓰도록 바꿨다.

B-link tree(Lehman–Yao)는 검토했지만 쓰지 않았다. 잠금 없이 읽는 포인터가 루트 하나뿐이라, 노드 형식(high key, 오른쪽 링크)과 모든 탐색 경로를 바꿀 이유가 없었다.

## 테스트

타이밍에 맡기는 스트레스 테스트로는 거의 재현되지 않아서, `spyk(StorageManager)`로 실행 순서를 고정했다(`BTreeRootRaceTest`).

- **루트 split:** 경쟁 스레드가 옛 루트의 `fetchPage`에 들어가는 순간 멈춘다. 그 사이에 루트를 split한 뒤 풀어 준다. 조회, 범위 없는 역방향 스캔, insert 세 경우. 수정 전에는 셋 다 실패했다(키 누락, 절반만 스캔, 잘못된 쪽에 insert).
- **빈 트리:** 두 스레드가 둘 다 루트 페이지를 만든 뒤 진행하게 한다. 두 키가 정렬된 채 모두 남아야 한다. 수정 전에는 키 하나가 사라졌다. 갈래를 남긴 중간 수정에서는 6번 중 3번 `[2, 1]`로 실패했다.

## 남은 사항

- #95: merge가 지우는 오른쪽 페이지의 드문 `PAGE_IN_USE`. → BUG-052(#95)에서 해결.

## 관련

- BUG-047(#90): `rootPageId`를 `@Volatile`로 바꾸고 #92를 남은 사항으로 둠
- BUG-049(#99): 루트 축소를 없앰. 루트가 커지기만 한다는 전제가 여기서 나옴
- [btree-latch-crabbing.md](../../docs/index/btree-latch-crabbing.md)
