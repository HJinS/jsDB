package storage

import config.SimpleConfig
import config.StorageConfig
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.spyk
import io.mockk.verify
import storageEngine.BufferPoolManager
import storageEngine.DiskManager
import storageEngine.FreeSpaceManager
import storageEngine.MetaPageManager
import storageEngine.StorageManager
import storageEngine.lru.FrameNodePolicy
import storageEngine.page.SlottedPage
import util.LockMode
import util.PageType
import java.io.File
import kotlin.uuid.Uuid

/**
 * #95: [StorageManager.deletePage] puts the page on the free list and flushes it, but no longer drops its frame. The
 * frame stays cached - clean, holding the EMPTY page with the free list's next pointer - until LRU reclaims it, or
 * until `newPage` hands the id out again and reuses that very frame (#82).
 *
 * See `docs/buffer-pool/buffer-pool-manager.md`, "해제할 때 프레임을 버리지 않는다 (#95)".
 */
class FreedPageFrameTest :
    BehaviorSpec({
        val files = mutableListOf<File>()
        afterSpec { files.forEach { it.delete() } }

        val config = SimpleConfig(StorageConfig(dbPath = "unused", poolSize = 16))

        class Fixture(val storage: StorageManager, val pool: BufferPoolManager, val disk: DiskManager)

        fun newStorage(): Fixture {
            val storageConfig = config.storageConfig.copy(dbPath = "test-freed-frame-${Uuid.random()}.db")
            files += File(storageConfig.dbPath)
            val disk = spyk(DiskManager(storageConfig, config.indexConfig))
            val pool = BufferPoolManager(disk, FrameNodePolicy(storageConfig.midPointLruConfig), config.indexConfig, 16)
            MetaPageManager(pool).initialize()
            return Fixture(StorageManager(FreeSpaceManager(pool), pool, config.indexConfig), pool, disk)
        }

        fun Fixture.threeLeaves(): List<Long> =
            List(3) { storage.newPage(PageType.LEAF_NODE, LockMode.WRITE).use { it.pageId } }

        given("a page nobody pins") {
            `when`("it is freed") {
                then("its frame stays cached and clean, holding the EMPTY page") {
                    val fx = newStorage()
                    val ids = fx.threeLeaves()
                    fx.storage.deletePage(ids[1])

                    clearMocks(fx.disk, answers = false)
                    fx.pool.fetchPage(ids[1], LockMode.READ).use { lock ->
                        lock.frame.isDirty.get() shouldBe false // flushed by deletePage
                        lock.asReadView { SlottedPage(config.indexConfig, ids[1], it).type } shouldBe PageType.EMPTY
                    }
                    verify(exactly = 0) { fx.disk.readPage(ids[1], any()) } // a cache hit: the frame was kept
                    fx.disk.close()
                }
            }
        }

        given("a page someone still pins without holding its latch - a waiter in fetchPage") {
            `when`("it is freed") {
                then("the free succeeds, the pin can still be dropped, and newPage reuses the same frame") {
                    val fx = newStorage()
                    val ids = fx.threeLeaves()
                    val pin = fx.pool.fetchPage(ids[1], LockMode.READ).also { it.unlock() }

                    shouldNotThrowAny { fx.storage.deletePage(ids[1]) } // was PAGE_IN_USE
                    shouldNotThrowAny { pin.close() }

                    fx.storage.newPage(PageType.LEAF_NODE, LockMode.WRITE).use { reused ->
                        reused.pageId shouldBe ids[1] // the free list's head
                        reused.frameId shouldBe pin.frameId // #82: the cached frame is reused, not a second one
                    }
                    fx.disk.close()
                }
            }
        }
    })
