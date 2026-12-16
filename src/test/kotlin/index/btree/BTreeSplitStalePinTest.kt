package index.btree

import config.SimpleConfig
import config.StorageConfig
import helper.Background
import helper.CONCURRENCY
import helper.globalLatchForTest
import helper.serializer.RowDataSerializerHelper
import index.serializer.MultiColumnKeySerializer
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.spyk
import io.mockk.verify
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
import util.INVALID_PAGE_ID
import util.LockMode
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

/**
 * #106 at the B-tree level: a leaf split moves the upper half of the records out of the node (`node.split()`, which
 * `deleteData`s them) and only then asks `StorageManager.newPage` for the page they go to. If that `newPage` throws, the
 * moved records are written nowhere - they are gone, not just the one insert that failed.
 *
 * `newPage` throws `PAGE_IN_USE` when the id the free list hands out still has a cached frame with a pin on it (#82
 * check). Since #95 a freed page's frame stays cached, and a stale pin on it - a thread parked in `waitUntilFree`
 * (#88), or a sibling `tryFetchPage` (#84) between its pin and its failed `tryLock` - is enough.
 *
 * The tree: ascending keys until the root leaf splits into two leaves; then keys are deleted from the right leaf,
 * largest first, until it merges into the left one, which puts the right leaf's page at the head of the free list.
 * That page gets a stale pin (pinned, latch let go - as the test thread, so the timing is fixed), and the deleted keys
 * go back in on another thread until the left leaf splits and is handed the freed page.
 *
 * With B-1 the split's `newPage` waits for the pin; the test drops the pin once that thread is parked, and every key
 * must be there afterwards.
 */
@Tags(CONCURRENCY)
class BTreeSplitStalePinTest :
    BehaviorSpec({
        timeout = SPEC_TIMEOUT_MILLIS

        val files = mutableListOf<File>()
        afterSpec { files.forEach { it.delete() } }

        class Fixture(
            val tree: TypedBTree<PaddedRef>,
            val pool: BufferPoolManager,
            val freeSpace: FreeSpaceManager,
            private val root: AtomicLong,
            private val disk: DiskManager,
        ) {
            val rootPageId: Long get() = root.get()
            fun close() = disk.close()
        }

        fun newTree(): Fixture {
            val config =
                SimpleConfig(
                    StorageConfig(dbPath = "test-btree-split-stale-pin-${Uuid.random()}.db", poolSize = POOL_SIZE),
                )
            files += File(config.storageConfig.dbPath)
            val disk = DiskManager(config.storageConfig, config.indexConfig)
            val pool = spyk(
                BufferPoolManager(
                    disk,
                    FrameNodePolicy(config.storageConfig.midPointLruConfig),
                    config.indexConfig,
                    POOL_SIZE,
                ),
            )
            MetaPageManager(pool).initialize()
            val freeSpace = spyk(FreeSpaceManager(pool))
            val storage = StorageManager(freeSpace, pool, config.indexConfig)
            val root = AtomicLong(INVALID_PAGE_ID)
            val tree = TypedBTree(
                BTree("test", "test table", storage, config.indexConfig, INVALID_PAGE_ID) { root.set(it) },
                MultiColumnKeySerializer(IndexKeySchema(listOf(IndexColumn("v", ColumnType.INT, descending = false)))),
                RowDataSerializerHelper(serializer<PaddedRef>()),
            )
            return Fixture(tree, pool, freeSpace, root, disk)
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

        given("a freed leaf page at the head of the free list, its frame still cached with a stale pin on it") {
            `when`("a leaf split is handed that page id") {
                then("the split waits for the pin instead of failing, and no record is lost") {
                    val fx = newTree()
                    val keys = fx.insertUntilRootSplits()

                    val freed = AtomicLong(0)
                    every { fx.freeSpace.addFreePageID(any()) } answers {
                        callOriginal()
                        freed.compareAndSet(0L, firstArg())
                    }
                    val removed = fx.deleteUntilFreed(keys.reversed(), freed)
                    val freedPageId = freed.get()
                    withClue("setup: no page was freed - the right leaf never merged") { freedPageId shouldNotBe 0L }

                    val stale = fx.pool.fetchPage(freedPageId, LockMode.READ).also { it.unlock() }

                    // Putting the deleted keys back fills the left leaf up to where it split before, so it splits again.
                    val reinserted = ConcurrentLinkedQueue<Int>()
                    val writer = Background("re-insert") {
                        removed.reversed().forEach {
                            fx.insertKey(it)
                            reinserted += it
                        }
                    }
                    writer.awaitParkedOutside(fx.pool.globalLatchForTest()) // B-1: parked in the split's newPage
                    stale.close()
                    val outcome = writer.awaitResult()

                    val expected = (keys - removed.toSet() + reinserted).sorted()
                    val actual = fx.allKeys()
                    assertSoftly {
                        withClue("records lost - in the tree or re-inserted, but no longer found") {
                            (expected - actual.toSet()).shouldBeEmpty()
                        }
                        actual shouldBe expected
                        withClue("the re-insert should not fail (was PAGE_IN_USE from the split's newPage)") {
                            outcome.exceptionOrNull().shouldBeNull()
                        }
                    }
                    withClue("setup: the split should have been handed the freed page") {
                        verify { fx.pool.newPage(freedPageId) }
                    }
                    fx.close()
                }
            }
        }
    }) {
    private companion object {
        const val SPEC_TIMEOUT_MILLIS = 60_000L

        /** Big enough that nothing is evicted: the freed leaf's frame stays cached, as in #95. */
        const val POOL_SIZE = 1024
    }
}
