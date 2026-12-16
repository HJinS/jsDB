package storageEngine

import config.IndexConfig
import exception.StorageEngineException
import storageEngine.lru.FrameNodePolicy
import storageEngine.lru.ReplacementPolicy
import storageEngine.page.Frame
import storageEngine.page.PageLock
import util.EngineErrorDetail
import util.ErrorCode
import util.INVALID_PAGE_ID
import util.LockMode
import util.checkNotNullOrThrow
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Buffer pool caching disk pages into an in-memory [Frame] array.
 * - [pageTable]: pageId -> frameId mapping (which page lives in which frame).
 * - [frames]: fixed-size array (`poolSize` entries) actually holding the data.
 * - [freeList]: ids of frames never yet used. Once exhausted, a frame is freed via [replacer]
 *   (Midpoint LRU, [FrameNodePolicy]) eviction instead.
 * - [globalLatch]: protects shared structures like [pageTable]/[freeList] only — never held across
 *   disk I/O, which is instead guarded by the per-frame [Frame.latch].
 *
 * Main responsibilities
 * - Page caching/replacement: [fetchPage], [newPage] (on a cache miss, [replacer] picks a victim
 *   frame; a dirty victim is written back — write-on-eviction).
 * - Dirty page management: [flushPage] (write-on-eviction and explicit flush only — there's no
 *   write-on-shutdown or background flush thread yet, see issue #47).
 *
 * I/O failures inside [fetchPage]/[newPage] roll back the [pageTable]/[Frame.pinCount]/[replacer]
 * registration made before the failing call (issue #58).
 *
 * Known residual race (not fixed by the above): [pageTable] is registered *before* the I/O that
 * fills the frame with real data, so a concurrent [fetchPage] for that same `pageId` can take the
 * cache-hit path and increment [Frame.pinCount] while the load is still in flight - or has already
 * failed and rolled back. [Frame.latch] already makes that racer block until the loader releases
 * it, but nothing re-checks afterward that the frame still actually holds `pageId` once unblocked.
 * A proper fix needs either an explicit per-frame loading state the cache-hit path waits on, or a
 * post-lock re-check + retry; tracked separately from #58.
 */
class BufferPoolManager(
    private val diskManager: DiskManager,
    private val replacer: ReplacementPolicy,
    private val indexConfig: IndexConfig,
    poolSize: Int,
) {
    private val frames: Array<Frame> =
        Array(poolSize) { Frame(frameId = it, pageSize = indexConfig.pageSize) }
    private val pageTable = HashMap<Long, Int>()
    private val freeList = ArrayDeque<Int>(List(poolSize) { it })
    private val globalLatch = ReentrantLock()

    /**
     * Made from [globalLatch], so [newPage] can let go of [globalLatch] while it waits for a pin to drop (#106).
     * Signalled (`signalAll`) wherever a frame's pin drops to 0 or a pageId's mapping goes away: [unpinPage] and the
     * I/O-failure rollbacks in [loadIntoFrame]/[newPage]. The waiter re-reads [pageTable] itself, so a broad wake-up
     * is safe.
     */
    private val pinReleased = globalLatch.newCondition()

    /**
     * Checks whether the page is already cached. If so -> mark in-use + pin. If not -> secure an
     * empty frame -> if the evicted page was dirty, write it to disk -> reset metadata and update
     * the mapping -> read the data via the disk manager -> pin -> register the new mapping An empty
     * frame id comes from the LRU algorithm.
     *
     * If `writePage` (victim write-back) fails, the frame is still untouched — still a fully valid,
     * if unflushed, victim page — so its old mapping is restored. If `readPage` (the new page) fails,
     * the frame's `pageId`/`isDirty` were already overwritten and a partial read may have left its
     * bytes a mix of old and new, so it's discarded outright instead. Either way, only the pin this
     * call itself added is undone (`decrementAndGet`, not a hard `set`) — a concurrent [pageTable]
     * lookup for the same `pageId` (see class doc) may have added its own pin in the meantime, and a
     * hard reset would wipe that out too.
     */
    fun fetchPage(pageId: Long, lockMode: LockMode): PageLock =
        checkNotNullOrThrow(fetch(pageId, lockMode, wait = true)) {
            StorageEngineException(
                ErrorCode.UNEXPECTED,
                EngineErrorDetail(pageId = pageId, reason = "fetch gave up although it was allowed to wait"),
            )
        }

    /**
     * Like [fetchPage], but never waits for another thread's latch: returns null instead, leaving
     * the pool exactly as it was (no pin left behind).
     *
     * For a B-tree writer reaching a sibling leaf while it already holds other leaves (#84) — waiting
     * there can deadlock with a [index.btree.Cursor] walking the opposite way.
     *
     * - Cached, latch free (or already held by this thread in a compatible mode): locked and returned.
     * - Cached, latch held by another thread in a conflicting mode: null.
     * - Not cached: loaded and returned as in [fetchPage] - a freshly taken frame has no other holder.
     */
    fun tryFetchPage(pageId: Long, lockMode: LockMode): PageLock? = fetch(pageId, lockMode, wait = false)

    /**
     * [fetchPage] and [tryFetchPage]. The only place either can wait for another thread is the cached page's latch,
     * so [wait] only changes that step: `lock()` there, or `tryLock()` and, if that fails, undo this call's pin and
     * return null.
     */
    private fun fetch(pageId: Long, lockMode: LockMode, wait: Boolean): PageLock? {
        var victimPageId: Long? = null
        var needIO = false
        var frameId: Int
        var frame: Frame?

        globalLatch.lock()
        try {
            if (pageTable.containsKey(pageId)) {
                frameId = pageTable[pageId]!!
                frame = frames[frameId]
                replacer.add(frameId)
                replacer.pin(frameId)
                frame.pinCount.incrementAndGet()
            } else {
                frameId = getFreeFrameId()
                frame = frames[frameId]
                needIO = true
                // Acquire the write lock here ahead of time; I/O happens below. A frame just taken from the free
                // list or evicted has no other holder, so this never waits.
                frame.latch.writeLock().lock()
                val currentPageId = frame.pageId.get()
                if (frame.isDirty.get() && currentPageId != INVALID_PAGE_ID) {
                    victimPageId = currentPageId
                }
                pageTable.remove(currentPageId)
                frame.pinCount.set(1)
                pageTable[pageId] = frameId
                replacer.pin(frameId)
            }
        } catch (e: Exception) {
            throw StorageEngineException(
                ErrorCode.UNEXPECTED,
                EngineErrorDetail(
                    pageId = pageId,
                    reason = "Something went wrong. Maybe buffer full exhausted.",
                ),
                e,
            )
        } finally {
            globalLatch.unlock()
        }
        if (needIO) {
            loadIntoFrame(pageId, victimPageId, frame)
            // Still holding the write lock taken for the I/O above - downgraded below via
            // PageLock.downgradeLock, same as the cache-hit path's WRITE case.
            val pageLock = PageLock(frame, this, isReadLocked = false, isWriteLocked = true)
            // Downgrade after PageLock construction so it happens through PageLock's own atomic
            // write-to-read downgrade rather than duplicating that lock choreography here.
            if (lockMode == LockMode.READ) pageLock.downgradeLock()
            return pageLock
        }
        val latch = if (lockMode == LockMode.READ) frame.latch.readLock() else frame.latch.writeLock()
        if (wait) {
            latch.lock()
        } else if (!latch.tryLock()) {
            unpinPage(pageId)
            return null
        }
        return PageLock(frame, this, lockMode == LockMode.READ, lockMode == LockMode.WRITE)
    }

    /**
     * The I/O half of a cache miss, with the frame's write lock held: writes back the dirty victim
     * ([victimPageId]) if there is one, then reads [pageId] into [frame]. On failure, undoes the
     * mapping and pin set up for [pageId] (see [fetchPage]'s doc for what each case restores) and
     * rethrows.
     */
    private fun loadIntoFrame(pageId: Long, victimPageId: Long?, frame: Frame) {
        val frameId = frame.frameId
        if (victimPageId != null) {
            try {
                diskManager.writePage(victimPageId, frame.data)
            } catch (e: Exception) {
                frame.latch.writeLock().unlock()
                globalLatch.lock()
                try {
                    pageTable.remove(pageId)
                    pageTable[victimPageId] = frameId
                    replacer.unpin(frameId)
                    frame.pinCount.decrementAndGet()
                } finally {
                    pinReleased.signalAll()
                    globalLatch.unlock()
                }
                throw e
            }
        }
        try {
            // Setting pageId and resetting happen inside the write lock, for consistency.
            frame.pageId.set(pageId)
            frame.reset()
            diskManager.readPage(pageId, frame.data)
        } catch (e: Exception) {
            frame.latch.writeLock().unlock()
            globalLatch.lock()
            try {
                pageTable.remove(pageId)
                frame.pageId.set(INVALID_PAGE_ID)
                frame.pinCount.decrementAndGet()
                replacer.unpin(frameId)
                freeList.add(frameId)
            } finally {
                pinReleased.signalAll()
                globalLatch.unlock()
            }
            throw e
        }
    }

    /**
     * 1. Allocate a new page id (page id management is usually the disk manager's job).
     * 2. Find an empty frame -> if none, run eviction first to make room (needs a disk flush).
     * 3. Update [pageTable], pin the page, mark it dirty, initialize the page (header, etc.).
     *
     * On a write-back failure, the frame is still untouched (still a valid, if unflushed, victim
     * page — no readPage step here to worry about, unlike [fetchPage]), so its old mapping is
     * restored. Only the pin this call itself added is undone (`decrementAndGet`), not a hard
     * `set` — see [fetchPage]'s doc for why.
     */
    fun newPage(pageId: Long): PageLock {
        var frame: Frame?
        var frameId: Int
        var victimPageId: Long? = null

        globalLatch.lock()
        try {
            val cachedFrameId = awaitUnpinnedCachedFrame(pageId)
            frameId = cachedFrameId ?: getFreeFrameId()
            frame = frames[frameId]
            frame.latch.writeLock().lock()
            val currentPageId = frame.pageId.get()
            // The old copy of pageId itself is about to be overwritten, so it's never written back.
            if (frame.isDirty.get() && currentPageId != INVALID_PAGE_ID && currentPageId != pageId) {
                victimPageId = currentPageId
            }
            pageTable.remove(currentPageId)
            pageTable[pageId] = frameId
            frame.pinCount.set(1)
            replacer.pin(frameId)
        } catch (e: StorageEngineException) {
            throw e
        } catch (e: Exception) {
            throw StorageEngineException(
                ErrorCode.UNEXPECTED,
                EngineErrorDetail(
                    pageId = pageId,
                    reason = "Something went wrong. Maybe buffer full exhausted.",
                ),
                e,
            )
        } finally {
            globalLatch.unlock()
        }
        if (victimPageId != null) {
            try {
                diskManager.writePage(victimPageId, frame.data)
            } catch (e: Exception) {
                frame.latch.writeLock().unlock()
                globalLatch.lock()
                try {
                    pageTable.remove(pageId)
                    pageTable[victimPageId] = frameId
                    replacer.unpin(frameId)
                    frame.pinCount.decrementAndGet()
                } finally {
                    pinReleased.signalAll()
                    globalLatch.unlock()
                }
                throw StorageEngineException(
                    ErrorCode.UNEXPECTED,
                    EngineErrorDetail(
                        pageId = pageId,
                        reason = "Failed to write back dirty victim page $victimPageId before reuse.",
                    ),
                    e,
                )
            }
        }
        try {
            frame.apply {
                reset()
                isDirty.set(true)
                this.pageId.set(pageId)
            }
        } catch (e: Exception) {
            frame.latch.writeLock().unlock()
            throw StorageEngineException(
                ErrorCode.UNEXPECTED,
                EngineErrorDetail(
                    pageId = pageId,
                    reason = "Something went wrong. Maybe buffer full exhausted.",
                ),
                e,
            )
        }
        return PageLock(frame, this, isReadLocked = false, isWriteLocked = true)
    }

    /**
     * With [globalLatch] held: the frame [pageId] is cached in (`null` if it isn't cached), once nobody pins it.
     *
     * #82: pageId may still be cached - e.g. a freed page FreeSpaceManager.getFreePageID just read for the free list's
     * next pointer. A second frame for it would let the old one's eviction drop the new mapping, so [newPage] reuses
     * the old frame instead. Checked before anything changes: nothing to undo.
     *
     * #106: a pin on that frame is usually a stale one that drops soon, so this waits on [pinReleased] (which lets go
     * of [globalLatch] meanwhile) and re-reads [pageTable] from the top - the frame may hold another page by then.
     * Throws `PAGE_IN_USE` if the pin is still there after [PIN_WAIT_TIMEOUT_MS].
     */
    private fun awaitUnpinnedCachedFrame(pageId: Long): Int? {
        var remainingNanos = TimeUnit.MILLISECONDS.toNanos(PIN_WAIT_TIMEOUT_MS)
        while (true) {
            val cachedFrameId = pageTable[pageId]
            if (cachedFrameId == null || frames[cachedFrameId].pinCount.get() == 0) return cachedFrameId
            if (remainingNanos <= 0) {
                throw StorageEngineException(
                    ErrorCode.PAGE_IN_USE,
                    EngineErrorDetail(
                        pageId = pageId,
                        reason = "Page is currently in use (pin count > 0) and cannot be allocated again.",
                    ),
                )
            }
            remainingNanos = pinReleased.awaitNanos(remainingNanos)
        }
    }

    /**
     * Called from [PageLock.close] when a page is done being used. Looks up the frame and
     * decrements pinCount. Doesn't touch [Frame.isDirty] itself - that's set immediately by
     * [PageLock.asWriteView]/[PageLock.setDirty] as soon as a mutation happens, not deferred to
     * unpin time (issue #47).
     */
    fun unpinPage(pageId: Long) {
        val frame: Frame
        val frameId: Int

        globalLatch.lock()
        try {
            frameId =
                pageTable[pageId]
                    ?: throw StorageEngineException(
                        ErrorCode.PAGE_NOT_FOUND_IN_CACHE,
                        EngineErrorDetail(
                            pageId = pageId,
                            reason = "Unable to find page in buffer pool",
                        ),
                    )
            frame = frames[frameId]
            if (frame.pinCount.get() <= 0) return
            val pinCount = frame.pinCount.decrementAndGet()
            if (pinCount == 0) {
                replacer.unpin(frameId)
                pinReleased.signalAll()
            }
        } finally {
            globalLatch.unlock()
        }
    }

    /**
     * If [pageId] is dirty, writes the frame's current content to disk and clears the dirty flag.
     * Does nothing if it's already clean. Only briefly holds the frame's read lock, so it can run
     * concurrently with other readers while excluding writers.
     */
    fun flushPage(pageId: Long) {
        val frame: Frame
        val frameId: Int
        globalLatch.lock()
        try {
            frameId =
                pageTable[pageId]
                    ?: throw StorageEngineException(
                        ErrorCode.PAGE_NOT_FOUND_IN_CACHE,
                        EngineErrorDetail(
                            pageId = pageId,
                            reason = "Unable to find page in buffer pool",
                        ),
                    )
            frame = frames[frameId]
            frame.latch.readLock().lock()
        } finally {
            globalLatch.unlock()
        }
        try {
            val pageId: Long = frame.pageId.get()
            if (frame.isDirty.get()) {
                diskManager.writePage(pageId, frame.data)
                frame.isDirty.set(false)
            }
        } finally {
            frame.latch.readLock().unlock()
        }
    }

    /** Total page count on disk (regardless of caching status; delegates to [DiskManager]). */
    fun getNumPages() = diskManager.getNumPages()

    fun flushAllPage() {
        frames.forEach { frame ->
            if (frame.isDirty.get()) {
                frame.latch.readLock().lock()
                try {
                    // Deliberately check isDirty flag again.
                    if (frame.isDirty.get()) {
                        diskManager.writePage(frame.pageId.get(), frame.data)
                        frame.isDirty.set(false)
                    }
                } finally {
                    frame.latch.readLock().unlock()
                }
            }
        }
    }

    private fun getFreeFrameId() = if (freeList.isEmpty()) replacer.evict() else freeList.removeFirst()

    private companion object {
        /** How long [newPage] waits for a cached frame's pin to drop before giving up with `PAGE_IN_USE` (#106). */
        const val PIN_WAIT_TIMEOUT_MS = 500L
    }
}
