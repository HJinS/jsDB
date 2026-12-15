# BUG-052 해제한 페이지의 프레임을 바로 버려 PAGE_IN_USE와 새 페이지 유실

- **커밋:** `bcef573` (PR #107)
- **날짜:** 2026-12-15
- **컴포넌트:** `StorageManager.kt` — `deletePage`, `BufferPoolManager.kt` — `deletePage`(삭제)
- **상태:** 수정 완료
- **이슈:** #95

## 증상

1. **해제할 페이지가 pin돼 있음:** merge 뒤 `storageManager.deletePage(rightPageId)`(`BTree.kt:627`)가 `PAGE_IN_USE`로 실패했다. #89 수정 뒤, 키를 바꾸는 update와 동시 스캔을 함께 돌릴 때 처음 보았다.
2. **해제 중인 번호를 다른 스레드가 먼저 받음 (이번에 새로 발견):** 다른 스레드가 그 번호를 `newPage`로 받아 만든 새 leaf가 디스크에 쓰이지 않은 채 사라졌다. 다시 읽으면 `INVALID_PAGE_TYPE`(EMPTY)였다. pin과 상관없이 데이터가 사라진다.

## 원인

예전 `StorageManager.deletePage`는 ① `addFreePageID` → ② `flushPage` → ③ `BufferPoolManager.deletePage`(프레임 비우기) 순서였다.

1. **pin:** merge하는 스레드는 부모를 WRITE로 쥐고 있어서, 위에서 내려오는 탐색은 오른쪽 leaf에 닿지 못한다. 그래도 `fetchPage`는 latch를 기다리기 *전에* pin을 올리므로, 다음 두 경로가 pin을 남길 수 있다.
   - `waitUntilFree`(#88): 아무것도 쥐지 않은 채 `fetchPage`로 기다린다.
   - 형제의 `tryFetchPage`(#84): pin을 올린 뒤 `tryLock`이 실패해 pin을 내리기까지 잠깐 pin이 남는다.

   ③은 pin이 남아 있으면 `PAGE_IN_USE`를 던졌다.
2. **번호 선점:** ①이 끝나면 그 번호를 다른 스레드가 `newPage`로 받을 수 있다. #82 때문에 그 스레드는 캐시에 남은 *같은 프레임*을 재사용한다. 그 스레드가 새 노드를 만든 뒤 ③이 실행되면 그 프레임이 비워진다.

두 문제의 공통 원인은 **해제할 때 프레임을 즉시 버리는 것**이다. ③은 정확성에 필요한 일이 아니라 "곧 안 쓸 프레임을 미리 비우는" 최적화였다.

## 경과

- **처음 계획(2026-12-04 이전):** #98(merge와 redistribute 제거)로 해결하려 했다. merge가 없으면 delete 경로에서 페이지를 지우는 일 자체가 없어진다.
- **2026-12-04:** merge를 남기기로 하면서 계획을 바꿨다(#98 보류). 다시 재현해 보니 `PAGE_IN_USE`의 대부분은 merge가 아니라 **루트 축소**에서 루트 페이지를 지울 때 났다. 루트에는 그것을 보호하는 부모가 없어서, 어떤 스레드든 루트 잠금을 기다리며 pin을 쥐고 있을 수 있다. 이 부분은 #99에서 루트 축소를 하지 않는 것으로 분리해 해결했다(BUG-049).
- **남은 1/7100:** #99의 수정을 모두 넣은 뒤에도 merge가 오른쪽 페이지를 지울 때 `PAGE_IN_USE`가 1번 났다(40번 시도, 리프 merge 약 7100번 중 1번). 이 테스트의 다른 스레드는 point 조회만 하고, 조회는 부모를 쥔 채 자식을 잡으므로 merge 중인 자식을 기다릴 수 없다.
  - 그래서 당시에는 `PageLock.close()`가 `unlock()` 뒤에 `unpinPage()`를 하는 틈을 원인으로 **추정**했다. 조회 스레드가 잠금을 풀고 pin을 내리기 직전에 merge가 그 페이지를 잡아 지우는 경우다.
  - 이 추정은 **확인되지 않았다.** 이번에도 그 틈을 따로 재현하지 않았다. 재현 테스트는 위 원인 1의 경로(latch 없이 남은 pin)를 고정한 것이다.
  - 다만 아래 수정(B)은 해제할 때 pin을 보지 않으므로, 그 틈이 실제 원인이었더라도 함께 막힌다. 그 스레드는 남은 프레임에서 pin을 정상으로 내린다.
- **2026-12-15:** 실행 순서를 고정한 재현 테스트를 만들다가 원인 2(번호 선점)를 새로 찾았다.

## 검토한 방법

| 방법 | 내용 | 판단 |
|---|---|---|
| A | ③이 pin이 0이 될 때까지 기다림 | 원인 2가 남는다. 기다리는 사이 프레임이 새 페이지로 재사용되면 그 새 페이지를 지우게 된다 |
| **B (선택)** | ③을 빼서 프레임을 버리지 않음 | 두 원인을 한 번에 없앤다. 바꾸는 곳이 `StorageManager.deletePage` 한 곳이다 |
| C | `fetchPage`가 latch를 얻은 뒤 pin 확정 | 버퍼 풀 전체를 바꾸는 큰 작업이고, 원인 2는 따로 고쳐야 한다 |

B를 고른 이유: 해제한 페이지는 ①에서 이미 EMPTY로 표시되고 ②에서 flush된다. 그래서 프레임을 그대로 두어도 pin이 풀린 뒤 깨끗한 캐시 페이지로 남을 뿐이고, LRU가 나중에 회수한다. 같은 번호를 다시 받는 일은 기존 #82의 "캐시에 남은 프레임 재사용" 경로가 처리한다. 잃는 것은 프레임을 조금 일찍 비우는 최적화 하나다.

## 수정

- **`StorageManager.deletePage`:** ③을 뺐다. 이제 ① `addFreePageID` → ② `flushPage`만 한다. KDoc에는 3단계 대신 프레임을 버리지 않는 이유를 적었다.
  - pin이 남아 있어도 던지지 않는다. pin한 쪽은 latch를 얻은 뒤 `StorageManager.fetchPage`/`tryFetchPage`의 타입 확인에서 lock을 닫아 pin을 내리고 `INVALID_PAGE_TYPE`을 받는다(#58, #90).
  - ① 뒤 다른 스레드가 같은 번호를 받아 새 노드를 만들어도, 이어지는 ②는 그 노드를 디스크에 쓸 뿐이고 프레임을 버리지 않으므로 새 노드가 살아남는다.
- **`BufferPoolManager.deletePage`:** 부르는 곳이 없어져 지웠다. 이 함수만 검사하던 `BufferPoolManagerTest`의 블록과 클래스 KDoc의 "Page reclamation"도 함께 지웠다.
- `BufferPoolManager.newPage`(#82 경로)와 `FreeSpaceManager.addFreePageID`는 바꾸지 않았다.

## 테스트

타이밍에 맡기면 원인 1은 리프 merge 약 7000번에 1번 꼴이라, spy로 해제 과정에 끼어들어 실행 순서를 고정했다(`BTreeDeletePinnedPageTest`). 끼어드는 코드는 merge하는 스레드 자신에서 돈다. pin과 프레임은 스레드가 아니라 버퍼 풀의 것이므로, 다른 스레드가 남기는 상태와 같다.

- **pin이 남은 채 해제:** `addFreePageID` 직후 그 페이지를 pin하고 latch만 놓는다(기다리는 스레드나 `tryFetchPage`가 남기는 상태). delete가 성공하고, 남은 키가 맞고, pin을 내린 뒤 `newPage`가 해제된 번호를 다시 준다. 수정 전에는 `PAGE_IN_USE`로 실패했다.
- **해제 중인 번호를 `newPage`가 먼저 받음:** 해제의 `flushPage` 직후 `newPage`로 새 leaf를 만든다. 그 번호를 다시 읽으면 leaf여야 한다. 수정 전에는 `INVALID_PAGE_TYPE`(EMPTY)로 실패했다.

`FreedPageFrameTest`는 버퍼 풀 단위로 확인한다.

- 아무도 pin하지 않은 페이지를 해제하면 프레임이 캐시에 깨끗하게 남고 EMPTY 페이지를 담고 있다.
- latch 없이 pin된 페이지를 해제해도 성공하고, pin을 내릴 수 있고, `newPage`가 같은 프레임을 재사용한다.

## 남은 사항

- #106: 해제된 번호를 `newPage`가 다시 받을 때 그 프레임에 낡은 pin이 남아 있으면 `newPage`가 `PAGE_IN_USE`를 던진다(#82 표의 "캐시에 있음, pin > 0" 행). split은 노드를 쪼갠 뒤 새 페이지를 받으므로, 이 경우 옮길 레코드가 사라질 수 있다.
- ①이 페이지를 닫은 뒤(pin 0) ②가 시작되기 전에 다른 스레드가 그 프레임을 축출하면 ②의 `flushPage`가 `PAGE_NOT_FOUND_IN_CACHE`를 던질 수 있다. 이번 수정과 상관없이 원래 있던 틈으로, 코드를 읽고 찾은 것이며 재현하지는 않았다. ②를 빼면 함께 사라진다.

## 관련

- BUG-044(#82): 다시 받은 페이지 번호가 두 프레임에 올라가던 문제. 여기서 생긴 "같은 프레임 재사용" 경로가 원인 2의 배경이자 B의 전제
- BUG-048(#89): #95를 남은 사항으로 둠
- BUG-049(#99): 루트 축소를 없애 `PAGE_IN_USE`의 대부분을 해결하고, #95를 남은 사항으로 둠
- BUG-051(#92): #95를 남은 사항으로 둠
- [buffer-pool-manager.md](../../docs/buffer-pool/buffer-pool-manager.md) — "해제할 때 프레임을 버리지 않는다 (#95)"
