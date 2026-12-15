package index.btree

import config.SimpleConfig
import config.StorageConfig
import helper.CONCURRENCY
import helper.serializer.RowDataSerializerHelper
import index.serializer.MultiColumnKeySerializer
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.withClue
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.spyk
import kotlinx.serialization.serializer
import schema.ColumnType
import schema.IndexColumn
import schema.IndexKeySchema
import storageEngine.BufferPoolManager
import storageEngine.DiskManager
import storageEngine.FreeSpaceManager
import storageEngine.MetaPageManager
import storageEngine.StorageManager
import storageEngine.lru.FrameNodePolicy
import storageEngine.page.PageLock
import util.INVALID_PAGE_ID
import util.LockMode
import util.PageType
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

/**
 * #95: freeing a page used to drop its frame right away ([StorageManager.deletePage] step 3, the since-removed
 * `BufferPoolManager.deletePage`). Two problems came from that:
 *
 * 1. [BufferPoolManager.fetchPage] pins a frame *before* it waits for the latch, so a thread can hold a pin on the
 *    page a merge is about to free - one parked in `BTree.waitUntilFree` (#88), or a sibling `tryFetchPage` (#84)
 *    between its pin and its `tryLock`. Dropping the frame then throws `PAGE_IN_USE`.
 * 2. The id goes on the free list ([FreeSpaceManager.addFreePageID]) before the frame is dropped. Another thread's
 *    `newPage` can take that id in between and - through the #82 path - reuse that very frame, so the drop throws
 *    the brand-new page away. It was never written, so it reads back as EMPTY.
 *
 * The fix (B) is to stop dropping the frame: it stays cached, clean once flushed, and LRU reclaims it later.
 *
 * Neither window is hit reliably by timing (about once in 7000 leaf merges for 1), so both are forced by hooking the
 * merge's free. The hooks run on the merging thread itself: a pin or a frame belongs to the buffer pool, not to a
 * thread, so this is the same state another thread would leave behind - minus the timing.
 *
 * The tree: ascending keys until the root leaf splits into two leaves, then keys are deleted from the right leaf,
 * largest first, until it merges into the left one - which frees the right leaf's page.
 */
