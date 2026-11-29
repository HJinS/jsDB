package storage

import config.SimpleConfig
import config.StorageConfig
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import storageEngine.BufferPoolManager
import storageEngine.DiskManager
import storageEngine.lru.FrameNodePolicy
import util.LockMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

/**
 * #84: [BufferPoolManager.tryFetchPage] - [BufferPoolManager.fetchPage] that returns null instead of waiting for
 * another thread's latch, and leaves no pin behind when it does.
 */
class BufferPoolTryFetchTest :
    BehaviorSpec({
        val files = mutableListOf<File>()
        afterSpec { files.forEach { it.delete() } }

        val markerOffset = 64

        /** A pool over a fresh file with pages 1..[count] on disk (marker = page id), nothing pinned. */
        fun newPool(count: Int = 4, poolSize: Int = 8): Pair<BufferPoolManager, DiskManager> {
            val config = SimpleConfig(StorageConfig(dbPath = "test-try-fetch-${Uuid.random()}.db", poolSize = poolSize))
            files += File(config.storageConfig.dbPath)
            val disk = DiskManager(config.storageConfig, config.indexConfig)
            val pool =
                BufferPoolManager(
                    disk,
                    FrameNodePolicy(config.storageConfig.midPointLruConfig),
                    config.indexConfig,
                    poolSize,
                )
            for (id in 1L..count) {
                pool.newPage(id).use { lock -> lock.asWriteView { it.putInt(markerOffset, id.toInt()) } }
                pool.flushPage(id)
            }
            return pool to disk
        }

        /**
         * Holds [pageId] in [mode] on another thread until the returned function is called. Latches are per thread, so
         * the holder has to be a real other thread for "held by someone else" to mean anything.
         */
        fun BufferPoolManager.holdOnAnotherThread(pageId: Long, mode: LockMode): () -> Unit {
            val acquired = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holder = thread(isDaemon = true) {
                fetchPage(pageId, mode).use {
                    acquired.countDown()
                    release.await()
                }
            }
            acquired.await(5, TimeUnit.SECONDS) shouldBe true
            return {
                release.countDown()
                holder.join(5000)
            }
        }

        fun BufferPoolManager.pinCountOf(pageId: Long): Int =
            fetchPage(pageId, LockMode.READ).use { it.frame.pinCount.get() - 1 }

        given("a page nobody holds") {
            `when`("it is cached") {
                then("tryFetchPage locks it in either mode") {
                    val (pool, disk) = newPool()
                    pool.fetchPage(2, LockMode.READ).close() // cached, unpinned
                    for (mode in LockMode.entries) {
                        val lock = pool.tryFetchPage(2, mode).shouldNotBeNull()
                        lock.isReadLocked shouldBe (mode == LockMode.READ)
                        lock.isWriteLocked shouldBe (mode == LockMode.WRITE)
                        lock.close()
                    }
                    pool.pinCountOf(2) shouldBe 0
                    disk.close()
                }
            }

            `when`("it is not cached") {
                then("tryFetchPage reads it from disk, like fetchPage") {
                    val (pool, disk) = newPool(count = 12, poolSize = 4) // pages 1..8 were evicted on the way
                    for (mode in LockMode.entries) {
                        pool.tryFetchPage(3, mode).shouldNotBeNull().use { lock ->
                            lock.asReadView { it.getInt(markerOffset) } shouldBe 3
                        }
                        for (id in 9L..12L) pool.fetchPage(id, LockMode.READ).close() // evict 3 again
                    }
                    disk.close()
                }
            }
        }

        given("a page another thread holds") {
            `when`("the holder has it WRITE") {
                then("tryFetchPage returns null in either mode, without waiting and without leaving a pin") {
                    val (pool, disk) = newPool()
                    val release = pool.holdOnAnotherThread(2, LockMode.WRITE)
                    for (mode in LockMode.entries) {
                        val started = System.nanoTime()
                        pool.tryFetchPage(2, mode).shouldBeNull()
                        (System.nanoTime() - started < 1_000_000_000L) shouldBe true
                    }
                    release()
                    pool.pinCountOf(2) shouldBe 0
                    shouldNotThrowAny { pool.deletePage(2) } // PAGE_IN_USE if a pin had leaked
                    disk.close()
                }
            }

            `when`("the holder has it READ") {
                then("another reader gets in, a writer doesn't") {
                    val (pool, disk) = newPool()
                    val release = pool.holdOnAnotherThread(2, LockMode.READ)
                    pool.tryFetchPage(2, LockMode.READ).shouldNotBeNull().close()
                    pool.tryFetchPage(2, LockMode.WRITE).shouldBeNull()
                    release()
                    pool.pinCountOf(2) shouldBe 0
                    disk.close()
                }
            }
        }

        given("a page this thread already holds WRITE") {
            // A merge can reach, as the deleted leaf's right neighbour, a sibling it locked a moment ago.
            `when`("tryFetchPage asks for it WRITE again") {
                then("it gets it (latches are reentrant), and both locks release cleanly") {
                    val (pool, disk) = newPool()
                    val first = pool.fetchPage(2, LockMode.WRITE)
                    val second = pool.tryFetchPage(2, LockMode.WRITE).shouldNotBeNull()
                    second.close()
                    first.close()
                    pool.pinCountOf(2) shouldBe 0
                    pool.tryFetchPage(2, LockMode.WRITE).shouldNotBeNull().close() // nothing left locked
                    disk.close()
                }
            }
        }
    })
