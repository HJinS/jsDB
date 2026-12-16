# #106 힌트 3단계 — 코드 조각

> 1·2단계로 안 풀릴 때만 연다. 전체 답이 아니라 핵심 조각이다. 상한 값과 상한 초과 동작은 예시일 뿐이니 정한 대로 바꾼다.

<details>
<summary>조건 변수와 대기 반복 (`newPage`)</summary>

```kotlin
private val globalLatch = ReentrantLock()
/** Signalled (under [globalLatch]) whenever a pin drops to 0 or a mapping is rolled back. */
private val pinDropped = globalLatch.newCondition()

// newPage, inside globalLatch.lock() - replaces the PAGE_IN_USE check
val deadline = System.nanoTime() + NEW_PAGE_PIN_WAIT_NANOS
while (true) {
    val cached = pageTable[pageId] ?: break
    if (frames[cached].pinCount.get() == 0) break
    val remaining = deadline - System.nanoTime()
    if (remaining <= 0) throw StorageEngineException(ErrorCode.PAGE_IN_USE, /* ... */)
    pinDropped.awaitNanos(remaining) // lets go of globalLatch while asleep, holds it again on return
}
val cachedFrameId = pageTable[pageId] // read again: the loop may have slept
frameId = cachedFrameId ?: getFreeFrameId()
```

</details>

<details>
<summary>깨우기 (`unpinPage`, 롤백 경로)</summary>

```kotlin
// unpinPage
val pinCount = frame.pinCount.decrementAndGet()
if (pinCount == 0) {
    replacer.unpin(frameId)
    pinDropped.signalAll()
}

// loadIntoFrame / newPage rollback, inside their globalLatch.lock() blocks, after the pin/mapping change
pinDropped.signalAll()
```

</details>

<details>
<summary>인터럽트</summary>

```kotlin
} catch (e: InterruptedException) {
    Thread.currentThread().interrupt() // keep the flag for the caller
    throw StorageEngineException(ErrorCode.UNEXPECTED, EngineErrorDetail(pageId = pageId, reason = "..."), e)
}
```

</details>

<details>
<summary>안전망: leaf split에서 새 페이지를 먼저 받기 (`BTree.kt:710-718`)</summary>

```kotlin
val newLock =
    try {
        storageManager.newPage(PageType.LEAF_NODE, lockManager.lockMode)
    } catch (e: Exception) {
        oldSiblingLock?.close()
        throw e // nothing was split yet: nothing to undo
    }
val nodeSplitData = node.split(promotionKeyIdx)
```

`node.split()`이 던질 때 받은 페이지를 어떻게 할지(닫고 `deletePage`로 돌려줄지)는 따로 정한다. internal(`:745-746`)과 루트(`:783`)도 같은 방식이다.

</details>
