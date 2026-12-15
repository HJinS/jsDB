package index.btree

import config.SimpleConfig
import config.StorageConfig
import helper.CONCURRENCY
import helper.serializer.RowDataSerializerHelper
import index.serializer.MultiColumnKeySerializer
import io.kotest.assertions.withClue
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.BehaviorSpec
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
import util.INVALID_PAGE_ID
import util.LockMode
import util.PageType
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

/**
 * #92: a descent reads `rootPageId` without a latch and only then latches that page. A root split landing in between
 * sends it down the old root, which by then is just the left half of the tree - keys that moved right are missed,
 * and an insert can land on the wrong side.
 *
 * Timing alone almost never hits that window, so each case parks one thread inside a spied
 * [StorageManager.fetchPage] right before it latches the old root, splits the root on the test thread, then lets the
 * parked thread go.
 *
 * The same unlatched read lets two first inserts into an empty tree both make a root; the root set last wins and the
 * other key is gone.
 *
 * Keys are 0, 10, 20, ... in ascending order, so the root leaf is full after `keysBeforeRootSplit` of them and the
 * next insert splits it.
 */
@Tags(CONCURRENCY)
class BTreeRootRaceTest :
    BehaviorSpec({
        timeout = 60 * 1000L

        val files = mutableListOf<File>()
        afterSpec { files.forEach { it.delete() } }

        val waitSeconds = 5L

        class Fixture(
            val tree: TypedBTree<PaddedRef>,
            val storage: StorageManager,
            private val root: AtomicLong,
            private val disk: DiskManager,
        ) {
            val rootPageId: Long get() = root.get()
            fun close() = disk.close()
        }

        fun newTree(): Fixture {
            val config =
                SimpleConfig(StorageConfig(dbPath = "test-btree-root-race-${Uuid.random()}.db", poolSize = 1024))
            files += File(config.storageConfig.dbPath)
            val disk = DiskManager(config.storageConfig, config.indexConfig)
            val pool =
                BufferPoolManager(
                    disk,
                    FrameNodePolicy(config.storageConfig.midPointLruConfig),
                    config.indexConfig,
                    1024,
                )
            MetaPageManager(pool).initialize()
            val storage = spyk(StorageManager(FreeSpaceManager(pool), pool, config.indexConfig))
            val root = AtomicLong(INVALID_PAGE_ID)
            val tree = TypedBTree(
                BTree("test", "test table", storage, config.indexConfig, INVALID_PAGE_ID) { root.set(it) },
                MultiColumnKeySerializer(IndexKeySchema(listOf(IndexColumn("v", ColumnType.INT, descending = false)))),
                RowDataSerializerHelper(serializer<PaddedRef>()),
            )
            return Fixture(tree, storage, root, disk)
        }

        fun Fixture.insertKey(key: Int) = tree.insert(listOf(key), PaddedRef(key))

        fun Fixture.allKeys(): List<Int> = tree.scan(null, ScanDirection.FORWARD, false).map {
            it.first.single() as Int
        }

        /** How many ascending keys the root leaf holds before the next insert splits it. */
        val keysBeforeRootSplit: Int by lazy {
            val fx = newTree()
            fx.insertKey(0)
            val leafRoot = fx.rootPageId
            var count = 1
            while (true) {
                fx.insertKey(count * 10)
                if (fx.rootPageId != leafRoot) break
                count++
            }
            fx.close()
            count
        }

        /** A tree whose root is a full leaf holding 0, 10, ..., `(keysBeforeRootSplit - 1) * 10`. */
        fun fullRootLeaf(): Fixture = newTree().also { fx ->
            (0 until keysBeforeRootSplit).forEach { fx.insertKey(it * 10) }
        }

        /** The key whose insert splits [fullRootLeaf]'s root. */
        val splittingKey: Int by lazy { keysBeforeRootSplit * 10 }

        /** The largest key in [fullRootLeaf]: a split always moves it to the new right half. */
        val movedKey: Int by lazy { (keysBeforeRootSplit - 1) * 10 }

        /**
         * Runs [work] on a thread named `racer` that is parked the first time it fetches [oldRoot] in [mode] - after it
         * has read `rootPageId`, before it has the latch. Meanwhile the root is split on this thread; then the racer is
         * let go. Returns what [work] returned (or rethrows what it threw).
         */
        fun <T> Fixture.raceRootSplit(oldRoot: Long, mode: LockMode, work: () -> T): T {
            val arrived = CountDownLatch(1)
            val release = CountDownLatch(1)
            val armed = AtomicBoolean(true)
            every { storage.fetchPage(oldRoot, mode) } answers {
                if (Thread.currentThread().name == "racer" && armed.compareAndSet(true, false)) {
                    arrived.countDown()
                    release.await(waitSeconds, TimeUnit.SECONDS)
                }
                callOriginal()
            }
            val result = AtomicReference<Result<T>>()
            val racer = thread(isDaemon = true, name = "racer") { result.set(runCatching(work)) }

            withClue("the racer never reached the old root") {
                arrived.await(waitSeconds, TimeUnit.SECONDS) shouldBe true
            }
            insertKey(splittingKey)
            withClue("inserting $splittingKey should have split the root") { rootPageId shouldNotBe oldRoot }
            release.countDown()

            racer.join(waitSeconds * 2 * 1000)
            withClue("the racer is still running after the old root was released") { racer.isAlive shouldBe false }
            return result.get().getOrThrow()
        }

        given("a root leaf that is about to split") {
            `when`("a point lookup has read the old root id when the split lands") {
                then("it still finds a key that moved to the new right half") {
                    val fx = fullRootLeaf()
                    val oldRoot = fx.rootPageId

                    val found = fx.raceRootSplit(oldRoot, LockMode.READ) { fx.tree.search(listOf(movedKey)) }

                    found shouldBe PaddedRef(movedKey)
                    fx.close()
                }
            }

            `when`("a backward scan with no bound has read the old root id when the split lands") {
                then("it walks the whole tree, not just the old root's left half") {
                    val fx = fullRootLeaf()
                    val oldRoot = fx.rootPageId

                    val keys = fx.raceRootSplit(oldRoot, LockMode.READ) {
                        fx.tree.scan(null, ScanDirection.BACKWARD, false).map { it.first.single() as Int }
                    }

                    keys shouldBe (0..keysBeforeRootSplit).map { it * 10 }.reversed()
                    fx.close()
                }
            }

            `when`("an insert has read the old root id when the split lands") {
                then("the key goes into the right half, where a lookup finds it") {
                    val fx = fullRootLeaf()
                    val oldRoot = fx.rootPageId
                    val racerKey = movedKey + 5

                    fx.raceRootSplit(oldRoot, LockMode.WRITE) { fx.insertKey(racerKey) }

                    fx.tree.search(listOf(racerKey)) shouldBe PaddedRef(racerKey)
                    fx.allKeys() shouldBe ((0..keysBeforeRootSplit).map { it * 10 } + racerKey).sorted()
                    fx.close()
                }
            }
        }

        given("an empty tree") {
            `when`("two threads make the first insert at the same time") {
                then("there is one root and it has both keys") {
                    val fx = newTree()
                    // Lets both first inserts make their root page before either sets it as the root. With the fix,
                    // the second one never gets here while the first is making the root, so this just times out.
                    val bothMakingRoot = CountDownLatch(2)
                    every { fx.storage.newPage(PageType.LEAF_NODE, any()) } answers {
                        bothMakingRoot.countDown()
                        bothMakingRoot.await(1, TimeUnit.SECONDS)
                        callOriginal()
                    }
                    val failures = AtomicReference<Throwable?>(null)
                    val inserters = listOf(1, 2).map { key ->
                        thread(isDaemon = true, name = "first-insert-$key") {
                            runCatching { fx.insertKey(key) }.onFailure { failures.compareAndSet(null, it) }
                        }
                    }
                    inserters.forEach { it.join(waitSeconds * 1000) }

                    withClue("an inserter is still running") { inserters.any { it.isAlive } shouldBe false }
                    withClue("an insert threw") { failures.get() shouldBe null }
                    fx.allKeys() shouldBe listOf(1, 2)
                    fx.close()
                }
            }
        }
    })