@Tags(CONCURRENCY)
class BTreeDeletePinnedPageTest :
    BehaviorSpec({
        timeout = 60 * 1000L

        val files = mutableListOf<File>()
        afterSpec { files.forEach { it.delete() } }

        class Fixture(
            val tree: TypedBTree<PaddedRef>,
            val pool: BufferPoolManager,
            val freeSpace: FreeSpaceManager,
            val storage: StorageManager,
            private val root: AtomicLong,
            private val disk: DiskManager,
        ) {
            val rootPageId: Long get() = root.get()
            fun close() = disk.close()
        }

        fun newTree(): Fixture {
            val config =
                SimpleConfig(StorageConfig(dbPath = "test-btree-delete-pinned-${Uuid.random()}.db", poolSize = 1024))
            files += File(config.storageConfig.dbPath)
            val disk = DiskManager(config.storageConfig, config.indexConfig)
            val pool = spyk(
                BufferPoolManager(
                    disk,
                    FrameNodePolicy(config.storageConfig.midPointLruConfig),
                    config.indexConfig,
                    1024,
                ),
            )
            MetaPageManager(pool).initialize()
            val freeSpace = spyk(FreeSpaceManager(pool))
            val storage = spyk(StorageManager(freeSpace, pool, config.indexConfig))
            val root = AtomicLong(INVALID_PAGE_ID)
            val tree = TypedBTree(
                BTree("test", "test table", storage, config.indexConfig, INVALID_PAGE_ID) { root.set(it) },
                MultiColumnKeySerializer(IndexKeySchema(listOf(IndexColumn("v", ColumnType.INT, descending = false)))),
                RowDataSerializerHelper(serializer<PaddedRef>()),
            )
            return Fixture(tree, pool, freeSpace, storage, root, disk)
        }

        fun Fixture.insertKey(key: Int) = tree.insert(listOf(key), PaddedRef(key))

        fun Fixture.allKeys(): List<Int> = tree.scan(null, ScanDirection.FORWARD, false).map {
            it.first.single() as Int
        }

        /** Keys 0, 1, 2, ... up to and including the one that splits the root leaf into two leaves. */
        fun Fixture.insertUntilRootSplits(): List<Int> {
            insertKey(0)
            val leafRoot = rootPageId
            var key = 0
            while (rootPageId == leafRoot) insertKey(++key)
            return (0..key).toList()
        }

        /** Deletes [keys] in order until a page is freed ([freed] turns non-zero). Returns the keys it deleted. */
        fun Fixture.deleteUntilFreed(keys: List<Int>, freed: AtomicLong): List<Int> {
            val removed = mutableListOf<Int>()
            for (key in keys) {
                tree.delete(listOf(key))
                removed += key
                if (freed.get() != 0L) break
            }
            return removed
        }

        given("two leaves under the root, the right one about to merge into the left") {
            `when`("someone still pins the right leaf while the merge frees it") {
                then("the delete succeeds, the tree is intact, and the page is handed out again once unpinned") {
                    val fx = newTree()
                    val keys = fx.insertUntilRootSplits()

                    // Right after the id goes on the free list, pin the page and let go of its latch: a pin with no
                    // latch is exactly what a waiter in fetchPage (or a sibling tryFetchPage) leaves behind.
                    val freed = AtomicLong(0)
                    var pin: PageLock? = null
                    every { fx.freeSpace.addFreePageID(any()) } answers {
                        callOriginal()
                        val pageId = firstArg<Long>()
                        if (freed.compareAndSet(0L, pageId)) {
                            pin = fx.pool.fetchPage(pageId, LockMode.READ).also { it.unlock() }
                        }
                    }

                    val removed = shouldNotThrowAny { fx.deleteUntilFreed(keys.reversed(), freed) } // was PAGE_IN_USE
                    withClue("no page was freed - the right leaf never merged") { freed.get() shouldNotBe 0L }
                    withClue("the pin holder could not let go of its pin") {
                        shouldNotThrowAny { pin?.close() }
                    }

                    fx.allKeys() shouldBe keys - removed.toSet()
                    removed.forEach { fx.tree.search(listOf(it)).shouldBeNull() }

                    withClue("the freed page should be the free list's head, and reusable now that nobody pins it") {
                        val reused = shouldNotThrowAny { fx.storage.newPage(PageType.LEAF_NODE, LockMode.WRITE) }
                        reused.pageId shouldBe freed.get()
                        reused.close()
                    }
                    fx.close()
                }
            }

            `when`("the freed id is handed out again by newPage before the free is over") {
                then("that new page survives") {
                    val fx = newTree()
                    val keys = fx.insertUntilRootSplits()

                    // The allocation runs as late in the free as possible: right after its flushPage - so the new page
                    // isn't written to disk by it, and a frame drop after that would lose it - or, if the free no
                    // longer flushes, as it returns.
                    val freed = AtomicLong(0)
                    val reusedId = AtomicLong(0)
                    val allocated = AtomicBoolean(false)
                    fun allocateOnce() {
                        if (!allocated.compareAndSet(false, true)) return
                        fx.storage.newPage(PageType.LEAF_NODE, LockMode.WRITE).use { reusedId.set(it.pageId) }
                    }
                    every { fx.pool.flushPage(any()) } answers {
                        callOriginal()
                        allocateOnce()
                    }
                    every { fx.storage.deletePage(any()) } answers {
                        callOriginal()
                        freed.compareAndSet(0L, firstArg())
                        allocateOnce()
                    }

                    shouldNotThrowAny { fx.deleteUntilFreed(keys.reversed(), freed) }
                    withClue("no page was freed - the right leaf never merged") { freed.get() shouldNotBe 0L }
                    withClue("newPage should have been handed the page just freed") {
                        reusedId.get() shouldBe freed.get()
                    }

                    withClue("page ${reusedId.get()} was handed out as a new leaf, so it must still read as one") {
                        val lock = shouldNotThrowAny { fx.storage.fetchPage(reusedId.get(), LockMode.READ) }
                        lock.close() // was INVALID_PAGE_TYPE (EMPTY): the frame was dropped before it was written
                    }
                    fx.close()
                }
            }
        }
    })
