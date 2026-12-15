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
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.serialization.Serializable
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

@Serializable
data class PaddedRef(val id: Int, val pad: String = "")

/**
 * #84: a writer (insert/delete/update) and [Cursor] scans on the same tree used to deadlock. A writer holding a
 * leaf waited for its sibling while a cursor holding that sibling waited for the writer's leaf - cursors walk
 * left-to-right or right-to-left, split took its right neighbour and underflow both siblings, so every pairing but
 * insert/update + forward scan could close the cycle.
 *
 * One writer thread and three scanner threads per attempt. Read latches have no owner, so the JVM's deadlock
 * detection can't see this; an attempt counts as stuck when nothing (no write, no finished scan) happens for
 * [stallMillis]. Stuck threads stay blocked forever, so each attempt gets its own file and pool, and all threads
 * are daemons.
 *
 * Beyond not getting stuck, every scan has to come back strictly ordered (no entry twice, no going backwards), and
 * once the writer is done both walks have to see exactly the expected keys.
 */
@Tags(CONCURRENCY)
class BTreeConcurrentScanTest :
    BehaviorSpec({
        timeout = 3 * 60 * 1000L

        val files = mutableListOf<File>()
        afterSpec { files.forEach { it.delete() } }

        val attempts = 5
        val stallMillis = 3000L
        val n = 2000

        fun newTree(): Pair<TypedBTree<PaddedRef>, DiskManager> {
            val config =
                SimpleConfig(StorageConfig(dbPath = "test-btree-concurrent-scan-${Uuid.random()}.db", poolSize = 256))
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
            val tree = TypedBTree(
                BTree("test", "test table", storage, config.indexConfig, INVALID_PAGE_ID),
                MultiColumnKeySerializer(IndexKeySchema(listOf(IndexColumn("v", ColumnType.INT, descending = false)))),
                RowDataSerializerHelper(serializer<PaddedRef>()),
            )
            return tree to disk
        }

        /** What the writer thread does, given a tree already holding [Writer.preload]; [Writer.expected] is what's left. */
        data class Writer(
            val name: String,
            val preload: List<Int>,
            val ops: List<Int>,
            val expected: List<Int>,
            val op: TypedBTree<PaddedRef>.(Int) -> Unit,
        )

        val writers = listOf(
            // Every odd key lands between two existing ones, so nearly every split has a right neighbour.
            Writer("insert", (0 until n step 2).toList(), (1 until n step 2).toList(), (0 until n).toList()) { v ->
                insert(listOf(v), PaddedRef(v))
            },
            // Removing every other key underflows leaves all along the tree: redistributes and merges with both siblings.
            Writer("delete", (0 until n).toList(), (1 until n step 2).toList(), (0 until n step 2).toList()) { v ->
                delete(listOf(v))
            },
            // Same key, much longer value: replaced in place, which splits the leaf (by bytes) once it no longer fits.
            Writer(
                "update",
                (0 until n step 2).toList(),
                (0 until n step 2).toList(),
                (0 until n step 2).toList(),
            ) { v ->
                update(listOf(v), listOf(v), PaddedRef(v, "x".repeat(150)))
            },
            // #94: the key changes, so the entry is deleted from its leaf and inserted again. The delete half used to
            // wait for an ancestor while holding the leaf - against the scanners coming down through that ancestor.
            Writer(
                "key-moving update",
                (0 until n step 2).toList(),
                (0 until n step 2).toList(),
                (1 until n step 2).toList(),
            ) { v ->
                update(listOf(v), listOf(v + 1), PaddedRef(v + 1, "x".repeat(150)))
            },
        )

        /**
         * One attempt: preload, then [writer] against three [direction] scanners. Returns null if it finished, or a
         * description of where everybody was stuck.
         */
        fun attempt(writer: Writer, direction: ScanDirection, orderViolations: MutableList<String>): String? {
            val (tree, disk) = newTree()
            writer.preload.forEach { v -> tree.insert(listOf(v), PaddedRef(v)) }

            val progress = AtomicLong()
            val stop = AtomicBoolean(false)
            val failures = Collections.synchronizedList(mutableListOf<Throwable>())
            val writerThread = thread(isDaemon = true, name = "writer") {
                try {
                    writer.ops.forEach { v ->
                        tree.(writer.op)(v)
                        progress.incrementAndGet()
                    }
                } catch (t: Throwable) {
                    failures += t
                }
            }
            val scanners = (1..3).map { i ->
                thread(isDaemon = true, name = "scanner-$i") {
                    try {
                        while (!stop.get()) {
                            val keys = tree.scan(null, direction, boundGiven = false).map { it.first.single() as Int }
                            val inOrder = if (direction == ScanDirection.FORWARD) keys else keys.reversed()
                            val bad = inOrder.zipWithNext().firstOrNull { (a, b) -> a >= b }
                            if (bad != null) orderViolations += "$direction scan went ${bad.first} -> ${bad.second}"
                            progress.incrementAndGet()
                        }
                    } catch (t: Throwable) {
                        failures += t
                    }
                }
            }

            val all = listOf(writerThread) + scanners
            var lastProgress = -1L
            var lastChange = System.currentTimeMillis()
            while (writerThread.isAlive) {
                Thread.sleep(50)
                val now = progress.get()
                if (now != lastProgress) {
                    lastProgress = now
                    lastChange = System.currentTimeMillis()
                } else if (System.currentTimeMillis() - lastChange > stallMillis) {
                    return all.joinToString("\n") { t ->
                        val frames = t.stackTrace.filter {
                            it.className.startsWith("index.") ||
                                it.className.startsWith("storageEngine.")
                        }
                        "${t.name} ${t.state} " +
                            frames.take(5).joinToString(" <- ") {
                                "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
                            }
                    }
                }
            }
            stop.set(true)
            scanners.forEach { it.join(stallMillis) }
            scanners.firstOrNull {
                it.isAlive
            }?.let { return "${it.name} never finished its last scan after the writer was done" }

            withClue("exceptions thrown by the writer or a scanner") { failures.map { it.toString() }.shouldBeEmpty() }
            withClue("forward walk after the writer finished") {
                tree.scan(null, ScanDirection.FORWARD, false).map { it.first.single() as Int } shouldBe writer.expected
            }
            withClue("backward walk after the writer finished") {
                tree.scan(null, ScanDirection.BACKWARD, false).map { it.first.single() as Int } shouldBe
                    writer.expected.reversed()
            }
            disk.close()
            return null
        }

        for (writer in writers) {
            for (direction in ScanDirection.entries) {
                given("a writer doing ${writer.name}s while three threads scan the whole tree $direction") {
                    `when`("they run at the same time ($attempts attempts, each on a fresh tree)") {
                        then(
                            "${writer.name} vs $direction scans: nobody gets stuck, and every scan comes back in order",
                        ) {
                            val orderViolations = Collections.synchronizedList(mutableListOf<String>())
                            for (i in 1..attempts) {
                                withClue("attempt $i got stuck - nothing happened for ${stallMillis}ms. Threads:") {
                                    attempt(writer, direction, orderViolations).shouldBeNull()
                                }
                            }
                            withClue("scans that came back out of order") { orderViolations.take(5).shouldBeEmpty() }
                        }
                    }
                }
            }
        }
    })
