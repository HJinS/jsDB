package index.btree

import config.SimpleConfig
import config.StorageConfig
import helper.CONCURRENCY
import helper.serializer.RowDataSerializerHelper
import index.serializer.MultiColumnKeySerializer
import io.kotest.assertions.withClue
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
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
import util.INVALID_PAGE_ID
import java.io.File
import java.util.Collections
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.uuid.Uuid

/**
 * #99: on its way back up after a delete (or a key-moving update), the tree used to do three things it never needed
 * to - and each of them made it wait for, or free, a page above the ones it held, against the top-down order every
 * other thread takes its latches in:
 *
 * 1. rewriting an ancestor's separator when a leaf lost its first key. A separator only has to be a boundary
 *    (`left < separator <= right`), not the right subtree's exact first key, so a stale one still routes correctly.
 * 2. re-fetching a parent it had already released on the way down. A parent is only released below a node with keys
 *    to spare, and such a node can't underflow from losing one - so a parent that's needed is always still held.
 * 3. freeing the root page when the root was left with a single child. Nothing protects the root from threads already
 *    waiting on it, so the tree's height now only ever grows.
 *
 * The first group passes before and after: it pins down that dropping (1) changes no answer. The other two fail until
 * (2) and (3) are fixed.
 */
@Tags(CONCURRENCY)
class BTreeRebalanceLockOrderTest :
    BehaviorSpec({
        timeout = 3 * 60 * 1000L

        val files = mutableListOf<File>()
        afterSpec { files.forEach { it.delete() } }

        /** Enough small entries for three levels: over 64 leaves, so the root itself has split once. */
        val threeLevels = 6000

        /** A tree, every root page id it has had so far (the last one is the current root), and its file. */
        data class Fixture(val tree: TypedBTree<PaddedRef>, val roots: List<Long>, val disk: DiskManager)

        fun newTree(): Fixture {
            val config =
                SimpleConfig(
                    StorageConfig(dbPath = "test-btree-rebalance-lock-order-${Uuid.random()}.db", poolSize = 256),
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
            val roots = Collections.synchronizedList(mutableListOf<Long>())
            val tree = TypedBTree(
                BTree("test", "test table", storage, config.indexConfig, INVALID_PAGE_ID) { roots += it },
                MultiColumnKeySerializer(IndexKeySchema(listOf(IndexColumn("v", ColumnType.INT, descending = false)))),
                RowDataSerializerHelper(serializer<PaddedRef>()),
            )
            return Fixture(tree, roots, disk)
        }

        fun TypedBTree<PaddedRef>.walk(direction: ScanDirection): List<Int> =
            scan(null, direction, false).map { it.first.single() as Int }

        fun TypedBTree<PaddedRef>.shouldHoldExactly(expected: List<Int>) {
            withClue("forward walk") { walk(ScanDirection.FORWARD) shouldBe expected }
            withClue("backward walk") { walk(ScanDirection.BACKWARD) shouldBe expected.reversed() }
        }

        /**
         * The first key a scan seeking [bound] in [direction] yields, or null if there's none: the first key >= [bound]
         * going forward, the last key < [bound] going backward ([database.Table] makes an inclusive upper bound of this
         * with `serializeUpper`).
         */
        fun TypedBTree<PaddedRef>.firstKeySeeking(bound: Int, direction: ScanDirection): Int? {
            val cursor = btree.search(keySerializer.serialize(listOf(bound)), direction, true)
            return cursor?.use { it.step()?.let { (key, _) -> keySerializer.deserialize(key).single() as Int } }
        }

        fun TypedBTree<PaddedRef>.firstKeyFrom(bound: Int): Int? = firstKeySeeking(bound, ScanDirection.FORWARD)

        given("a tree of one or two levels") {
            for (size in listOf(10, 200)) {
                `when`("all $size keys are deleted, and then inserted again") {
                    then("the root - a leaf left empty, or a node left with one empty child - stays, and works") {
                        val (tree, roots, _) = newTree()
                        (0 until size).forEach { tree.insert(listOf(it), PaddedRef(it)) }
                        val rootsBefore = roots.toList()

                        (0 until size).forEach { tree.delete(listOf(it)) }

                        withClue("root page ids the tree has had - a delete must not add one") {
                            roots.toList() shouldBe rootsBefore
                        }
                        tree.shouldHoldExactly(emptyList())
                        tree.search(listOf(0)).shouldBeNull()
                        tree.firstKeySeeking(size / 2, ScanDirection.FORWARD).shouldBeNull()
                        tree.firstKeySeeking(size / 2, ScanDirection.BACKWARD).shouldBeNull()

                        (0 until size).forEach { tree.insert(listOf(it), PaddedRef(it)) }
                        tree.shouldHoldExactly((0 until size).toList())
                    }
                }
            }
        }

        given("leaves that lose their first key") {
            `when`("every key in turn is deleted, looked for, and put back") {
                then("each answer is right even where an ancestor still has the deleted key as its separator") {
                    val (tree, _, _) = newTree()
                    (0 until threeLevels).forEach { tree.insert(listOf(it), PaddedRef(it)) }

                    for (k in 0 until threeLevels) {
                        val next = (k + 1).takeIf { it < threeLevels }
                        withClue("key $k") {
                            tree.delete(listOf(k))
                            withClue("the deleted key") { tree.search(listOf(k)).shouldBeNull() }
                            withClue("the key after it") { tree.search(listOf(k + 1))?.id shouldBe next }
                            withClue("a scan starting at the deleted key") { tree.firstKeyFrom(k) shouldBe next }
                            tree.insert(listOf(k), PaddedRef(k))
                            withClue("the key put back") { tree.search(listOf(k))?.id shouldBe k }
                        }
                    }
                    tree.shouldHoldExactly((0 until threeLevels).toList())
                }
            }

            `when`("a third of the keys are deleted for good, and new keys are inserted all around them") {
                then("every new key lands where both walks find it") {
                    val (tree, _, _) = newTree()
                    val random = Random(99)
                    val evens = (0 until 2 * threeLevels step 2).toList()
                    evens.forEach { tree.insert(listOf(it), PaddedRef(it)) }
                    val deleted = evens.shuffled(random).take(evens.size / 3).toSet()
                    deleted.forEach { tree.delete(listOf(it)) }

                    val odds = (1 until 2 * threeLevels step 2).toList()
                    odds.shuffled(random).forEach { tree.insert(listOf(it), PaddedRef(it)) }

                    tree.shouldHoldExactly((evens.filterNot { it in deleted } + odds).sorted())
                }
            }
        }

        given("a three-level tree") {
            `when`("all but a few keys are deleted") {
                then("the root page is still the same page, and the keys left are all there") {
                    val (tree, roots, _) = newTree()
                    (0 until threeLevels).forEach { tree.insert(listOf(it), PaddedRef(it)) }
                    withClue("the tree should have grown to three levels: first leaf, first root split, second") {
                        roots.size shouldBeGreaterThanOrEqual 3
                    }
                    val rootsBefore = roots.toList()

                    (0 until threeLevels).filter { it % 100 != 0 }.forEach { tree.delete(listOf(it)) }

                    withClue("root page ids the tree has had - a delete must not add one") {
                        roots.toList() shouldBe rootsBefore
                    }
                    tree.shouldHoldExactly((0 until threeLevels step 100).toList())
                }
            }

            `when`("only a few keys are left, and scans seek every bound around them") {
                then("each seek - through nodes that may have no keys left - starts at the right key, both ways") {
                    val (tree, _, _) = newTree()
                    (0 until threeLevels).forEach { tree.insert(listOf(it), PaddedRef(it)) }
                    (0 until threeLevels).filter { it % 100 != 0 }.forEach { tree.delete(listOf(it)) }
                    val kept = (0 until threeLevels step 100).toList()

                    val wrong = (-5..threeLevels + 5).flatMap { bound ->
                        val forward = tree.firstKeySeeking(bound, ScanDirection.FORWARD)
                        val backward = tree.firstKeySeeking(bound, ScanDirection.BACKWARD)
                        listOfNotNull(
                            "forward from $bound got $forward".takeIf { forward != kept.firstOrNull { it >= bound } },
                            "backward from $bound got $backward".takeIf { backward != kept.lastOrNull { it < bound } },
                        )
                    }
                    withClue("seeks that started at the wrong key") { wrong.take(5).shouldBeEmpty() }
                }
            }

            `when`("every key is deleted, and then keys are inserted again") {
                then("the emptied tree keeps its root page and works like any other") {
                    val (tree, roots, _) = newTree()
                    (0 until threeLevels).forEach { tree.insert(listOf(it), PaddedRef(it)) }
                    val rootsBefore = roots.toList()

                    (0 until threeLevels).forEach { tree.delete(listOf(it)) }

                    withClue("root page ids the tree has had - a delete must not add one") {
                        roots.toList() shouldBe rootsBefore
                    }
                    tree.shouldHoldExactly(emptyList())
                    tree.search(listOf(0)).shouldBeNull()

                    (0 until threeLevels step 3).forEach { tree.insert(listOf(it), PaddedRef(it)) }
                    tree.shouldHoldExactly((0 until threeLevels step 3).toList())
                }
            }
        }

        // Writers delete interleaved keys, so they keep landing on the same and neighbouring leaves: merges and
        // redistributes from different writers meet. The readers look keys up, and one of them also walks the tree.
        for (writerCount in listOf(1, 3)) {
            given(
                "$writerCount writer(s) deleting a three-level tree down to a few keys while three threads read it",
            ) {
                val attempts = 5
                val stallMillis = 3000L
                val kept = (0 until threeLevels step 100).toList()

                fun List<StackTraceElement>.brief(count: Int): String = take(count).joinToString(" <- ") {
                    "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
                }

                /** Where each of [threads] is right now, engine frames only. */
                fun whereAre(threads: List<Thread>): String = threads.joinToString("\n") { t ->
                    val frames = t.stackTrace.filter {
                        it.className.startsWith("index.") || it.className.startsWith("storageEngine.")
                    }
                    "${t.name} ${t.state} ${frames.brief(5)}"
                }

                /**
                 * Waits for [writers] to finish. Read latches have no owner, so the JVM can't see a deadlock here: returns
                 * true (stuck) once [progress] - a delete, or a batch of reads - hasn't moved for [stallMillis].
                 */
                fun stalls(writers: List<Thread>, progress: AtomicLong): Boolean {
                    var lastProgress = -1L
                    var lastChange = System.currentTimeMillis()
                    var stuck = false
                    while (writers.any { it.isAlive } && !stuck) {
                        Thread.sleep(50)
                        val now = progress.get()
                        if (now != lastProgress) {
                            lastProgress = now
                            lastChange = System.currentTimeMillis()
                        }
                        stuck = System.currentTimeMillis() - lastChange > stallMillis
                    }
                    return stuck
                }

                /** Looks random keys up: a kept key must always be found, and no key may come back as another. */
                fun TypedBTree<PaddedRef>.lookUpSome(wrongAnswers: MutableList<String>) = repeat(200) {
                    val k = ThreadLocalRandom.current().nextInt(threeLevels)
                    val found = search(listOf(k))
                    when {
                        found == null && k % 100 == 0 -> wrongAnswers += "search($k) missed a kept key"
                        found != null && found.id != k -> wrongAnswers += "search($k) got ${found.id}"
                    }
                }

                /** Walks the whole tree one way: every key in order, and every kept key there. */
                fun TypedBTree<PaddedRef>.walkOnce(wrongAnswers: MutableList<String>) {
                    val direction = if (ThreadLocalRandom.current().nextBoolean()) {
                        ScanDirection.FORWARD
                    } else {
                        ScanDirection.BACKWARD
                    }
                    val keys = walk(direction).let { if (direction == ScanDirection.FORWARD) it else it.reversed() }
                    keys.zipWithNext().firstOrNull { (a, b) -> a >= b }?.let { wrongAnswers += "$direction walk: $it" }
                    if (!keys.containsAll(kept)) wrongAnswers += "$direction walk missed a kept key"
                }

                /**
                 * One attempt on a fresh tree. Stuck threads stay blocked forever, hence daemons and a file per attempt.
                 * Returns null if it finished, or where everybody was when it got stuck.
                 */
                fun attempt(wrongAnswers: MutableList<String>): String? {
                    val (tree, _, disk) = newTree()
                    (0 until threeLevels).forEach { tree.insert(listOf(it), PaddedRef(it)) }

                    val progress = AtomicLong()
                    val stop = AtomicBoolean(false)
                    val failures = Collections.synchronizedList(mutableListOf<Throwable>())
                    fun worker(name: String, body: () -> Unit) = thread(isDaemon = true, name = name) {
                        runCatching(body).onFailure { failures += it }
                    }
                    val toDelete = (0 until threeLevels).filter { it % 100 != 0 }
                    val writers = (0 until writerCount).map { w ->
                        worker("writer-$w") {
                            toDelete.filterIndexed { i, _ -> i % writerCount == w }.forEach { v ->
                                tree.delete(listOf(v))
                                progress.incrementAndGet()
                            }
                        }
                    }
                    val readers = (1..3).map { i ->
                        worker("reader-$i") {
                            while (!stop.get()) {
                                tree.lookUpSome(wrongAnswers)
                                if (i == 3) tree.walkOnce(wrongAnswers)
                                progress.incrementAndGet()
                            }
                        }
                    }

                    val stuck = stalls(writers, progress)
                    stop.set(true)
                    if (!stuck) readers.forEach { it.join(stallMillis) }
                    if (stuck || readers.any { it.isAlive }) return whereAre(writers + readers)

                    // NOTE: a rare PAGE_IN_USE from the page a *merge* frees (not the root) is #95, not this issue.
                    withClue("exceptions thrown by the writer or a reader") {
                        failures
                            .map { t -> "$t @ " + t.stackTrace.filter { it.className.startsWith("index.") }.brief(3) }
                            .shouldBeEmpty()
                    }
                    tree.shouldHoldExactly(kept)
                    disk.close()
                    return null
                }

                `when`("they run at the same time ($attempts attempts, each on a fresh tree)") {
                    then("$writerCount writer(s): nobody gets stuck or throws, and every read gets the right answer") {
                        val wrongAnswers = Collections.synchronizedList(mutableListOf<String>())
                        for (i in 1..attempts) {
                            withClue("attempt $i got stuck - nothing happened for ${stallMillis}ms. Threads:") {
                                attempt(wrongAnswers).shouldBeNull()
                            }
                        }
                        withClue("lookups that got a wrong answer") { wrongAnswers.take(5).shouldBeEmpty() }
                    }
                }
            }
        }
    })
