package storage

import config.SimpleConfig
import exception.StorageEngineException
import helper.shouldThrowCode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import storageEngine.BufferPoolManager
import storageEngine.DiskManager
import storageEngine.lru.FrameNodePolicy
import util.ErrorCode
import util.INVALID_PAGE_ID
import util.LockMode
import java.util.concurrent.CountDownLatch

class BufferPoolManagerTest :
    BehaviorSpec({
        given("an empty BufferPoolManager") {
            val replacer = FrameNodePolicy(midpointLruConfig)
            val bufferPoolManager = BufferPoolManager(diskManager, replacer, indexConfig, 1024)
            var pageId = 1L
            clearMocks(diskManager)
            val pageLock1 = bufferPoolManager.fetchPage(pageId, LockMode.READ)
            val frame1 = pageLock1.frame
            `when`("fetch page with ${LockMode.READ}") {
                then("the frame's pinCount should be 1") {
                    frame1.pinCount.get() shouldBe 1
                }
                then("the frame's isDirty should be false") {
                    frame1.isDirty.get() shouldBe false
                }
                then("diskManager.readPage should be called") {
                    verify(exactly = 1) { diskManager.readPage(pageId, frame1.data) }
                }
                then("the frame should have read lock") {
                    frame1.latch.isWriteLocked shouldBe false
                }
            }
            `when`("close page lock") {
                pageLock1.close()
                then("the frame's pinCount should be 0") {
                    frame1.pinCount.get() shouldBe 0
                }
                then("the frame's isDirty should be false") {
                    frame1.isDirty.get() shouldBe false
                }
            }
            clearMocks(diskManager)
            val pageLock2 = bufferPoolManager.fetchPage(2L, LockMode.WRITE)
            val frame2 = pageLock2.frame
            `when`("fetch page with ${LockMode.WRITE}") {
                then("the frame's pinCount should be 1") {
                    frame2.pinCount.get() shouldBe 1
                }
                then("the frame's isDirty should be false") {
                    frame2.isDirty.get() shouldBe false
                }
                then("diskManager.readPage should be called") {
                    verify(exactly = 1) { diskManager.readPage(2L, frame2.data) }
                }
                then("the frame should have read lock") {
                    frame2.latch.isWriteLocked shouldBe true
                }
            }
            `when`("delete page 1L") {
                bufferPoolManager.deletePage(1L)
                then("frame's pageId should be $INVALID_PAGE_ID") {
                    frame1.pageId.get() shouldBe INVALID_PAGE_ID
                }
                then("frame's isDirty should be false") {
                    frame1.isDirty.get() shouldBe false
                }
            }
            `when`("delete page 2L") {
                then("PageInUseException should be thrown") {
                    shouldThrowCode<StorageEngineException>(ErrorCode.PAGE_IN_USE) { bufferPoolManager.deletePage(2L) }
                }
            }
            `when`("close page 2L") {
                then("PageInUseException should be thrown") {
                    shouldThrowCode<StorageEngineException>(ErrorCode.PAGE_IN_USE) { bufferPoolManager.deletePage(2L) }
                }
            }
            clearMocks(diskManager)
            val pageId3 = 3L
            val pageLock3 = bufferPoolManager.newPage(pageId3)
            val frame3 = pageLock3.frame
            `when`("new page 3") {
                then("the frame's pageId should be $pageId3") {
                    frame3.pageId.get() shouldBe pageId3
                }
                then("the frame should be dirty") {
                    frame3.isDirty.get() shouldBe true
                }
                then("the frame has write lock") {
                    frame3.latch.isWriteLocked shouldBe true
                }
                then("the diskManager.writePage should not be called") {
                    verify(exactly = 0) { diskManager.writePage(pageId3, frame3.data) }
                    verify(exactly = 0) { diskManager.readPage(pageId3, frame3.data) }
                }
            }
            `when`("unpin page which doesn't exist") {
                then("should throw PageNotFoundInCacheException") {
                    shouldThrowCode<StorageEngineException>(ErrorCode.PAGE_NOT_FOUND_IN_CACHE) {
                        bufferPoolManager.unpinPage(4L)
                    }
                }
            }
            `when`("flush page which doesn't exist") {
                then("should throw PageNotFoundInCacheException") {
                    shouldThrowCode<StorageEngineException>(ErrorCode.PAGE_NOT_FOUND_IN_CACHE) {
                        bufferPoolManager.flushPage(4L)
                    }
                }
            }
            `when`("flush page 3") {
                pageLock3.setDirty()
                pageLock3.close()
                clearMocks(diskManager)
                bufferPoolManager.flushPage(pageId3)
                then("diskManager.writePage should be called") {
                    verify(exactly = 1) { diskManager.writePage(pageId3, frame3.data) }
                }
                then("the frame should not be dirty") {
                    frame3.isDirty.get() shouldBe false
                }
            }
        }

        given("a full BufferPoolManager") {
            val replacer = FrameNodePolicy(midpointLruConfig)
            val bufferPoolManager = BufferPoolManager(diskManager, replacer, indexConfig, 2)
            clearMocks(diskManager)
            val pageLock1 = bufferPoolManager.fetchPage(1L, LockMode.WRITE)
            bufferPoolManager.fetchPage(2L, LockMode.READ)
            pageLock1.setDirty()
            `when`("fetch page3 with ${LockMode.READ}") {
                then("LRUEvictException error should be thrown because all frame is pinned.") {
                    val error =
                        shouldThrowCode<StorageEngineException>(ErrorCode.UNEXPECTED) {
                            bufferPoolManager.fetchPage(3L, LockMode.READ)
                        }
                    (error.cause as StorageEngineException).code shouldBe ErrorCode.LRU_EVICT
                }
            }
            `when`("close dirty page lock") {
                pageLock1.close()
                val frame1 = pageLock1.frame
                then("the frame's pinCount should be 0") {
                    frame1.pinCount.get() shouldBe 0
                }
                then("the frame's isDirty should be true") {
                    frame1.isDirty.get() shouldBe true
                }
            }
            `when`("fetchPage 1 again") {
                clearMocks(diskManager)
                val pageLock1 = bufferPoolManager.fetchPage(1L, LockMode.WRITE)
                val frame1 = pageLock1.frame
                then("the frame's pinCount should be 1") {
                    frame1.pinCount.get() shouldBe 1
                }
                then("the frame's isDirty should be true(not flushed yet)") {
                    frame1.isDirty.get() shouldBe true
                }
                then("no diskManager should be called") {
                    verify(exactly = 0) { diskManager.readPage(1L, frame1.data) }
                    verify(exactly = 0) { diskManager.writePage(1L, frame1.data) }
                }
                then("the frame should have write lock") {
                    frame1.latch.isWriteLocked shouldBe true
                }
                pageLock1.close()
            }
            `when`("fetchPage 1 again with LockMode: ${LockMode.READ}") {
                clearMocks(diskManager)
                val pageLock1 = bufferPoolManager.fetchPage(1L, LockMode.READ)
                val frame1 = pageLock1.frame
                then("the frame's pinCount should be 1") {
                    frame1.pinCount.get() shouldBe 1
                }
                then("the frame's isDirty should be true(not flushed yet)") {
                    frame1.isDirty.get() shouldBe true
                }
                then("no diskManager should be called") {
                    verify(exactly = 0) { diskManager.readPage(1L, frame1.data) }
                    verify(exactly = 0) { diskManager.writePage(1L, frame1.data) }
                }
                then("the frame should have read lock") {
                    frame1.latch.isWriteLocked shouldBe false
                }
                pageLock1.close()
            }

            clearMocks(diskManager)
            val pageLock3 = bufferPoolManager.fetchPage(3L, LockMode.WRITE)
            val frame3 = pageLock3.frame
            `when`("fetch page3") {
                then("the frame's pinCount should be 1") {
                    frame3.pinCount.get() shouldBe 1
                }
                then("the frame's isDirty should be false") {
                    frame3.isDirty.get() shouldBe false
                }
                then("diskManager.writePage should be called(page 1 should be evicted)") {
                    verify(exactly = 1) { diskManager.writePage(1L, frame3.data) }
                }
                then("the frame should have read lock") {
                    frame3.latch.isWriteLocked shouldBe true
                }
            }

            `when`("close dirty page 3 lock") {
                pageLock3.setDirty()
                pageLock3.close()
                val frame3 = pageLock3.frame
                then("the frame's pinCount should be 0") {
                    frame3.pinCount.get() shouldBe 0
                }
                then("the frame's isDirty should be true") {
                    frame3.isDirty.get() shouldBe true
                }
            }

            `when`("get new page 4") {
                clearMocks(diskManager)
                val pageId4 = 4L
                val pageLock4 = bufferPoolManager.newPage(pageId4)
                val frame4 = pageLock4.frame
                then("the frame's pinCount should be 1") {
                    frame4.pinCount.get() shouldBe 1
                }
                then("the frame's isDirty should be true") {
                    frame4.isDirty.get() shouldBe true
                }
                then("diskManager.writePage should be called(page 3 should be evicted)") {
                    verify(exactly = 1) { diskManager.writePage(3L, frame4.data) }
                }
                then("the frame should have read lock") {
                    frame4.latch.isWriteLocked shouldBe true
                }
            }
        }

        given("as empty BufferPoolManager with 2 thread(read/write)") {
            val replacer = FrameNodePolicy(midpointLruConfig)
            val bufferPoolManager = BufferPoolManager(diskManager, replacer, indexConfig, 2)
            clearMocks(diskManager)
            val threadLatch1 = CountDownLatch(1)
            val threadLatch2 = CountDownLatch(1)
            val thread1 = Thread {
                bufferPoolManager.fetchPage(1L, LockMode.WRITE)
                threadLatch1.countDown()
                while (true) {
                    Thread.sleep(500)
                }
            }
            val thread2 = Thread {
                threadLatch1.await()
                threadLatch2.countDown()
                bufferPoolManager.fetchPage(1L, LockMode.READ)
            }
            `when`("1 thread have write lock to page 1L") {
                thread1.start()
                then("2 thread should wait to read the page 1L") {
                    thread2.start()
                    threadLatch2.await()
                    Thread.sleep(50)
                    thread2.state shouldBe Thread.State.WAITING
                }
            }
            thread1.interrupt()
            thread2.interrupt()
        }

        given("as empty BufferPoolManager with 2 thread(read/read)") {
            val replacer = FrameNodePolicy(midpointLruConfig)
            val bufferPoolManager = BufferPoolManager(diskManager, replacer, indexConfig, 2)
            clearMocks(diskManager)
            val threadLatch1 = CountDownLatch(1)
            val threadLatch2 = CountDownLatch(1)
            val thread1 = Thread {
                bufferPoolManager.fetchPage(1L, LockMode.READ)
                threadLatch1.countDown()
                while (true) {
                    Thread.sleep(500)
                }
            }
            val thread2 = Thread {
                threadLatch1.await()
                threadLatch2.countDown()
                bufferPoolManager.fetchPage(1L, LockMode.READ)
            }
            `when`("1 thread have write lock to page 1L") {
                thread1.start()
                then("2 thread should wait to read the page 1L") {
                    thread2.start()
                    threadLatch2.await()
                    Thread.sleep(50)
                    thread2.state shouldBe Thread.State.TERMINATED
                }
            }
            thread1.interrupt()
            thread2.interrupt()
        }

        // issue #58, checklist item 4: inject a one-off disk failure and verify the rollback leaves
        // the pool in a clean, retryable state - not just that the exception propagates.
        given("a BufferPoolManager (pool size 1) whose diskManager.readPage fails once, then recovers") {
            val replacer = FrameNodePolicy(midpointLruConfig)
            val bufferPoolManager = BufferPoolManager(diskManager, replacer, indexConfig, 1)
            val pageId = 50L
            clearMocks(diskManager)
            // Grab a stable reference to the pool's one-and-only frame via an unrelated warmup fetch,
            // so the failure `then` below can inspect it directly (pool size 1 guarantees fetchPage
            // always reuses this exact same Frame instance).
            val warmupLock = bufferPoolManager.fetchPage(999L, LockMode.READ)
            val frame = warmupLock.frame
            warmupLock.close()
            clearMocks(diskManager)
            every { diskManager.readPage(pageId, any()) } throws RuntimeException("simulated read failure")
            `when`("fetching the page while the disk is failing") {
                then(
                    "the failure should propagate and the frame should be discarded (reset to $INVALID_PAGE_ID), not left holding the failed pageId",
                ) {
                    shouldThrow<RuntimeException> { bufferPoolManager.fetchPage(pageId, LockMode.READ) }
                    frame.pageId.get() shouldBe INVALID_PAGE_ID
                    frame.pinCount.get() shouldBe 0
                }
                then("retrying after the disk recovers should reuse the same frame cleanly") {
                    every { diskManager.readPage(pageId, any()) } just Runs
                    val pageLock = bufferPoolManager.fetchPage(pageId, LockMode.READ)
                    frame.frameId shouldBe 0
                    frame.pageId.get() shouldBe pageId
                    frame.pinCount.get() shouldBe 1
                    frame.latch.isWriteLocked shouldBe false
                    verify(exactly = 2) { diskManager.readPage(pageId, any()) }
                    pageLock.close()
                    frame.pinCount.get() shouldBe 0
                }
            }
        }

        given("a BufferPoolManager (pool size 1) whose diskManager.writePage fails once when evicting a dirty victim") {
            val replacer = FrameNodePolicy(midpointLruConfig)
            val bufferPoolManager = BufferPoolManager(diskManager, replacer, indexConfig, 1)
            val victimPageId = 60L
            val newPageId = 61L
            clearMocks(diskManager)
            val victimLock = bufferPoolManager.fetchPage(victimPageId, LockMode.WRITE)
            victimLock.setDirty()
            victimLock.close()
            every { diskManager.writePage(victimPageId, any()) } throws RuntimeException("simulated write failure")
            `when`("fetching a different page evicts the dirty victim and the write-back fails") {
                then("the failure should propagate and the victim's mapping should be restored, not discarded") {
                    shouldThrow<RuntimeException> { bufferPoolManager.fetchPage(newPageId, LockMode.READ) }
                    // The victim is still fetchable (its old mapping was restored) and still dirty
                    // (write-back never actually happened) - not silently lost.
                    val retryVictimLock = bufferPoolManager.fetchPage(victimPageId, LockMode.READ)
                    val victimFrame = retryVictimLock.frame
                    victimFrame.pageId.get() shouldBe victimPageId
                    victimFrame.pinCount.get() shouldBe 1
                    victimFrame.isDirty.get() shouldBe true
                    retryVictimLock.close()
                    victimFrame.pinCount.get() shouldBe 0
                }
                then(
                    "retrying to fetch the new page after the disk recovers should succeed and evict the victim cleanly",
                ) {
                    clearMocks(diskManager, answers = false, recordedCalls = true, childMocks = false)
                    every { diskManager.writePage(victimPageId, any()) } just Runs
                    val newLock = bufferPoolManager.fetchPage(newPageId, LockMode.READ)
                    val newFrame = newLock.frame
                    newFrame.pageId.get() shouldBe newPageId
                    newFrame.pinCount.get() shouldBe 1
                    verify(exactly = 1) { diskManager.writePage(victimPageId, any()) }
                    newLock.close()
                    newFrame.pinCount.get() shouldBe 0
                }
            }
        }

        // Issue #47: BufferPoolManager.flushAllPage() - unlike flushPage, sweeps every frame in the
        // pool once, writing back only the ones still dirty.
        given("a BufferPoolManager with a mix of dirty and clean frames") {
            val replacer = FrameNodePolicy(midpointLruConfig)
            val bufferPoolManager = BufferPoolManager(diskManager, replacer, indexConfig, 4)
            clearMocks(diskManager)

            val dirtyLock1 = bufferPoolManager.newPage(200L) // dirty from the moment it's created
            val dirtyLock2 = bufferPoolManager.newPage(201L)
            val cleanLock = bufferPoolManager.fetchPage(202L, LockMode.READ) // plain read, never dirtied
            dirtyLock1.close()
            dirtyLock2.close()
            cleanLock.close()
            clearMocks(diskManager)

            `when`("calling flushAllPage") {
                bufferPoolManager.flushAllPage()

                then("only the frames that were actually dirty get written to disk") {
                    verify(exactly = 1) { diskManager.writePage(200L, dirtyLock1.frame.data) }
                    verify(exactly = 1) { diskManager.writePage(201L, dirtyLock2.frame.data) }
                    verify(exactly = 0) { diskManager.writePage(202L, any()) }
                }
                then("every frame is clean afterward") {
                    dirtyLock1.frame.isDirty.get() shouldBe false
                    dirtyLock2.frame.isDirty.get() shouldBe false
                    cleanLock.frame.isDirty.get() shouldBe false
                }
            }

            `when`("calling flushAllPage again with nothing dirty") {
                clearMocks(diskManager)
                bufferPoolManager.flushAllPage()

                then("no writes happen at all") {
                    verify(exactly = 0) { diskManager.writePage(any(), any()) }
                }
            }
        }
    }) {
    companion object {
        private val config = SimpleConfig()
        val midpointLruConfig = config.storageConfig.midPointLruConfig
        val indexConfig = config.indexConfig
        val diskManager = mockk<DiskManager>(relaxed = true)
    }
}
