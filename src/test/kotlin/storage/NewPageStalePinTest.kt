package storage

import config.SimpleConfig
import config.StorageConfig
import helper.Background
import helper.CONCURRENCY
import helper.cachedFrameIdForTest
import helper.globalLatchForTest
import io.kotest.assertions.withClue
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import storageEngine.BufferPoolManager
import storageEngine.DiskManager
import storageEngine.lru.FrameNodePolicy
import storageEngine.page.PageLock
import util.LockMode
import java.io.File
import kotlin.uuid.Uuid

/**
 * #106: `newPage(id)` for an id whose frame is still cached *and pinned* used to throw `PAGE_IN_USE` (the #82 check).
 *
 * Since #95 a freed page's frame stays cached, so `newPage` meets such a frame more often. The pin is a stale one: a
 * thread parked in `BTree.waitUntilFree` (#88) pins before it waits for the latch, and a sibling `tryFetchPage` (#84)
 * pins before its `tryLock` fails. Neither holds anything else while it waits, so the pin goes away soon. A B-tree
 * split asks for its new page *after* `node.split()` has already moved records out, so the throw loses them (see
 * `BTreeSplitStalePinTest`).
 *
 * B-1: `newPage` lets go of `globalLatch`, waits for the pin to drop to 0, takes `globalLatch` again, and starts over
 * from `pageTable[id]` - the frame may have been evicted, or may hold another page, or `id` may sit in another frame
 * now, pinned again.
 *
 * Every interleaving is forced, never timed: the stale pin is taken (and its latch let go) by the test thread, the
 * `newPage` caller runs on its own thread, and [Background.awaitParkedOutside] waits until that thread is either done or
 * parked somewhere other than in `globalLatch`'s queue. Holding `globalLatch` (reentrant) freezes the pool at the one
 * point the re-check has to handle.
 *
 * The page `newPage` hands out is write-latched by the background thread, and a `ReentrantReadWriteLock` can only be
 * let go by the thread that holds it - so that thread also writes to the page and closes it ([Allocation]).
 *
 * Every step after the stale pin is taken has to fit in `BufferPoolManager`'s pin-wait limit (`PIN_WAIT_TIMEOUT_MS`): past it, `newPage`
 * throws `PAGE_IN_USE` instead of waiting on.
 *
 * See `docs/buffer-pool/buffer-pool-manager.md`, "pin된 프레임을 다시 받을 때 기다린다 (#106)".
 */
