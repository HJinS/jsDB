# BUG-049 재조정이 조상을 다시 잡거나 루트 페이지를 지워 교착

- **커밋:** `6e2c72d` (PR #100)
- **날짜:** 2026-12-05
- **컴포넌트:** `BTree.kt` — `propagateSeparatorUpdate`(삭제), `handleUnderflow`, `checkUnderflow`, `rootPageId`
- **상태:** 수정 완료
- **이슈:** #99, #94

## 증상

- delete와 키를 바꾸는 update 뒤의 재조정이 동시에 도는 스캔·조회와 교착했다(#94).
- 루트 페이지를 지우면서 `PAGE_IN_USE`나 `INVALID_PAGE_TYPE`이 났다.

## 원인

세 곳 모두 **아래쪽 페이지를 쥔 채 위쪽 페이지를 기다리거나 지웠다.** 다른 스레드는 모두 위에서 아래 순서로 잠그기 때문에 서로 기다리게 된다.

1. **`propagateSeparatorUpdate`:** 리프의 첫 키를 지우면 조상의 구분 키를 고쳤고, 조상이 풀려 있으면 리프를 쥔 채 조상을 다시 잡았다. 그런데 탐색에는 `왼쪽 < 구분 키 ≤ 오른쪽` 경계만 필요해서, 구분 키가 예전 값으로 남아도 결과는 올바르다. 이 함수를 넣은 #33/#34의 실제 원인은 테스트 버그였다(BUG-027 정정 참고).
2. **`handleUnderflow`의 부모 다시 잡기:** merge 뒤 한 단계 올라가면, 현재 노드가 underflow인지 보기 **전에** 부모부터 잡았다. 내려갈 때 조상을 푸는 조건이 "키가 남는다"이므로, 부모가 풀려 있으면 현재 노드는 underflow일 수 없다. 계측해 보니 테스트 전체에서 98번 실행됐고 98번 모두 부모를 쓰지 않았다.
3. **루트 축소:** 루트에 자식이 하나만 남으면 루트 페이지를 지웠다. 루트에는 보호해 주는 부모가 없어서, 그 페이지를 기다리던 스레드가 pin을 쥐고 있거나(`PAGE_IN_USE`), 깨어나 지워진 페이지를 읽거나(`INVALID_PAGE_TYPE`), 새 루트와 옛 루트를 반대 순서로 기다렸다(교착).

## 수정

- `propagateSeparatorUpdate`와 그 호출 두 곳을 지웠다. 갱신하지 않는 이유는 주석으로 남겼다.
- `handleUnderflow`
  - 현재 노드가 underflow가 아니면 부모를 건드리지 않고 끝낸다.
  - underflow면 trace에 있는 부모 잠금을 그대로 쓴다. WRITE로 쥐고 있지 않으면 crabbing 규칙의 버그이므로 `INVALID_TRACE_OBJECT`를 던진다.
  - 루트 처리 블록을 지웠다. 루트는 키가 0개(자식 하나)가 돼도 페이지를 지우지 않는다.
- `checkUnderflow`: 리프 루트는 재조정하지 않는다. 트리를 다 비우면 빈 리프가 루트로 남는다.

## 이 변경의 비용

트리 높이가 줄지 않는다. 키를 거의 다 지우면 "자식 하나짜리 노드"가 가장 높았을 때의 높이만큼 남는다. 낭비는 트리당 페이지 몇 개이고, 다시 insert하면 그 노드들을 그대로 쓴다. PostgreSQL도 루트를 줄이지 않고 "fast root"로 탐색 시작점을 따로 둔다.

## 테스트

- `BTreeRebalanceLockOrderTest`: 구분 키가 예전 값인 상태의 검색·스캔·재삽입, 거의/전부 지운 3단 트리의 루트 id 유지와 재삽입, 키가 0개인 내부 노드를 지나는 `lowerBound`, 쓰기 1~3개와 조회 3개의 동시 실행. 쓰기 3개짜리는 수정 전 10번 모두 교착했다.
- `BTreeConcurrentScanTest`: 키를 바꾸는 update 쓰기 스레드 추가(#94 재현).

## 남은 사항

- #95: merge가 지우는 오른쪽 페이지의 드문 `PAGE_IN_USE`(리프 merge 약 7100번 중 1번). → BUG-052(#95)에서 해결.
- 리프 redistribute의 `PAGE_FULL` → BUG-050(#96)에서 해결.

## 관련

- BUG-027: 원인 정정(이 PR에서 추가)
- BUG-045(#84) "범위 밖"에 남아 있던 부모 다시 잡기 경로
- [btree-latch-crabbing.md](../../docs/index/btree-latch-crabbing.md)
