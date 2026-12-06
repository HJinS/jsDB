# BUG-042 중복 키 범위 스캔이 첫 중복이 아닌 곳에서 시작

- **커밋:** `a4da04d` (PR #81 merge)
- **날짜:** 2026-11-26
- **컴포넌트:** `SlottedPage.kt`, `Node.kt` — `lowerBound`(신규); `BTree.kt` — `searchLeafNode`, `findSearchPosition`
- **상태:** 수정 완료
- **이슈:** #77

## 증상

비고유 인덱스에서 같은 키가 여러 리프에 걸쳐 있을 때, 그 키로 정확히 시작하는 범위 스캔이 앞쪽 중복을 건너뛰었다. 같은 스캔을 쓰는 `updateWhere`/`deleteWhere`도 일부 행을 빠뜨렸다.

## 원인

`SlottedPage.binarySearch`는 같은 키가 여러 개면 아무 위치에서나 멈춘다.

- **내부 노드:** 구분 키와 정확히 일치하면 오른쪽 자식(`idx + 1`)으로 내려가서, 왼쪽 리프에 있는 앞쪽 중복을 통째로 놓쳤다.
- **리프:** 중복의 중간에서 시작해 그 앞의 중복을 놓쳤다.

## 수정

- `SlottedPage.lowerBound` / `Node.lowerBound`: 키 이상인 **첫** 슬롯을 찾는다.
- `searchLeafNode`에 `lowerBound` 옵션을 추가했다. 내부 노드는 같은 구분 키를 만나면 왼쪽 자식으로 내려가고, 리프는 첫 중복에서 멈춘다.
- 이 옵션은 범위 스캔의 시작점(`findSearchPosition`)에서만 켠다. 삽입/삭제 경로는 바뀌지 않는다.
- 역방향 seek도 같은 위치에서 한 칸 앞(첫 중복 직전)부터 시작하므로 맞다.

## 테스트

- `BTreeDuplicateKeySeekTest`: 키 순서/섞은 순서/한 키가 리프 여러 개를 채운 트리에서 정·역방향 seek 위치.
- `DuplicateKeyScanTest`: 중복 10~500개, 600행 × 인덱스 4종 × bound 조합 전부.
- 수정을 반쪽씩(리프만 / 내부 노드만) 적용하면 각각 9개가 실패한다. 두 부분 모두 필요하다.

## 관련

- BUG-043(#78): 역방향 스캔이 리프를 건너뛰던 문제. 이 수정의 역방향 테스트 일부는 #78 수정 뒤에 켰다.
- [range-scan-design.md](../../docs/index/range-scan-design.md) "`findSearchPosition` — seek 위치 계산"
