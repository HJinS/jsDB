# BUG-048 merge가 한 페이지를 넘쳐 PAGE_FULL, update/delete가 잠금을 놓지 않음

- **커밋:** `6c5bb04` (PR #97)
- **날짜:** 2026-12-04
- **컴포넌트:** `Node.kt` — `fitsInOnePageWith`(신규); `SlottedPage.kt` — `recordBytes`(신규); `BTree.kt` — `handleUnderflow`, `delete`, `update`
- **상태:** 수정 완료
- **이슈:** #89

## 증상

- 값이나 키가 큰 인덱스에서 delete/update 뒤 재조정이 `PAGE_FULL`로 중간에 실패했다.
- 그때 `update`/`delete`가 잠금을 쥔 채 끝나, 다른 스레드가 영원히 기다렸다.

## 원인

- **merge 판단이 키 개수 기준:** underflow와 merge 여부는 키 개수로만 정하는데 페이지 용량은 바이트다. 큰 항목을 가진 두 노드는 개수가 적어도 합치면 한 페이지를 넘을 수 있고, `merge → appendAllData → insertData`에서 `PAGE_FULL`이 났다.
- **예외 시 잠금 해제 없음:** `insert`는 `LockManager.use { }`로 감쌌지만 `delete`와 `update`는 아니어서, 중간에 예외가 나면 latch와 pin이 남았다.

## 수정

- `Node.fitsInOnePageWith`: merge 전에 두 노드의 레코드와 슬롯이 한 페이지에 들어가는지 본다. 내부 노드는 부모에서 내려오는 구분 키와 오른쪽 노드의 `leftMostChild` 항목 하나를 더 센다.
- `SlottedPage.recordBytes`: 슬롯의 길이 필드를 더해 살아 있는 레코드 크기를 구한다. 지운 자리는 세지 않는다.
- `handleUnderflow`: 들어가지 않는 형제는 건너뛰고, 쓸 수 있는 형제가 없으면 바쁜 형제(BUG-045)와 같이 멈춘다. 그 노드는 underflow로 남지만 트리는 올바르다.
- `delete`/`update`를 `LockManager(...).use { }`로 감쌌다.

## 테스트

- `BTreeRebalanceFitTest`: 큰 값으로 키를 옮기는 update 반복, 큰 항목만 남기기, 무작위 크기 삭제. 장애 주입으로 `delete`/`update`가 실패한 뒤 다른 스레드의 스캔이 끝나는지.
- `MergeFitTest`: 256바이트 페이지에서 "정확히 한 페이지 / 1바이트 넘침"을 실제 `merge()`와 대조.

## 남은 사항 (이후 해결)

- #94: 부모를 다시 잡는 재조정 경로의 교착 → BUG-049(#99)
- #96: insert의 split도 바이트를 보지 않음 → BUG-050
- #95: merge가 지우는 페이지를 다른 스레드가 pin하고 있으면 `PAGE_IN_USE` → BUG-052(#95)에서 해결.
