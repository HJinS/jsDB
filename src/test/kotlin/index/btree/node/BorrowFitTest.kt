package index.btree.node

import config.IndexConfig
import exception.StorageEngineException
import helper.shouldThrowCode
import index.serializer.PageIDSerializer
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import storageEngine.page.SlottedPage
import util.ErrorCode
import util.PageType
import java.nio.ByteBuffer

/**
 * #96: [Node.canBorrowFrom] decides whether a redistribute fits *before* [Node.redistribute] moves anything - like
 * [Node.fitsInOnePageWith] does for merge (see [MergeFitTest]). Underflow goes by key count, but the record this node
 * takes in, or the parent's new separator, can be too big for the room left. Each boundary is checked against a real
 * redistribute.
 *
 * Same tiny 256-byte page as [MergeFitTest]: a header of 56 leaves 200 bytes, every key/value is under 128 bytes so
 * each length prefix is one varint byte, and one record costs `1 + key + 1 + value + SLOT_SIZE` = `key + value + 6`.
 * An internal record's value is an 8-byte page id: `key + 14`.
 */
class BorrowFitTest :
    BehaviorSpec({
        val indexConfig = IndexConfig(pageSize = 256, maxKeys = 64)
        val pageIds = PageIDSerializer()
        val leftId = 1L
        val rightId = 2L

        fun page(id: Long, type: PageType): SlottedPage =
            SlottedPage(indexConfig, id, ByteBuffer.allocate(indexConfig.pageSize)).apply {
                initData()
                this.type = type
            }

        /** [size] bytes, all [fill] - keys made of different fills sort apart. */
        fun bytes(size: Int, fill: Int) = ByteArray(size) { fill.toByte() }

        /** A parent whose only separator [separator] sits between [leftId] (its leftmost child) and [rightId]. */
        fun parent(separator: ByteArray): InternalNode {
            val page = page(10L, PageType.INTERNAL_NODE)
            page.leftMostChildPageId = leftId
            page.insertData(0, separator, pageIds.serialize(rightId))
            return Node.from(indexConfig, page) as InternalNode
        }

        /** A leaf holding [records] (key to value size), in the order given - give them sorted. */
        fun leaf(id: Long, vararg records: Pair<ByteArray, Int>): LeafNode {
            val page = page(id, PageType.LEAF_NODE)
            records.forEachIndexed { i, (key, valueSize) -> page.insertData(i, key, bytes(valueSize, 0)) }
            return Node.from(indexConfig, page) as LeafNode
        }

        /** An internal node holding [keys], with made-up child page ids from [firstChild] on. */
        fun internal(id: Long, firstChild: Long, vararg keys: ByteArray): InternalNode {
            val page = page(id, PageType.INTERNAL_NODE)
            page.leftMostChildPageId = firstChild
            keys.forEachIndexed { i, key -> page.insertData(i, key, pageIds.serialize(firstChild + 1 + i)) }
            return Node.from(indexConfig, page) as InternalNode
        }

        given("a leaf borrowing from its right sibling") {
            // It takes in the sibling's first record. Its own record (1-byte key, value a) costs a + 7 and the borrowed
            // one (1-byte key, value b) b + 7, so a + b = 186 fills the 200 bytes exactly. The parent's separator
            // becomes the sibling's second key - also 1 byte, so the parent has room either way.
            fun nodes(a: Int, b: Int) = Triple(
                leaf(leftId, bytes(1, 1) to a),
                leaf(rightId, bytes(1, 3) to b, bytes(1, 4) to 0),
                parent(bytes(1, 3)),
            )

            `when`("the borrowed record fills it exactly") {
                then("it fits, and redistributing really does not overflow") {
                    val (left, right, parent) = nodes(93, 93)

                    left.canBorrowFrom(right, parent, 0) shouldBe true
                    left.redistribute(right, parent, 0)
                    left.page.recordCount shouldBe 2
                    left.page.freeSpace shouldBe 0
                }
            }

            `when`("the borrowed record is one byte too big") {
                then("it doesn't fit - and redistributing anyway really would throw PAGE_FULL") {
                    val (left, right, parent) = nodes(93, 94)

                    left.canBorrowFrom(right, parent, 0) shouldBe false
                    shouldThrowCode<StorageEngineException>(ErrorCode.PAGE_FULL) { left.redistribute(right, parent, 0) }
                }
            }

            `when`("it only has room once the hole a delete left behind is counted") {
                then("it fits - the insert compacts the page first, so redistributing really does not overflow") {
                    // A deleted 50-byte record leaves a 53-byte hole: the gap in the middle (freeSpace) is too small,
                    // but compacted the page has exactly the 100 bytes the borrowed record needs.
                    val left = leaf(leftId, bytes(1, 1) to 93, bytes(1, 2) to 50)
                    left.page.deleteData(1)
                    val right = leaf(rightId, bytes(1, 3) to 93, bytes(1, 4) to 0)
                    val parent = parent(bytes(1, 3))

                    (left.page.freeSpace < 93 + 7) shouldBe true
                    left.canBorrowFrom(right, parent, 0) shouldBe true
                    left.redistribute(right, parent, 0)
                    left.page.recordCount shouldBe 2
                    left.page.freeSpace shouldBe 0
                }
            }
        }

        given("a leaf borrowing from its left sibling") {
            // Mirror image: the right leaf takes in the left one's last record, and is asked with keyIdx 1.
            fun nodes(a: Int, b: Int) = Triple(
                leaf(leftId, bytes(1, 1) to 0, bytes(1, 2) to b),
                leaf(rightId, bytes(1, 5) to a),
                parent(bytes(1, 5)),
            )

            `when`("the borrowed record fills it exactly") {
                then("it fits, and redistributing really does not overflow") {
                    val (left, right, parent) = nodes(93, 93)

                    right.canBorrowFrom(left, parent, 1) shouldBe true
                    right.redistribute(left, parent, 1)
                    right.page.recordCount shouldBe 2
                    right.page.freeSpace shouldBe 0
                }
            }

            `when`("the borrowed record is one byte too big") {
                then("it doesn't fit - and redistributing anyway really would throw PAGE_FULL") {
                    val (left, right, parent) = nodes(93, 94)

                    right.canBorrowFrom(left, parent, 1) shouldBe false
                    shouldThrowCode<StorageEngineException>(ErrorCode.PAGE_FULL) { right.redistribute(left, parent, 1) }
                }
            }
        }

        given("a leaf borrowing from its right sibling, whose next key is long") {
            // The borrowed record is tiny, but the parent's separator becomes the sibling's *second* key, t bytes.
            // The parent also holds a 72-byte filler separator (to a third child), so afterwards it has two records:
            // (t + 14) + (72 + 14) - t = 100 fills it exactly.
            fun nodes(t: Int): Triple<LeafNode, LeafNode, InternalNode> {
                val parent = parent(bytes(1, 3))
                parent.page.insertData(1, bytes(72, 9), pageIds.serialize(3L))
                return Triple(
                    leaf(leftId, bytes(1, 1) to 0),
                    leaf(rightId, bytes(1, 3) to 0, bytes(t, 4) to 0),
                    parent,
                )
            }

            `when`("the new separator fills the parent exactly") {
                then("it fits, and redistributing really does not overflow the parent") {
                    val (left, right, parent) = nodes(100)

                    left.canBorrowFrom(right, parent, 0) shouldBe true
                    left.redistribute(right, parent, 0)
                    parent.keyView[0].size shouldBe 100
                    parent.keyView[1].size shouldBe 72
                }
            }

            `when`("the new separator is one byte too long for the parent") {
                then("it doesn't fit - and redistributing anyway really would throw PAGE_FULL") {
                    val (left, right, parent) = nodes(101)

                    left.canBorrowFrom(right, parent, 0) shouldBe false
                    shouldThrowCode<StorageEngineException>(ErrorCode.PAGE_FULL) { left.redistribute(right, parent, 0) }
                }
            }
        }

        given("an internal node borrowing from its right sibling") {
            // Internal nodes rotate: this node takes in the parent's separator (s bytes, paired with the sibling's
            // leftmost child), and the sibling's first key goes up. Its own 50-byte key costs 64, the separator
            // s + 14, so s = 122 fills the 200 bytes exactly. The key going up is 50 bytes - shorter, so the parent
            // has room either way.
            fun nodes(s: Int) = Triple(
                internal(leftId, 100L, bytes(50, 1)),
                internal(rightId, 200L, bytes(50, 3), bytes(50, 4)),
                parent(bytes(s, 2)),
            )

            `when`("the separator it pulls down fills it exactly") {
                then("it fits, and redistributing really does not overflow") {
                    val (left, right, parent) = nodes(122)

                    left.canBorrowFrom(right, parent, 0) shouldBe true
                    left.redistribute(right, parent, 0)
                    left.page.recordCount shouldBe 2
                    left.page.freeSpace shouldBe 0
                }
            }

            `when`("the separator is one byte too long") {
                then("it doesn't fit - and redistributing anyway really would throw PAGE_FULL") {
                    val (left, right, parent) = nodes(123)

                    left.canBorrowFrom(right, parent, 0) shouldBe false
                    shouldThrowCode<StorageEngineException>(ErrorCode.PAGE_FULL) { left.redistribute(right, parent, 0) }
                }
            }
        }

        given("an internal node borrowing from its left sibling") {
            // Mirror image: the right node takes in the separator at slot 0, paired with its own old leftmost child.
            fun nodes(s: Int) = Triple(
                internal(leftId, 100L, bytes(50, 1), bytes(50, 2)),
                internal(rightId, 200L, bytes(50, 4)),
                parent(bytes(s, 3)),
            )

            `when`("the separator it pulls down fills it exactly") {
                then("it fits, and redistributing really does not overflow") {
                    val (left, right, parent) = nodes(122)

                    right.canBorrowFrom(left, parent, 1) shouldBe true
                    right.redistribute(left, parent, 1)
                    right.page.recordCount shouldBe 2
                    right.page.freeSpace shouldBe 0
                }
            }

            `when`("the separator is one byte too long") {
                then("it doesn't fit - and redistributing anyway really would throw PAGE_FULL") {
                    val (left, right, parent) = nodes(123)

                    right.canBorrowFrom(left, parent, 1) shouldBe false
                    shouldThrowCode<StorageEngineException>(ErrorCode.PAGE_FULL) { right.redistribute(left, parent, 1) }
                }
            }
        }
    })
