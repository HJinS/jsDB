package index.btree

import config.SimpleConfig
import config.StorageConfig
import helper.CONCURRENCY
import helper.serializer.RowDataSerializerHelper
import index.btree.node.InternalNode
import index.btree.node.LeafNode
import index.btree.node.Node
import index.serializer.MultiColumnKeySerializer
import io.kotest.assertions.withClue
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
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
import storageEngine.page.SlottedPage
import util.INVALID_PAGE_ID
import util.LockMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

/**
 * #88: what a writer does when a sibling it needs is held by someone else - deterministically, by holding that
 * sibling's latch on another thread (as a parked [Cursor] or a slow consumer would), instead of hoping two threads
 * collide like `BTreeConcurrentScanTest` does.
 *
 * Trees are built in ascending key order with keys 0, 10, 20, ..., so every leaf is half full and every key between
 * two existing ones lands in a known leaf.
 */
@Tags(CONCURRENCY)
class BTreeSiblingRetryTest :
    BehaviorSpec({
        timeout = 60 * 1000L

        val files = mutableListOf<File>()
        afterSpec { files.forEach { it.delete() } }

        /** How long another thread keeps a sibling latched - far longer than any spin-based retry could last. */
        val holdMillis = 500L

        class Fixture(
            val tree: TypedBTree<PaddedRef>,
            val storage: StorageManager,
            val config: SimpleConfig,
            private val root: AtomicLong,
            private val disk: DiskManager,
        ) {
            val rootPageId: Long get() = root.get()
            fun close() = disk.close()
        }

        fun newTree(): Fixture {
            val config =
                SimpleConfig(StorageConfig(dbPath = "test-btree-sibling-retry-${Uuid.random()}.db", poolSize = 1024))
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
            val storage = StorageManager(FreeSpaceManager(pool), pool, config.indexConfig)
            val root = AtomicLong(INVALID_PAGE_ID)
            val tree = TypedBTree(
                BTree("test", "test table", storage, config.indexConfig, INVALID_PAGE_ID) { root.set(it) },
                MultiColumnKeySerializer(IndexKeySchema(listOf(IndexColumn("v", ColumnType.INT, descending = false)))),
                RowDataSerializerHelper(serializer<PaddedRef>()),
            )
            return Fixture(tree, storage, config, root, disk)
        }

        /** A node as the test sees it: its keys (as ints) and, for an internal node, its children. */
        data class NodeView(
            val pageId: Long,
            val isLeaf: Boolean,
            val keys: List<Int>,
            val children: List<Long>,
            val next: Long,
        )

        fun Fixture.view(pageId: Long): NodeView = storage.fetchPage(pageId, LockMode.READ).use { lock ->
            lock.asReadView { buffer ->
                val page = SlottedPage(config.indexConfig, pageId, buffer)
                val node = Node.from(config.indexConfig, page)
                val keys = (0 until page.recordCount).map {
                    tree.keySerializer.deserialize(page.getData(it).first).single() as Int
                }
                when (node) {
                    is InternalNode -> NodeView(
                        pageId,
                        false,
                        keys,
                        (0..node.keyCount).map {
                            node.childPageId(it)
                        },
                        INVALID_PAGE_ID,
                    )

                    is LeafNode -> NodeView(pageId, true, keys, emptyList(), node.next)

                    else -> error("unexpected node type at $pageId")
                }
            }
        }

        /** Every level of the tree, root first. */
        fun Fixture.levels(): List<List<NodeView>> {
            val levels = mutableListOf(listOf(view(rootPageId)))
            while (!levels.last().first().isLeaf) levels += levels.last().flatMap { it.children }.map { view(it) }
            return levels
        }

        /** The leaves, left to right, by following the right links from the leftmost one. */
        fun Fixture.leaves(): List<NodeView> = generateSequence(view(levels().last().first().pageId)) { leaf ->
            if (leaf.next == INVALID_PAGE_ID) null else view(leaf.next)
        }.toList()

        /**
         * Latches [pageId] READ on another thread (latches are per thread) until the returned function is called, the way
         * a [Cursor] parked on that page holds it.
         */
        fun Fixture.holdOnAnotherThread(pageId: Long): () -> Unit {
            val acquired = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holder = thread(isDaemon = true, name = "holder-$pageId") {
                storage.fetchPage(pageId, LockMode.READ).use {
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

        /**
         * Runs [work] on a writer thread while [pageIds] are held for [holdMillis], then releases them. Returns whatever the
         * writer threw (null if it finished), after making sure it finished at all.
         */
        fun Fixture.writeWhileHeld(pageIds: List<Long>, work: () -> Unit): Throwable? {
            val releases = pageIds.map { holdOnAnotherThread(it) }
            val failure = AtomicReference<Throwable?>(null)
            val writer = thread(isDaemon = true, name = "writer") {
                try {
                    work()
                } catch (t: Throwable) {
                    failure.set(t)
                }
            }
            Thread.sleep(holdMillis)
            releases.forEach { it() }
            writer.join(10_000)
            withClue("the writer is still running ${10_000}ms after the siblings were released") {
                writer.isAlive shouldBe
                    false
            }
            return failure.get()
        }

        fun Fixture.allKeys(): List<Int> = tree.scan(null, ScanDirection.FORWARD, false).map {
            it.first.single() as Int
        }

        given("a full leaf whose right neighbour is held by someone else for ${holdMillis}ms") {
            `when`("an insert has to split it") {
                then("the insert waits for the neighbour and succeeds, instead of giving up") {
                    val fx = newTree()
                    (0 until 200).forEach { fx.tree.insert(listOf(it * 10), PaddedRef(it * 10)) }
                    val (first, second) = fx.leaves()
                    // Keys between first's own keys: they all land in first, which splits once it's full.
                    val newKeys = (first.keys.first() until first.keys.last()).filter { it % 10 != 0 }.take(40)

                    val failure = fx.writeWhileHeld(listOf(second.pageId)) {
                        newKeys.forEach { fx.tree.insert(listOf(it), PaddedRef(it)) }
                    }

                    withClue("the insert threw") { failure.shouldBeNull() }
                    fx.allKeys() shouldBe ((0 until 200).map { it * 10 } + newKeys).sorted()
                    fx.close()
                }
            }

            `when`("an update grows a value until the leaf has to split") {
                then("the update waits for the neighbour and succeeds - and the entry is still there") {
                    val fx = newTree()
                    (0 until 200).forEach { fx.tree.insert(listOf(it * 10), PaddedRef(it * 10)) }
                    val (first, second) = fx.leaves()
                    val big = "x".repeat(150)

                    val failure = fx.writeWhileHeld(listOf(second.pageId)) {
                        first.keys.forEach { fx.tree.update(listOf(it), listOf(it), PaddedRef(it, big)) }
                    }

                    withClue("the update threw") { failure.shouldBeNull() }
                    fx.allKeys() shouldBe (0 until 200).map { it * 10 }
                    first.keys.forEach { k ->
                        withClue("key $k") { fx.tree.search(listOf(k)) shouldBe PaddedRef(k, big) }
                    }
                    fx.close()
                }
            }
        }

        given("an internal node left with a single child while its siblings were busy") {
            `when`("a later delete underflows that only child, with the siblings free again") {
                then(
                    "rebalancing goes on up and fixes the internal node, instead of stopping at a child with no siblings",
                ) {
                    val fx = newTree()
                    (0 until 4000).forEach { fx.tree.insert(listOf(it * 10), PaddedRef(it * 10)) }
                    val internals = fx.levels()[1]
                    withClue("setup: expected a 3-level tree with at least 3 internal nodes") {
                        (fx.levels().size == 3 && internals.size >= 3) shouldBe true
                    }
                    val (left, target, right) = internals
                    val targetKeys = target.children.flatMap { fx.view(it).keys }

                    // With target's siblings held, its leaves merge among themselves until one is left, and every time
                    // target underflows, rebalancing it has to give up.
                    val failure = fx.writeWhileHeld(listOf(left.pageId, right.pageId)) {
                        targetKeys.dropLast(10).forEach { fx.tree.delete(listOf(it)) }
                    }
                    withClue("a delete threw") { failure.shouldBeNull() }
                    withClue("setup: target should be down to one child by now") {
                        fx.view(target.pageId).children.size shouldBe 1
                    }

                    // Nothing is held any more. This leaf has no sibling - not a busy one, none at all - so the parent is
                    // the one to rebalance.
                    fx.tree.delete(listOf(targetKeys.dropLast(9).last()))

                    val emptyInternals = fx.levels().drop(1).dropLast(1).flatten().filter { it.keys.isEmpty() }
                    withClue("non-root internal nodes left with a single child") {
                        emptyInternals.map { it.pageId } shouldBe emptyList()
                    }
                    fx.allKeys() shouldBe ((0 until 4000).map { it * 10 } - targetKeys.dropLast(9).toSet())
                    fx.close()
                }
            }
        }
    })