@Tags(CONCURRENCY)
class NewPageStalePinTest :
    BehaviorSpec({
        timeout = SPEC_TIMEOUT_MILLIS

        val files = mutableListOf<File>()
        afterSpec { files.forEach { it.delete() } }

        fun newPool(poolSize: Int = POOL_SIZE): Pair<BufferPoolManager, DiskManager> {
            val config =
                SimpleConfig(StorageConfig(dbPath = "test-newpage-stale-pin-${Uuid.random()}.db", poolSize = poolSize))
            files += File(config.storageConfig.dbPath)
            val disk = DiskManager(config.storageConfig, config.indexConfig)
            val pool = BufferPoolManager(
                disk,
                FrameNodePolicy(config.storageConfig.midPointLruConfig),
                config.indexConfig,
                poolSize,
            )
            return pool to disk
        }

        fun BufferPoolManager.write(pageId: Long, marker: Int, newPage: Boolean = false) {
            val lock = if (newPage) newPage(pageId) else fetchPage(pageId, LockMode.WRITE)
            lock.asWriteView { it.putInt(MARKER_OFFSET, marker) }
            lock.close()
        }

        fun BufferPoolManager.read(pageId: Long): Int =
            fetchPage(pageId, LockMode.READ).use { lock -> lock.asReadView { it.getInt(MARKER_OFFSET) } }

        /** Pages 1..[count] on disk (marker = page id), then nothing pinned. */
        fun BufferPoolManager.prepare(count: Int = PAGE_COUNT) {
            for (id in 1L..count) {
                write(id, id.toInt(), newPage = true)
                flushPage(id)
            }
        }

        /** What a thread parked in `fetchPage` (or a sibling `tryFetchPage`) leaves behind: a pin, no latch. */
        fun BufferPoolManager.stalePin(pageId: Long): PageLock = fetchPage(pageId, LockMode.READ).also { it.unlock() }

        /** Reads other pages until [pageId] is evicted. A small LRU pool gets there within a round or two. */
        fun BufferPoolManager.evict(pageId: Long, others: LongRange) {
            repeat(MAX_CHURN_ROUNDS) {
                if (cachedFrameIdForTest(pageId) == null) return
                others.forEach { read(it) }
            }
            withClue("setup: page $pageId should have been evicted by now") {
                cachedFrameIdForTest(pageId).shouldBeNull()
            }
        }

        /**
         * Starts `newPage(pageId)` on its own thread and waits until it is done or parked (B-1: waiting for the pin).
         * Once `newPage` returns, that same thread checks the page, writes [NEW_MARKER] to it and closes it.
         */
        fun BufferPoolManager.newPageInBackground(pageId: Long): Background<Allocation> =
            Background("newPage($pageId)") {
                newPage(pageId).use { lock ->
                    val allocation = Allocation(
                        pageId = lock.pageId,
                        frameId = lock.frameId,
                        cachedFrameId = cachedFrameIdForTest(pageId),
                        pinCount = lock.frame.pinCount.get(),
                    )
                    lock.asWriteView { it.putInt(MARKER_OFFSET, NEW_MARKER) }
                    allocation
                }
            }.also { it.awaitParkedOutside(globalLatchForTest()) }

        /** The new page held [pageId], was the only frame mapped to it, and kept what was written to it. */
        fun BufferPoolManager.shouldHaveHandedOutAWorkingPage(allocation: Allocation, pageId: Long, others: LongRange) {
            allocation.pageId shouldBe pageId
            withClue("one page id, one frame (#82)") { allocation.cachedFrameId shouldBe allocation.frameId }
            withClue("newPage's own pin only") { allocation.pinCount shouldBe 1 }
            repeat(MAX_CHURN_ROUNDS) { others.forEach { read(it) } } // evict it, so it must come back from disk
            read(pageId) shouldBe NEW_MARKER
            others.forEach { withClue("page $it") { read(it) shouldBe it.toInt() } }
        }

        given("a page whose cached frame another thread still pins, with no latch - a stale pin") {
            `when`("newPage is called for that page id") {
                then("it waits until the pin is dropped, then reuses that frame") {
                    val (pool, disk) = newPool()
                    pool.prepare()
                    val stale = pool.stalePin(PAGE_ID)

                    val allocation = pool.newPageInBackground(PAGE_ID)
                    // was PAGE_IN_USE
                    allocation.shouldStillBeWaiting("newPage($PAGE_ID) while page $PAGE_ID is pinned")

                    stale.close()
                    val handedOut = allocation.await()
                    withClue("the cached frame is reused, not a second one (#82)") {
                        handedOut.frameId shouldBe stale.frameId
                    }
                    pool.shouldHaveHandedOutAWorkingPage(handedOut, PAGE_ID, OTHER_PAGES)
                    disk.close()
                }
            }
        }

        given("newPage waiting for a stale pin to drop") {
            `when`("the frame is evicted - and given to another page - before newPage gets globalLatch back") {
                then("newPage starts over: the id isn't cached any more, so it takes a frame like for any new page") {
                    val (pool, disk) = newPool()
                    pool.prepare()
                    val stale = pool.stalePin(PAGE_ID)
                    val allocation = pool.newPageInBackground(PAGE_ID)
                    // was PAGE_IN_USE
                    allocation.shouldStillBeWaiting("newPage($PAGE_ID) while page $PAGE_ID is pinned")

                    // Holding globalLatch keeps newPage from running between the unpin and the eviction.
                    val globalLatch = pool.globalLatchForTest()
                    globalLatch.lock()
                    try {
                        stale.close()
                        pool.evict(PAGE_ID, OTHER_PAGES)
                        withClue("setup: the old frame should hold another page now") {
                            (stale.frame.pageId.get() == PAGE_ID) shouldBe false
                        }
                    } finally {
                        globalLatch.unlock()
                    }

                    val handedOut = allocation.await()
                    pool.shouldHaveHandedOutAWorkingPage(handedOut, PAGE_ID, OTHER_PAGES)
                    disk.close()
                }
            }

            `when`("the frame is evicted and the id is cached again in a frame someone else pins") {
                then("newPage starts over and waits for that pin too, then uses that frame") {
                    val (pool, disk) = newPool()
                    pool.prepare()
                    val stale = pool.stalePin(PAGE_ID)
                    val allocation = pool.newPageInBackground(PAGE_ID)
                    // was PAGE_IN_USE
                    allocation.shouldStillBeWaiting("newPage($PAGE_ID) while page $PAGE_ID is pinned")

                    val globalLatch = pool.globalLatchForTest()
                    val secondStale: PageLock
                    globalLatch.lock()
                    try {
                        stale.close()
                        pool.evict(PAGE_ID, OTHER_PAGES)
                        secondStale = pool.stalePin(PAGE_ID) // read back from disk, into whichever frame LRU gives
                    } finally {
                        globalLatch.unlock()
                    }

                    allocation.awaitParkedOutside(globalLatch)
                    // Not re-reading pageTable[PAGE_ID] and its frame's pin after waking up would go ahead here.
                    allocation.shouldStillBeWaiting("newPage($PAGE_ID) after page $PAGE_ID was cached again and pinned")

                    secondStale.close()
                    val handedOut = allocation.await()
                    withClue("the frame page $PAGE_ID lives in now is reused (#82)") {
                        handedOut.frameId shouldBe secondStale.frameId
                    }
                    pool.shouldHaveHandedOutAWorkingPage(handedOut, PAGE_ID, OTHER_PAGES)
                    disk.close()
                }
            }
        }
    }) {
    /** What the background `newPage` saw, read on its own thread before it closed the page. */
    private data class Allocation(val pageId: Long, val frameId: Int, val cachedFrameId: Int?, val pinCount: Int)

    private companion object {
        const val SPEC_TIMEOUT_MILLIS = 60_000L
        const val MAX_CHURN_ROUNDS = 3
        const val NEW_MARKER = 555
        const val MARKER_OFFSET = 64

        /** Fewer frames than [OTHER_PAGES], so reading those evicts [PAGE_ID]. */
        const val POOL_SIZE = 3
        const val PAGE_COUNT = 6
        const val PAGE_ID = 5L
        val OTHER_PAGES = 1L..4L
    }
}
