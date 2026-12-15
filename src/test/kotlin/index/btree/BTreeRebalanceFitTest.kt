package index.btree

import config.SimpleConfig
import config.StorageConfig
import helper.CONCURRENCY
import helper.serializer.RowDataSerializerHelper
import index.serializer.MultiColumnKeySerializer
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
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
import java.io.File
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.uuid.Uuid

/**
 * #89: rebalancing after a delete decides *whether* to merge by key count, but two leaves of big values may not fit
 * in one page however few keys they have - the merge used to throw PAGE_FULL halfway. And when anything inside an
 * update or delete threw, the locks it held were never released, so the next thread to touch those pages waited
 * forever.
 */
@Tags(CONCURRENCY)
class BTreeRebalanceFitTest :
    BehaviorSpec({
        timeout = 2 * 60 * 1000L

        val files = mutableListOf<File>()
        afterSpec { files.forEach { it.delete() } }

        /** A fresh tree; [wrap] lets a test swap in a [StorageManager] spy. */
        fun newTree(wrap: (StorageManager) -> StorageManager = { it }): TypedBTree<PaddedRef> {
            val config =
                SimpleConfig(StorageConfig(dbPath = "test-btree-rebalance-fit-${Uuid.random()}.db", poolSize = 256))
            files += File(config.storageConfig.dbPath)
            val disk = DiskManager(config.storageConfig, config.indexConfig)
            val pool =
                BufferPoolManager(
                    disk,
                    FrameNodePolicy(config.storageConfig.midPointLruConfig),
                    config.indexConfig,
                    256,
                )
            MetaPageManager(pool).initialize()
            val storage = wrap(StorageManager(FreeSpaceManager(pool), pool, config.indexConfig))
            return TypedBTree(
                BTree("test", "test table", storage, config.indexConfig, INVALID_PAGE_ID),
                MultiColumnKeySerializer(IndexKeySchema(listOf(IndexColumn("v", ColumnType.INT, false)))),
                RowDataSerializerHelper(serializer<PaddedRef>()),
            )
        }

        fun TypedBTree<PaddedRef>.walk(direction: ScanDirection): List<Int> =
            scan(null, direction, false).map { it.first.single() as Int }

        /** Both walks return exactly [expected], in order: the merge (or the choice not to) kept the tree whole. */
        fun TypedBTree<PaddedRef>.shouldHoldExactly(expected: List<Int>) {
            withClue("forward walk") { walk(ScanDirection.FORWARD) shouldBe expected }
            withClue("backward walk") { walk(ScanDirection.BACKWARD) shouldBe expected.reversed() }
        }

        /** Whether a full scan on another thread gets through within a few seconds - i.e. no latch was left behind. */
        fun TypedBTree<PaddedRef>.scanFromAnotherThreadFinishes(): Boolean {
            var done = false
            val scanner = thread(isDaemon = true) {
                scan(null, ScanDirection.FORWARD, false)
                done = true
            }
            scanner.join(3000)
            return done
        }

        given("leaves whose few keys carry big values") {
            `when`("keys are moved one by one onto longer values, so leaves keep underflowing and merging") {
                then("no merge overflows a page, and every key ends up where it belongs") {
                    val tree = newTree()
                    (0 until 2000 step 2).forEach { tree.insert(listOf(it), PaddedRef(it)) }
                    for (v in 0 until 2000 step 2) {
                        tree.update(
                            listOf(v),
                            listOf(v + 1),
                            PaddedRef(v + 1, "x".repeat(150)),
                        )
                    }
                    tree.shouldHoldExactly((1 until 2000 step 2).toList())
                }
            }

            `when`("most small entries are deleted between big ones") {
                then("the leaves left with only big values are not merged into one page") {
                    val tree = newTree()
                    (0 until 3000).forEach {
                        tree.insert(
                            listOf(it),
                            PaddedRef(
                                it,
                                if (it % 3 ==
                                    0
                                ) {
                                    "y".repeat(100)
                                } else {
                                    ""
                                },
                            ),
                        )
                    }
                    (0 until 3000).filter { it % 3 != 0 }.forEach { tree.delete(listOf(it)) }
                    tree.shouldHoldExactly((0 until 3000 step 3).toList())
                }
            }

            `when`("values of random sizes are deleted in random order") {
                then("the tree stays whole") {
                    val tree = newTree()
                    val random = Random(89)
                    (0 until 4000).forEach {
                        tree.insert(listOf(it), PaddedRef(it, "z".repeat(random.nextInt(0, 120))))
                    }
                    val deleted = (0 until 4000).shuffled(random).take(3800).toSet()
                    deleted.forEach { tree.delete(listOf(it)) }
                    tree.shouldHoldExactly((0 until 4000).filterNot { it in deleted })
                }
            }
        }

        given("a rebalance that throws halfway") {
            // Siblings are only ever fetched while rebalancing, so failing that fetch fails a delete/update right in the
            // middle of handleUnderflow, holding the leaf and its parent.
            fun failingTree() = newTree(wrap = { storage ->
                spyk(storage).also { every { it.tryFetchPage(any(), any()) } throws IllegalStateException("injected") }
            })

            `when`("it happens inside a delete") {
                then("the delete fails, but leaves no latch behind") {
                    val tree = failingTree()
                    (0 until 200).forEach { tree.insert(listOf(it), PaddedRef(it)) }
                    // Keeps deleting from the first leaf until it drops below half full and has to rebalance.
                    shouldThrowAny { (0 until 20).forEach { tree.delete(listOf(it)) } }
                    withClue("a scan on another thread got stuck on a latch the delete never released") {
                        tree.scanFromAnotherThreadFinishes() shouldBe true
                    }
                }
            }

            `when`("it happens inside an update that moves a key to another leaf") {
                then("the update fails, but leaves no latch behind") {
                    val tree = failingTree()
                    (0 until 200).forEach { tree.insert(listOf(it), PaddedRef(it)) }
                    // Moves keys out of the first leaf until it drops below half full and has to rebalance.
                    shouldThrowAny {
                        (0 until 20).forEach { tree.update(listOf(it), listOf(100_000 + it), PaddedRef(it)) }
                    }
                    withClue("a scan on another thread got stuck on a latch the update never released") {
                        tree.scanFromAnotherThreadFinishes() shouldBe true
                    }
                }
            }
        }
    })
