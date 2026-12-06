# BUG-046 형제 리프가 바쁘면 insert/update가 몇 밀리초 만에 포기

- **커밋:** `d4a282a` (PR #91)
- **날짜:** 2026-11-29
- **컴포넌트:** `BTree.kt` — `insert`, `update`, `split`, `handleUnderflow`, `waitUntilFree`(신규)
- **상태:** 수정 완료
- **이슈:** #88 (PR #86 리뷰)

## 증상

BUG-045의 재시도 방식 때문에, 형제 리프가 바쁘면 insert/update가 정상 상황에서도 `SIBLING_LOCK_RETRY_EXHAUSTED`로 실패했다. 그 밖에 리뷰에서 세 가지가 더 나왔다.

## 원인과 수정

| 항목 | 수정 전 | 수정 후 |
|---|---|---|
| 재시도 | `Thread.yield()` 2000번 뒤 포기 | 잠금을 모두 놓은 상태에서 바빴던 페이지가 **풀릴 때까지 기다린 뒤** 처음부터 다시 |
| 형제가 없는 경우 | 형제를 못 쓰면 무조건 재조정 중단 | 형제가 **바빠서** 건너뛴 경우만 중단. 형제가 아예 없으면 부모로 올라가 재조정 |
| update 마무리 | 상한을 넘으면 지운 항목을 잃음 | 기다리므로 상한 초과로 실패하지 않음 |
| split 잠금 누수 | `newPage`만 `try`로 감쌈 | `node.split()`도 감싸서 아직 push하지 않은 이웃의 잠금이 새지 않음 |

- `SiblingBusyException(pageId)`가 바빴던 페이지 번호를 담고, `waitUntilFree(pageId)`가 그 페이지를 WRITE로 기다렸다가 바로 놓는다.
- 아무것도 쥐지 않고 기다리므로 교착이 생길 수 없다.
- Cursor는 `step()` 사이에도 리프를 쥐고 있어 "바쁨"이 읽는 쪽이 처리하는 만큼 오래갈 수 있다. 그래서 횟수 상한 대신 기다리는 방식으로 바꿨다. `RETRY_LIMIT`과 `SIBLING_LOCK_RETRY_EXHAUSTED`는 지웠다.

## 테스트

`BTreeSiblingRetryTest`: 다른 스레드가 형제의 잠금을 500ms 쥔 상태에서 insert의 split, update의 split, 형제가 바빠 자식 하나로 남은 내부 노드의 복구. 셋 다 수정 전에는 실패했다.

## 관련

- BUG-045(#84): 형제 잠금을 시도만 하게 바꾼 원래 수정
- [btree-latch-crabbing.md](../../docs/index/btree-latch-crabbing.md) "형제 리프 잠금"
