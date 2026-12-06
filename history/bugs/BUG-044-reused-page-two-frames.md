# BUG-044 재사용되는 해제 페이지가 버퍼 프레임 두 개를 차지

- **커밋:** `5dfccba` (PR #85)
- **날짜:** 2026-11-27
- **컴포넌트:** `BufferPoolManager.kt` — `newPage`, `deletePage`; `ReplacementPolicy.kt` — `remove`(신규)
- **상태:** 수정 완료
- **이슈:** #82

## 증상

테이블을 drop한 뒤 새 테이블에 insert하면 `PAGE_NOT_FOUND_IN_CACHE`가 났다. 축출이 일어나는 작은 버퍼 풀에서만 보였다.

## 원인

같은 pageId가 프레임 두 개에 걸렸다.

1. `FreeSpaceManager.getFreePageID`는 free list의 다음 포인터를 읽으려고 해제된 페이지 X를 fetch한다. X는 프레임 F1에 캐시된 채로 남는다.
2. 곧이어 `BufferPoolManager.newPage(X)`가 새 프레임 F2를 잡고 `pageTable[X] = F2`로 덮어쓴다.
3. 나중에 F1이 축출되면 `pageTable.remove(X)`가 **F2의 매핑**을 지운다. X를 unpin하는 순간 `PAGE_NOT_FOUND_IN_CACHE`가 난다.

## 수정

규칙은 "한 pageId는 프레임 하나에만"이다. `newPage`가 호출 시점의 상태에 따라 다르게 처리한다.

| pageId 상태 | 처리 |
|---|---|
| 캐시에 없음 | 빈 프레임을 할당 |
| 캐시에 있음, pin 0 | 그 프레임을 재사용. 옛 사본은 곧 덮어쓰므로 dirty여도 디스크에 쓰지 않음 |
| 캐시에 있음, pin > 0 | `PAGE_IN_USE`. 아무 상태도 바꾸기 전에 던짐 |

`deletePage`는 프레임을 free list로 돌려보낼 때 replacer에서도 제거한다(`ReplacementPolicy.remove`).

## 테스트

- `BufferPoolPageReuseTest`: 프레임 3~4개짜리 풀에서 옛 사본이 축출된 뒤의 unpin, dirty한 옛 사본이 새 내용을 덮어쓰지 않는지, pin된 페이지 재할당.
- `DropTableReuseTest`: 이슈의 재현 조합(1000행·풀 30, 5000행·풀 100).

## 관련

- [buffer-pool-manager.md](../../docs/buffer-pool/buffer-pool-manager.md)
