# BUG-050 개수 기준 판단이 바이트를 놓쳐 split·redistribute에서 PAGE_FULL

- **커밋:** `9170b26` (a), `407ff05` (b), `cf432fb` (c), `58d4e8d` (c 테스트), d는 이 문서와 같은 PR
- **날짜:** 2026-12-05 ~ 2026-12-06
- **컴포넌트:** `BTree.kt` — `split`, `checkOverflowAndSplitFirst`, `searchLeafNode`, `handleUnderflow`, `insert`/`update`; `Node.kt`, `LeafNode.kt`, `InternalNode.kt`, `SlottedPage.kt`
- **상태:** 수정 완료
- **이슈:** #96 (#89와 같은 계열)

## 증상

키나 값이 큰 인덱스에서 `PAGE_FULL`이 났다.

- 키 약 110바이트로 4000개를 insert하면 `split` 도중 부모에 키를 넣다가 실패했다(delete 없이도 재현).
- delete 뒤 재조정에서 리프가 형제의 레코드를 빌려 오다 실패했고, 그 레코드는 트리에서 사라졌다.
- 큰 레코드 몇 개가 한 리프에 몰리면 split을 하고 나서도 새 레코드가 들어가지 않았다(`PAGE_FULL`, 경우에 따라 `SLOT_OUT_OF_BOUND`).

## 원인

트리의 판단은 키 **개수**(`maxKeys`, `isOverflow`, `hasSurplusKey`)로 했지만, 페이지 용량은 **바이트**다. 4 KB 페이지에 110바이트 키는 약 30개만 들어가는데 `maxKeys`는 64라서, 개수로는 여유가 있어도 바이트로는 꽉 찬 노드가 생긴다. 이 어긋남이 네 군데에서 드러났다.

| 단계 | 위치 | 개수로만 본 것 |
|---|---|---|
| a | redistribute | 형제에게서 빌려 올지. 형제에서 먼저 지운 뒤 넣으므로, 넣다가 실패하면 키를 잃었다 |
| b | split | 부모를 더 나눌지(`isOverflow`). 승격 키를 먼저 넣고 나중에 판단했는데, 페이지는 넘친 상태를 잠깐도 담을 수 없다 |
| c | 내려갈 때의 안전 판단 | 내부 노드를 리프의 `(key, value)`로 판단했다. 내부 노드가 실제로 받는 것은 자식의 `(승격 키, page id)`다 |
| d | split 지점 | 개수의 가운데(`n/2`)에서 잘라서, 큰 레코드가 한쪽에 몰리면 split 뒤에도 그쪽에 자리가 없었다 |

## 수정

**a — redistribute 전에 확인 (`9170b26`)**
- `Node.canBorrowFrom`을 추가했다. 들어올 항목이 이 노드에 들어가는지, 부모의 구분 키를 새 키로 바꿔도 부모에 들어가는지를 옮기기 **전에** 본다.
- `SlottedPage.freeSpaceAfterCompaction`을 추가했다. 지운 자리까지 포함한 실제 여유 공간이다.

**b — 부모에 넣기 전에 확인 (`407ff05`)**
- split이 승격 키를 부모에 넣기 전에 `wouldOverflowWithCompaction`으로 확인한다.
- 안 들어가면 `Downlink(자식 슬롯, 키, 자식 page id)`로 들고 올라가 부모를 먼저 나눈다. 슬롯 `s`가 split 지점 `m` 이하면 왼쪽의 `s`에, 아니면 오른쪽의 `s − m − 1`에 넣는다.

**c — 내부 노드는 자식을 읽은 뒤 판단 (`cf432fb`)**
- 판단을 한 단계 늦췄다. 자식을 읽은 뒤 "부모가 이 자식의 승격 키를 받을 수 있나"로 부모 위를 푼다(`releaseAboveParentIfSafe`).
- `Node.promotionKey`(지금 split하면 올라갈 키)와 `InternalNode.canTakeDownlink`(b의 확인과 같은 함수)를 추가했다.
- `isSafeNode`를 노드별로 나눴다. 리프는 `(key, value)`, 내부 노드는 자식의 승격 키를 본다. 승격 키는 람다로 받아 INSERT/UPDATE에서만 계산한다.
- BUG-035의 남은 사항 "UPDATE의 안전 조건에 공간 검사가 없다"도 여기서 해결됐다. UPDATE는 이제 split 없이 들어가는지도 본다.

