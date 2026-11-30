package storage

import config.SimpleConfig
import config.StorageConfig
import exception.StorageEngineException
import helper.shouldThrowCode
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import storageEngine.BufferPoolManager
import storageEngine.DiskManager
import storageEngine.FreeSpaceManager
import storageEngine.MetaPageManager
import storageEngine.StorageManager
import storageEngine.lru.FrameNodePolicy
import storageEngine.page.SlottedPage
import util.ErrorCode
import util.LockMode
import util.PageType
import java.io.File
import kotlin.uuid.Uuid

/**
 * #90: a freed page must stop looking like a live B+tree node, so anything still holding its id fails loudly
 * ([ErrorCode.INVALID_PAGE_TYPE]) instead of quietly reading the dead node's contents.
 */
class FreedPageTypeTest :
    BehaviorSpec({
        val files = mutableListOf<File>()
        afterSpec { files.forEach { it.delete() } }

        val config = SimpleConfig(StorageConfig(dbPath = "unused", poolSize = 16))

        fun newStorage(): Pair<StorageManager, DiskManager> {
            val storageConfig = config.storageConfig.copy(dbPath = "test-freed-page-${Uuid.random()}.db")
            files += File(storageConfig.dbPath)
            val disk = DiskManager(storageConfig, config.indexConfig)
            val pool = BufferPoolManager(disk, FrameNodePolicy(storageConfig.midPointLruConfig), config.indexConfig, 16)
            MetaPageManager(pool).initialize()
            return StorageManager(FreeSpaceManager(pool), pool, config.indexConfig) to disk
        }

        given("a node page that has been freed") {
            `when`("something fetches it by its old id") {
                then("the fetch fails with INVALID_PAGE_TYPE, blocking or not") {
                    val (storage, disk) = newStorage()
                    val ids = List(3) { storage.newPage(PageType.LEAF_NODE, LockMode.WRITE).use { it.pageId } }
                    storage.deletePage(ids[1])

                    shouldThrowCode<StorageEngineException>(ErrorCode.INVALID_PAGE_TYPE) {
                        storage.fetchPage(ids[1], LockMode.READ)
                    }
                    shouldThrowCode<StorageEngineException>(ErrorCode.INVALID_PAGE_TYPE) {
                        storage.tryFetchPage(ids[1], LockMode.READ)
                    }
                    disk.close()
                }
            }

            `when`("it is handed out again by newPage") {
                then("it comes back as the type asked for") {
                    val (storage, disk) = newStorage()
                    val ids = List(3) { storage.newPage(PageType.LEAF_NODE, LockMode.WRITE).use { it.pageId } }
                    storage.deletePage(ids[1])

                    val reused = storage.newPage(PageType.INTERNAL_NODE, LockMode.WRITE).use { it.pageId }
                    reused shouldBe ids[1]
                    storage.fetchPage(reused, LockMode.READ).use { lock ->
                        lock.asReadView { SlottedPage(config.indexConfig, reused, it).type } shouldBe
                            PageType.INTERNAL_NODE
                    }
                    disk.close()
                }
            }
        }
    })
