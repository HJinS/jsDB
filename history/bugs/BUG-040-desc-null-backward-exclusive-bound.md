# BUG-040 DESC NULL 미포함 하한의 역방향 스캔이 전체 행을 반환

- **커밋:** `2365cd6` (PR #80)
- **날짜:** 2026-11-26
- **컴포넌트:** `Table.kt` — `selectByRange`
- **상태:** 수정 완료
- **이슈:** 없음 (#76 회귀 테스트를 만들다 발견)

## 증상

DESC 컬럼의 `NULL`을 **미포함 하한**으로 두고 역방향으로 스캔하면 빈 결과여야 하는데, 전체 행을 반환했다.

## 원인

정지 쪽 bound는 `serializeUpper`로 만드는데, DESC NULL 그룹은 트리의 오른쪽 끝이라 successor가 없어 `null`이 나온다. `selectByRange`는 이 `null`을 "정지 조건 없음"으로 처리해 끝까지 읽었다.

- FORWARD의 포함 상한이라면 "끝까지"가 맞다.
- BACKWARD의 미포함 하한이면 그 그룹보다 큰 것만 남아야 하는데, 그런 것은 없다. 남는 행이 없다.

## 수정

정지 bound가 있는데 `null`로 직렬화되고 방향이 BACKWARD면 빈 결과를 반환한다. FORWARD는 기존처럼 끝까지 읽는다.

플래너는 NULL bound를 만들지 않으므로, Table API를 직접 쓸 때만 닿는 경우다.

## 테스트

`PrefixRangeScanTest`(BUG-041과 같은 PR)의 bound 조합 검사에 포함된다.

## 관련

- BUG-041: 같은 PR의 #76
- [range-scan-design.md](../../docs/index/range-scan-design.md) "상한이 없는 경우"