**d — 바이트 가운데에서 split하고 레코드 크기에 상한을 둠**
- `promotionKeyIdx`를 바이트 기준으로 바꿨다. 앞에서부터 바이트를 더해 처음으로 절반 이상이 되는 레코드 `k`를 찾는다.
  - 리프는 `k`를 더 가벼운 쪽에 준다. `k` 앞이 더 가벼우면 `k`, 아니면 `k − 1`이다.
  - 내부 노드는 `k` 자체가 올라가므로 `k`다.
- 한 레코드는 페이지에서 레코드가 쓸 수 있는 공간(`pageSize − HEADER_SIZE`)의 1/3까지만 받는다. 4 KB에서는 1346바이트이고, 넘으면 `RECORD_TOO_LARGE`다. 리프 레코드 `(key, value)`와 내부 노드 항목 `(key, 8바이트 page id)`를 둘 다 본다. split은 어떤 키든 올릴 수 있기 때문이다.

## 상한이 1/3인 이유

`U`를 레코드가 쓸 수 있는 공간, `R`을 상한, `T`를 split되는 노드의 바이트라고 하자(`T ≤ U`).

- 리프는 가운데에 걸친 레코드를 가벼운 쪽에 주므로, 큰 쪽은 `T/2 + R/2` 이하다.
- 거기에 새 레코드(`≤ R`)가 들어가도 `U/2 + 3R/2` 이하다. 이 값이 `U` 이하가 되는 조건이 `R ≤ U/3`이다. 4 KB: 2020 + 673 + 1346 = 4039 ≤ 4040.
- 내부 노드는 가운데 키가 올라가 양쪽이 각각 `T/2` 이하라서, 새 downlink가 넉넉히 들어간다.
- 바이트 때문에 split하면 `T > U − R ≥ 2R`이라 레코드가 3개 이상이므로 어느 쪽도 비지 않는다. 개수 때문에 split했는데 `T < 2R`이면 `T + R < 3R ≤ U`라 어떻게 잘라도 들어간다.

자세한 내용은 `BTree.maxRecordSpace`의 KDoc에 있다.

## 테스트

- `BorrowFitTest`: 리프/내부, 왼쪽/오른쪽, 긴 구분 키에서 "딱 맞음 / 1바이트 넘침"으로 `canBorrowFrom`과 실제 redistribute를 대조.
- `InternalNodeSafetyTest`: `canTakeDownlink`의 바이트 경계와 `isSafeNode`의 모드별 조합, DELETE/SELECT에서 승격 키를 계산하지 않는지.
- `PromotionKeyTest`: `promotionKey`가 실제 split이 올리는 키와 같은지.
- `SplitPointTest`: 크기가 다른 레코드에서의 split 지점, 동률, 첫/마지막 레코드가 절반을 넘는 경우.
- `BTreeByteCapacityTest`: 섞인 키 크기로 insert/update/delete, 1/3 근처 크기 레코드, 상한 경계(딱 맞음 / 1바이트 넘침, 리프는 맞지만 내부 노드 항목이 넘치는 키, 거부된 update가 옛 값을 남기는지).

## 남은 사항

- 바이트로 split하면 한쪽 절반이 개수로는 underflow일 수 있다. merge와 redistribute는 바이트를 확인하므로(#89, a) 트리는 올바르지만, 그 노드는 다음 delete에서 재조정된다.
- 상한보다 큰 레코드는 저장할 수 없다. overflow 페이지는 없다.

## 관련

- BUG-035: latch crabbing 도입. 남은 사항이던 UPDATE 공간 검사를 c가 해결
- #89: merge가 한 페이지를 넘치던 문제(같은 계열, `fitsInOnePageWith`)
