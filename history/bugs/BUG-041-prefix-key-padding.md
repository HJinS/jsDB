# BUG-041 prefix 검색 키의 padding이 그룹의 하한 역할을 못 함

- **커밋:** `a62069c` (PR #80)
- **날짜:** 2026-11-26
- **컴포넌트:** `MultiColumnKeySerializer.kt` — `serialize`, `deserialize`
- **상태:** 수정 완료
- **이슈:** #76

## 증상

`(a ASC, b DESC)` 같은 인덱스에서 `[a]`만으로 시작하는 범위 스캔이 `a`가 같은 일반 값 행을 건너뛰거나, 다음 그룹의 행을 섞었다.

## 원인

prefix 키는 빠진 컬럼 자리에 그 컬럼의 NULL 바이트(ASC `0x00`, DESC `0xFF`)를 padding으로 붙였다.

- NULL 바이트는 "정렬 위치"이고, padding은 "그룹의 하한"이어야 한다. 둘은 역할이 다르다.
- DESC의 NULL `0xFF`는 일반 값(`0xFE…`)보다 뒤라서, 하한이 아니라 그룹 중간 이후를 가리켰다.

## 수정

- `serialize`: 빠진 컬럼에 아무것도 붙이지 않는다. 바이트 배열은 자기로 시작하는 더 긴 배열보다 항상 작고, 컬럼 인코딩은 terminator로 끝나므로 prefix 그대로가 그룹의 하한이다.
- 저장 키는 항상 전체 컬럼이라 이 분기를 타지 않는다. **저장 데이터와 기존 DB 파일은 바뀌지 않는다.** prefix 키가 저장 키와 바이트까지 같아지는 일도 없어졌다.
- `deserialize`: 바이트를 다 읽으면 멈춘다. prefix 키 `[1]`이 `[1, null]`이 아니라 `[1]`로 돌아온다.

## 테스트

- `PrefixKeyTest`: ASC/DESC 조합과 3컬럼에서 prefix 키가 그룹의 모든 키보다 엄격히 앞에 오는지, 다른 그룹과의 순서, `deserialize` 왕복.
- `PrefixRangeScanTest`: 인덱스 5종 × bound 조합 약 3700개 × 정/역방향, 정답은 행에서 직접 계산.
- 옛 `0xFF` padding이나 `0x00` padding으로 되돌리면 새 테스트가 각각 실패한다.

## 관련

- BUG-037: NULL을 DESC에서도 `0x00`으로 인코딩하던 버그. 그때 padding도 DESC면 `0xFF`로 맞췄는데, 그 부분이 이 버그였다.
- [range-scan-design.md](../../docs/index/range-scan-design.md) "NULL 정렬 위치"
