# BUG-027 Missing BTree downlink update - 삭제 시에 부모 downlink 업데이트 누락

- **커밋:** `b4824a8`
- **날짜:** 2026-08-12
- **컴포넌트:** `BTree.kt` — , `delete`, `search`, `searchLeafNode`, `split`, `handleUnderflow`
- **상태:** 수정 완료 — 원인 분석 정정, 수정 1·2는 #99에서 제거 (아래 "정정" 참고)

## 증상
issue #33
BTreeTest를 돌릴때 간헐적으로 테스트가 실패함. 예상 key를 정상적으로 찾지 못하는 현상


## 원인
여러가지 원인이 복합적으로 있음.
1. 삭제 시에 LeafPage의 0번 idx인 데이터를 삭제 할 경우 부모 downlink를 갱신할 필요가 있다.
   1. 부모의 idx가 0인경우 trace를 따라 0이 아닌 부모까지 올라가서 갱신이 필요하다.
2. 리벨런싱이나 삭제 시에 writeLock을 잡고있는지 확인을 하고 있지 않음.
   1. 확인 후에 writeLock이 없는 경우 다시 writeLock을 잡을 필요가 있다.
3. 테스트 코드에서 key 확인 시에 dummy-value를 기준으로 검증을 진행하고 있었다.
   1. 이 부분은 더미 key를 따로 관리하여 검증에 사용할 필요가 있음.


## 수정
- [propagateSeparatorUpdate](../../src/main/kotlin/index/btree/BTree.kt#L199) 추가 및 삭제 시에 keyIdx == 0 인 경우 호출
- 아래와 같이 lock 확인 후 필요시 refetch

```kotlin
val parentLock = if (nextTrace.third.isWriteLocked) {
    nextTrace.third
} else {
    val refetchedLock = storageManager.fetchPage(nextTrace.first, LockMode.WRITE)
    lockManager.push(refetchedLock)
    refetchedLock
}
```

- 테스트 코드에서 검증시에 별도의 expectedKey를 관리하여 검증 수행


## 정정 (2026-12-05, #99)
위 원인 세 가지 중 #33의 증상을 실제로 만든 것은 **3번(테스트 버그)** 하나였습니다. 1·2번 수정은 필요하지 않았고, 아래로 기다리는 잠금 경로를 만들어 교착(#94)의 원인이 되었기 때문에 #99에서 제거했습니다. 위 "수정"의 `propagateSeparatorUpdate` 링크가 가리키는 코드는 이제 없습니다.

### 3번이 증상을 만든 방식
- 테스트는 `dummyData[100]`의 **value만** 새 값으로 update하고 키는 그대로 두었습니다.
- "remaining keys are still searchable"에서 기대 목록 중 10개를 뽑아 `listOf(remainRow.id, remainRow.longId)`로 검색했습니다. 즉 **value의 필드로 키를 만들었습니다.**
- update된 레코드가 뽑히면 트리에 없는 키로 검색하게 되어 `null`이 나왔습니다. 이 레코드는 100번째 삭제에서 사라지므로 실패는 loop 0~99에서만 날 수 있고, 확률은 약 29%였습니다. "간헐적"이라는 증상과 맞습니다.

### 확인 실험
임시 worktree에서 돌렸습니다(`b4824a8` 시점은 Gradle 8.14라 JDK 21 사용).

| 조건 | 결과 |
|---|---|
| `b4824a8`에서 `propagateSeparatorUpdate` 호출만 뺌 (수정된 테스트) | 8번 모두 통과 |
| `b4824a8` 코드 그대로 + 수정 전 테스트 | 12번 중 3번 실패 (loop 58·63·64, #33과 같은 메시지) |
| `8c132af`에서 호출만 뺌 | B+tree 테스트 9130개, 7번 모두 통과 |
| `8c132af`에서 2번의 다시 잡기를 계측 | 테스트 전체에서 98번 실행, 98번 모두 현재 노드가 underflow가 아니어서 부모를 쓰지 않음 |

### 1번이 필요 없는 이유
탐색 규칙(`Node.search`)은 키가 구분 키와 같으면 오른쪽 자식으로 내려갑니다. 그래서 트리에 필요한 조건은 `왼쪽 키 < 구분 키 ≤ 오른쪽 키`뿐이고, 구분 키가 오른쪽 서브트리의 첫 키와 정확히 같을 필요는 없습니다. 리프의 첫 키를 지워 구분 키가 예전 값으로 남아도 검색·재삽입·하한 스캔이 모두 올바릅니다. 오히려 조상이 풀려 있으면 리프를 쥔 채 조상을 다시 잡아야 해서, 위에서 내려오는 스캔과 교착했습니다(#94).

### 2번이 필요 없는 이유
내려갈 때 조상을 푸는 조건은 "이 노드에 키가 남는다(`hasSurplusKey`)"입니다. 그런 노드는 merge로 키를 하나 잃어도 underflow가 되지 않으므로, 재조정이 실제로 부모를 써야 하는 노드라면 그 부모는 항상 아직 쥐고 있습니다. 다시 잡기가 실행된 것은 merge 뒤 한 단계 올라가서 **underflow인지 확인하기 전에** 부모부터 잡았기 때문이고, 그때마다 현재 노드는 underflow가 아니었습니다.

### #99에서 바뀐 것
- `propagateSeparatorUpdate`와 호출 두 곳(`delete`, `update`의 키 이동 경로) 삭제
- `handleUnderflow`: 현재 노드가 underflow인지 먼저 보고 아니면 멈춤. underflow면 쥐고 있던 부모를 쓰고, 쥐고 있지 않으면 `INVALID_TRACE_OBJECT` 예외
- 같은 PR에서 루트 축소도 없앴습니다(루트 페이지를 지우면 기다리던 스레드가 지워진 페이지를 읽거나 `PAGE_IN_USE`가 남음).

경위 전체는 #98의 댓글, 실험 결과는 #99 본문에 있습니다.
