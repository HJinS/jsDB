# BUG-043 리프 split/merge 뒤 왼쪽 형제 링크가 갱신되지 않음

- **커밋:** `f8b3607` (PR #83)
- **날짜:** 2026-11-27
- **컴포넌트:** `BTree.kt` — `split`, `handleUnderflow`; `LeafNode.kt` — `linkNewSiblingNode`, `linkNewRightNode`
- **상태:** 수정 완료
- **이슈:** #78

## 증상

역방향 스캔이 리프를 통째로 건너뛰었다. 인덱스 선언과 반대 방향의 `ORDER BY`(역방향 인덱스 스캔)에서 행이 빠졌다.

## 원인

리프는 양방향 연결 리스트인데, 갱신은 오른쪽 링크에만 이루어졌다.

- **split:** `L ⇄ R`이 `L ⇄ N ⇄ R`이 될 때 `L.right`, `N.left`, `N.right`만 설정했다. `R.left`는 그대로 L을 가리켜서, 역방향으로 걸으면 R에서 L로 바로 넘어가 N을 건너뛰었다.
- **merge:** `L ⇄ R ⇄ R2`에서 R을 L에 합칠 때 `L.right = R2`만 설정했다. `R2.left`는 삭제된 R을 계속 가리켰다.

## 수정

- **split:** 기존 오른쪽 이웃 R을 쓰기 잠금으로 가져와 `R.left = N`까지 설정한다(`linkNewSiblingNode`). 새 리프의 잠금을 먼저 push해, R을 가져오다 예외가 나도 새 리프의 잠금이 새지 않게 했다.
- **merge:** 왼쪽 리프의 새 오른쪽 이웃 R2를 가져와 `R2.left = L`을 설정한다(`linkNewRightNode`).

## 테스트

- `BTreeSiblingLinkTest`: 역방향 전체 스캔이 정방향 전체 스캔을 정확히 뒤집은 결과인지 `(키, id)` 쌍으로 비교. split은 삽입 순서 4종 × 크기 3종, merge는 삭제 패턴 5종과 삭제·재삽입 반복.
- #78 때문에 꺼 두었던 역방향 검사를 `BTreeDuplicateKeySeekTest`, `PlanExecutionTest`, `DuplicateKeyScanTest`에서 켰다.

## 남은 사항 (이후 해결)

- split/merge는 왼쪽을 쥔 채 오른쪽을 잠그고, 역방향 `Cursor`는 오른쪽을 쥔 채 왼쪽을 잠근다. 이 교착 가능성은 BUG-045(#84)에서 해결했다.

## 관련

- BUG-045(#84), BUG-046(#88): 형제 리프 잠금 순서
- [btree-latch-crabbing.md](../../docs/index/btree-latch-crabbing.md) "형제 리프 잠금"
