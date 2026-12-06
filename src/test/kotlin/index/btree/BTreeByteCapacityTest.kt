package index.btree

import config.IndexConfig
import config.SimpleConfig
import config.StorageConfig
import helper.serializer.RowDataSerializerHelper
import index.serializer.MultiColumnKeySerializer
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.BehaviorSpec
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
import util.INVALID_PAGE_ID
import java.io.File
import kotlin.random.Random
import kotlin.uuid.Uuid

/** Where key-moving updates send a key: past every key the tree started with. */
private const val MOVED_OFFSET = 100_000

/**
 * #96: whether a node splits, or lends a record, is decided by key count (`maxKeys`), but what fits in a page is
 * bytes. With big values or big keys the two disagree, and the step that moves a record throws PAGE_FULL halfway:
 * - a redistribute took a record out of the sibling, then failed to put it in this node - the key was gone;
 * - a split put the promoted key into a parent that had room by count but not by bytes;
 * - the descent judged a parent safe by the leaf's record instead of by the key its child would push up, and let go of
 *   ancestors a split then had to change.
 *
 * Every case here runs single-threaded and only checks that nothing throws and every key is still there, in order.
 */
class BTreeByteCapacityTest :
    BehaviorSpec({
        timeout = 5 * 60 * 1000L

        val files = mutableListOf<File>()
        afterSpec { files.forEach { it.delete() } }

        val seeds = 1..20

        fun newTree(keyType: ColumnType, indexConfig: IndexConfig = IndexConfig()): TypedBTree<PaddedRef> {
            val config = SimpleConfig(
                StorageConfig(dbPath = "test-btree-byte-capacity-${Uuid.random()}.db", poolSize = 256),
                indexConfig,
            )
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
            val storage = StorageManager(FreeSpaceManager(pool), pool, config.indexConfig)
            return TypedBTree(
                BTree("test", "test table", storage, config.indexConfig, INVALID_PAGE_ID),
                MultiColumnKeySerializer(IndexKeySchema(listOf(IndexColumn("v", keyType, false)))),
                RowDataSerializerHelper(serializer<PaddedRef>()),
            )
        }

        fun TypedBTree<PaddedRef>.walk(direction: ScanDirection): List<Any?> =
            scan(null, direction, false).map { it.first.single() }

        /** Both walks return exactly [expected], in order: no record was lost or left behind halfway. */
        fun TypedBTree<PaddedRef>.shouldHoldExactly(expected: List<Any>) {
            withClue("forward walk") { walk(ScanDirection.FORWARD) shouldBe expected }
            withClue("backward walk") { walk(ScanDirection.BACKWARD) shouldBe expected.reversed() }
        }

        /** A 5-byte key, sorting right before [bigKey] of the same `i`. */
        fun smallKey(i: Int) = "%05d".format(i)

        /** A key of about 110 bytes: about 30 fit in a 4 KB internal node, though `maxKeys` is 64. */
        fun bigKey(i: Int) = smallKey(i) + "k".repeat(105)

        given("leaves of values from 0 to 200 bytes") {
            `when`("most of them are deleted in random order") {
                then("every redistribute fits or is skipped, and the rest are all still there") {
                    for (seed in seeds) {
                        withClue("seed $seed") {
                            val tree = newTree(ColumnType.INT)
                            val random = Random(seed)
                            (0 until 4000).forEach {
                                tree.insert(listOf(it), PaddedRef(it, "z".repeat(random.nextInt(0, 200))))
                            }
                            val deleted = (0 until 4000).shuffled(random).take(3800).toSet()
                            deleted.forEach { tree.delete(listOf(it)) }
                            tree.shouldHoldExactly((0 until 4000).filterNot { it in deleted })
                        }
                    }
                }
            }

            // An update that changes the key deletes it from its leaf and inserts it elsewhere: the delete half
            // rebalances just like a delete.
            `when`("most keys are moved past all the others, onto values of random sizes, in random order") {
                then("every key ends up where it belongs") {
                    for (seed in seeds) {
                        withClue("seed $seed") {
                            val tree = newTree(ColumnType.INT)
                            val random = Random(seed)
                            (0 until 4000).forEach {
                                tree.insert(listOf(it), PaddedRef(it, "z".repeat(random.nextInt(0, 200))))
                            }
                            val moved = (0 until 4000).shuffled(random).take(3800).toSet()
                            moved.forEach { v ->
                                val to = v + MOVED_OFFSET
                                tree.update(listOf(v), listOf(to), PaddedRef(to, "x".repeat(random.nextInt(0, 200))))
                            }
                            val stayed = (0 until 4000).filterNot { it in moved }
                            tree.shouldHoldExactly(stayed + moved.sorted().map { it + MOVED_OFFSET })
                        }
                    }
                }
            }
        }

        given("keys of about 110 bytes") {
            // In ascending order a split node is always its parent's last child, so the promoted entry goes into the
            // parent's right half once the parent splits too; in descending order it's always the first child - the
            // left half.
            `when`("4000 of them are inserted in ascending order") {
                then("internal nodes split by bytes before they overflow, and every key is there") {
                    val tree = newTree(ColumnType.STRING)
                    (0 until 4000).forEach { tree.insert(listOf(bigKey(it)), PaddedRef(it)) }
                    tree.shouldHoldExactly((0 until 4000).map(::bigKey))
                }
            }

            `when`("4000 of them are inserted in descending order") {
                then("internal nodes split by bytes before they overflow, and every key is there") {
                    val tree = newTree(ColumnType.STRING)
                    (0 until 4000).reversed().forEach { tree.insert(listOf(bigKey(it)), PaddedRef(it)) }
                    tree.shouldHoldExactly((0 until 4000).map(::bigKey))
                }
            }

            `when`("they are inserted in random order and most are deleted again") {
                then("splits and internal redistributes all fit, and the rest are all still there") {
                    for (seed in seeds.take(5)) {
                        withClue("seed $seed") {
                            val tree = newTree(ColumnType.STRING)
                            val random = Random(seed)
                            (0 until 4000).shuffled(random).forEach { tree.insert(listOf(bigKey(it)), PaddedRef(it)) }
                            val deleted = (0 until 4000).shuffled(random).take(3800).toSet()
                            deleted.forEach { tree.delete(listOf(bigKey(it))) }
                            tree.shouldHoldExactly((0 until 4000).filterNot { it in deleted }.map(::bigKey))
                        }
                    }
                }
            }
        }

        given("keys of 5 and of about 110 bytes, mixed") {
            // #96-c: the descent judged an internal node safe by the leaf's own (key, value), but what the node
            // has to take in is the downlink its child promotes. A 5-byte key passes a parent that a 110-byte
            // promoted key no longer fits in, so the ancestors above it were already let go when the split reached it.
            `when`("8000 of them are inserted in random order") {
                then("every split finds its parent still locked, and every key is there") {
                    for (seed in seeds) {
                        withClue("seed $seed") {
                            val tree = newTree(ColumnType.STRING)
                            val random = Random(seed)
                            val keys = (0 until 8000).map { if (random.nextBoolean()) bigKey(it) else smallKey(it) }
                            keys.shuffled(random).forEachIndexed { i, key -> tree.insert(listOf(key), PaddedRef(i)) }
                            tree.shouldHoldExactly(keys.sorted())
                        }
                    }
                }
            }

            // An update judges a parent by the child's promoted key too - and by a key to spare, as its delete half
            // can underflow - and a delete by a key to spare alone.
            `when`("most of them are moved past all the others, and then most of the rest are deleted") {
                then("every split and rebalance finds the nodes it changes still locked, and the rest are there") {
                    for (seed in seeds.take(5)) {
                        withClue("seed $seed") {
                            val tree = newTree(ColumnType.STRING)
                            val random = Random(seed)
                            val keys = (0 until 8000).map { if (random.nextBoolean()) bigKey(it) else smallKey(it) }
                            keys.shuffled(random).forEachIndexed { i, key -> tree.insert(listOf(key), PaddedRef(i)) }
                            // "m" sorts after every digit, so a moved key lands past all the others.
                            val moved = keys.shuffled(random).take(6000).toSet()
                            moved.forEachIndexed { i, key -> tree.update(listOf(key), listOf("m$key"), PaddedRef(i)) }
                            val deleted = keys.filterNot { it in moved }.shuffled(random).take(1500).toSet()
                            deleted.forEach { tree.delete(listOf(it)) }
                            val kept = keys.filterNot { it in moved || it in deleted } + moved.map { "m$it" }
                            tree.shouldHoldExactly(kept.sorted())
                        }
                    }
                }
            }
        }

        given("a tree of maxKeys 4, so most leaves hold only 2 or 3 records") {
            // #96-c: a delete, or an update, that reaches a leaf without a record to spare judges the parent by the
            // leaf's promotion key - but a leaf of 2 records is too small to split and has none. Reading it threw.
            `when`("most keys are deleted in random order") {
                then("every key left is still there") {
                    for (seed in seeds) {
                        withClue("seed $seed") {
                            val tree = newTree(ColumnType.INT, IndexConfig(maxKeys = 4))
                            val random = Random(seed)
                            (0 until 2000).shuffled(random).forEach { tree.insert(listOf(it), PaddedRef(it)) }
                            val deleted = (0 until 2000).shuffled(random).take(1900).toSet()
                            deleted.forEach { tree.delete(listOf(it)) }
                            tree.shouldHoldExactly((0 until 2000).filterNot { it in deleted })
                        }
                    }
                }
            }

            `when`("most keys are moved past all the others in random order") {
                then("every key ends up where it belongs") {
                    for (seed in seeds) {
                        withClue("seed $seed") {
                            val tree = newTree(ColumnType.INT, IndexConfig(maxKeys = 4))
                            val random = Random(seed)
                            (0 until 2000).shuffled(random).forEach { tree.insert(listOf(it), PaddedRef(it)) }
                            val moved = (0 until 2000).shuffled(random).take(1900).toSet()
                            moved.forEach { tree.update(listOf(it), listOf(it + MOVED_OFFSET), PaddedRef(it)) }
                            val stayed = (0 until 2000).filterNot { it in moved }
                            tree.shouldHoldExactly(stayed + moved.sorted().map { it + MOVED_OFFSET })
                        }
                    }
                }
            }
        }
    })
