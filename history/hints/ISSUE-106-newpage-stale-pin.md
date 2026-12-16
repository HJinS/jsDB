# #106 힌트 — `newPage`가 낡은 pin을 기다리게 하기 (B-1)

규칙 표는 [buffer-pool-manager.md](../../docs/buffer-pool/buffer-pool-manager.md)의 "pin된 프레임을 다시 받을 때 기다린다 (#106)" 절에 있다.
막힐 때만 한 단계씩 연다. 1단계는 방향, 2단계는 의사코드다. 3단계(코드 조각)는 [따로 둔 파일](ISSUE-106-hint-3-code.md)에 있다.

목표 테스트(지금 모두 실패):

```sh
./gradlew test --tests 'storage.NewPageStalePinTest' --tests 'index.btree.BTreeSplitStalePinTest'
```

---

## 1단계 — 방향

<details>
<summary>열기</summary>

- 바꿀 곳은 `BufferPoolManager.newPage`의 `PAGE_IN_USE` 검사(`BufferPoolManager.kt:222-231`) 한 군데와, pin이 0이 되는 곳에서 "깨우기"다.
- "`globalLatch`를 놓고 기다렸다가 다시 잡기"를 직접 짜지 않아도 된다. `globalLatch`는 `ReentrantLock`이고, `ReentrantLock`은 조건 변수(`Condition`)를 만들어 준다. Python의 `threading.Condition(lock)`과 같다. `wait()`가 lock을 놓고 잠들었다가 lock을 다시 잡고 돌아온다.
- 조건 변수는 **반복문 안에서** 기다린다. 깨어났다고 원하는 상태라는 보장이 없다(다른 프레임의 pin이 풀려서 깼을 수도, 아예 이유 없이 깼을 수도 있다). 깨면 `pageTable[pageId]`부터 다시 읽는다. 기다리기 전에 읽은 `frameId`는 버린다.
- pin을 바꾸는 코드는 이미 모두 `globalLatch` 안에 있다. 그래서 "검사하고 잠드는 사이에 깨움을 놓치는" 일이 없다. 깨우는 쪽도 `globalLatch` 안에서 깨워야 한다(`Condition`의 규칙이기도 하다).
- 상한을 정한다. 시간 상한이면 "남은 시간만큼 기다리는" 함수가 있다.
- 다 되면 `BufferPoolPageReuseTest`의 "still pinned by someone else" 테스트가 어떻게 되는지 본다. 같은 스레드가 pin을 쥐고 있다.

</details>

## 2단계 — 의사코드

<details>
<summary>열기</summary>

```text
class BufferPoolManager:
    globalLatch = ReentrantLock()
    pinDropped  = globalLatch 에서 만든 조건 변수        # 새로 추가

    newPage(pageId):
        globalLatch 잡기
        try:
            마감 = 지금 + 상한
            반복:
                cached = pageTable[pageId]
                if cached 없음 or frames[cached].pinCount == 0:
                    break                                   # 규칙 표 1·2행
                남은 시간 = 마감 - 지금
                if 남은 시간 <= 0:
                    PAGE_IN_USE 던지기                       # 상한 초과 (오너가 정한 동작)
                pinDropped 에서 남은 시간만큼 기다리기          # globalLatch 를 놓았다가 다시 잡고 돌아옴
                # 돌아오면 반복 처음부터: 축출됐을 수도, 다른 프레임에 다시 pin 됐을 수도 있다
            frameId = pageTable[pageId] (방금 다시 읽은 값) ?: 빈 프레임
            ... 여기부터는 지금 코드 그대로 (writeLock, victim, pageTable 갱신, pin = 1)
        finally:
            globalLatch 놓기

    unpinPage(pageId):
        ... 지금 코드 ...
        if 새 pinCount == 0:
            replacer.unpin(frameId)
            pinDropped 의 대기자 모두 깨우기                  # 새로 추가

    롤백 경로 (loadIntoFrame 두 곳, newPage 의 victim 쓰기 실패):
        pin 을 내리거나 pageTable 에서 지운 뒤 → 대기자 모두 깨우기
```

생각할 점:
- 기다리다 인터럽트되면? 지금은 `catch (e: Exception)`이 감싸 버린다.
- 상한을 넘겨 던질 때 split이 레코드를 잃지 않으려면? → 안전망: split에서 `newPage`를 `node.split()`보다 먼저 받기(`BTree.kt:713-714`, `:745-746`, 루트 `:783`).

</details>

## 3단계 — 코드 조각

정말 막혔을 때만: [ISSUE-106-hint-3-code.md](ISSUE-106-hint-3-code.md)
