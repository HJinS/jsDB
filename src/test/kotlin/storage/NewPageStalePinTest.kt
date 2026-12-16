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
 * See `docs/buffer-pool/buffer-pool-manager.md`, "pin된 프레임을 다시 받을 때 기다린다 (#106)".
 */
@Tags(CONCURRENCY)
class NewPageStalePinTest :
    BehaviorSpec({
        timeout = 60 * 1000L

        val files = mutableListOf<File>()
        afterSpec { files.forEach { it.delete() } }

        val markerOffset = 64

        fun newPool(poolSize: Int): Pair<BufferPoolManager, DiskManager> {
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
            lock.asWriteView { it.putInt(markerOffset, marker) }
            lock.close()
        }

        fun BufferPoolManager.read(pageId: Long): Int =
            fetchPage(pageId, LockMode.READ).use { lock -> lock.asReadView { it.getInt(markerOffset) } }

        /** Pages 1..[count] on disk (marker = page id), then nothing pinned. */
        fun BufferPoolManager.prepare(count: Int) {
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

        /** Starts `newPage(pageId)` on its own thread and waits until it is done or parked (B-1: waiting for the pin). */
        fun BufferPoolManager.newPageInBackground(pageId: Long): Background<PageLock> =
            Background("newPage($pageId)") { newPage(pageId) }.also { it.awaitParkedOutside(globalLatchForTest()) }

        /** The new page holds [pageId], is the only frame mapped to it, and keeps what's written to it. */
        fun BufferPoolManager.shouldHandOutAWorkingPage(lock: PageLock, pageId: Long, others: LongRange) {
            lock.pageId shouldBe pageId
            withClue("one page id, one frame (#82)") { cachedFrameIdForTest(pageId) shouldBe lock.frameId }
            withClue("newPage's own pin only") { lock.frame.pinCount.get() shouldBe 1 }
            lock.asWriteView { it.putInt(markerOffset, NEW_MARKER) }
            lock.close()
            repeat(MAX_CHURN_ROUNDS) { others.forEach { read(it) } } // evict it, so it must come back from disk
            read(pageId) shouldBe NEW_MARKER
            others.forEach { withClue("page $it") { read(it) shouldBe it.toInt() } }
        }

        given("a page whose cached frame another thread still pins, with no latch - a stale pin") {
            `when`("newPage is called for that page id") {
                then("it waits until the pin is dropped, then reuses that frame") {
                    val (pool, disk) = newPool(poolSize = 3)
                    pool.prepare(6)
                    val stale = pool.stalePin(5)

                    val allocation = pool.newPageInBackground(5)
                    allocation.shouldStillBeWaiting("newPage(5) while page 5 is pinned") // was PAGE_IN_USE

                    stale.close()
                    val lock = allocation.await()
                    withClue("the cached frame is reused, not a second one (#82)") {
                        lock.frameId shouldBe stale.frameId
                    }
                    pool.shouldHandOutAWorkingPage(lock, 5, 1L..4L)
                    disk.close()
                }
            }
        }

        given("newPage waiting for a stale pin to drop") {
            `when`("the frame is evicted - and given to another page - before newPage gets globalLatch back") {
                then("newPage starts over: the id isn't cached any more, so it takes a frame like for any new page") {
                    val (pool, disk) = newPool(poolSize = 3)
                    pool.prepare(6)
                    val stale = pool.stalePin(5)
                    val allocation = pool.newPageInBackground(5)
                    allocation.shouldStillBeWaiting("newPage(5) while page 5 is pinned") // was PAGE_IN_USE

                    // Holding globalLatch keeps newPage from running between the unpin and the eviction.
                    val globalLatch = pool.globalLatchForTest()
                    globalLatch.lock()
                    try {
                        stale.close()
                        pool.evict(5, 1L..4L)
                        withClue("setup: the old frame should hold another page now") {
                            (stale.frame.pageId.get() == 5L) shouldBe false
                        }
                    } finally {
                        globalLatch.unlock()
                    }

                    val lock = allocation.await()
                    pool.shouldHandOutAWorkingPage(lock, 5, 1L..4L)
                    disk.close()
                }
            }

            `when`("the frame is evicted and the id is cached again in a frame someone else pins") {
                then("newPage starts over and waits for that pin too, then uses that frame") {
                    val (pool, disk) = newPool(poolSize = 3)
                    pool.prepare(6)
                    val stale = pool.stalePin(5)
                    val allocation = pool.newPageInBackground(5)
                    allocation.shouldStillBeWaiting("newPage(5) while page 5 is pinned") // was PAGE_IN_USE

                    val globalLatch = pool.globalLatchForTest()
                    val secondStale: PageLock
                    globalLatch.lock()
                    try {
                        stale.close()
                        pool.evict(5, 1L..4L)
                        secondStale = pool.stalePin(5) // read back from disk, into whichever frame LRU gives
                    } finally {
                        globalLatch.unlock()
                    }

                    allocation.awaitParkedOutside(globalLatch)
                    // Not re-reading pageTable[5] and its frame's pin after waking up would go ahead here.
                    allocation.shouldStillBeWaiting("newPage(5) after page 5 was cached again and pinned")

                    secondStale.close()
                    val lock = allocation.await()
                    withClue("the frame page 5 lives in now is reused (#82)") {
                        lock.frameId shouldBe secondStale.frameId
                    }
                    pool.shouldHandOutAWorkingPage(lock, 5, 1L..4L)
                    disk.close()
                }
            }
        }
    }) {
    private companion object {
        const val MAX_CHURN_ROUNDS = 3
        const val NEW_MARKER = 555
    }
}
