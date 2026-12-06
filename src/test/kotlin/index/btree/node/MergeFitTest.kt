package index.btree.node

import config.IndexConfig
import exception.StorageEngineException
import helper.shouldThrowCode
import index.serializer.PageIDSerializer
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import storageEngine.page.SlottedPage
import storageEngine.page.SlottedPage.Companion.HEADER_SIZE
import storageEngine.page.SlottedPage.Companion.SLOT_SIZE
import util.ErrorCode
import util.PageType
import java.nio.ByteBuffer

/**
 * #89: [Node.fitsInOnePageWith] decides whether a merge fits *before* [Node.merge] starts moving records, so it has
 * to agree with what merge actually needs - byte for byte. Too generous and merge throws PAGE_FULL halfway; too strict
 * and merges that would fit are refused for nothing. Each boundary below is checked against a real merge.
 *
 * A tiny 256-byte page keeps the arithmetic readable. Every key/value here is under 128 bytes, so each length prefix is
 * a single varint byte and one record costs `1 + key + 1 + value + SLOT_SIZE` bytes.
 */
class MergeFitTest :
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

        fun leaf(id: Long, key: ByteArray, valueSize: Int): LeafNode {
            val page = page(id, PageType.LEAF_NODE)
            page.insertData(0, key, bytes(valueSize, 0))
            return Node.from(indexConfig, page) as LeafNode
        }

        fun internal(id: Long, key: ByteArray, leftMostChild: Long): InternalNode {
            val page = page(id, PageType.INTERNAL_NODE)
            page.leftMostChildPageId = leftMostChild
            page.insertData(0, key, pageIds.serialize(leftMostChild + 1))
            return Node.from(indexConfig, page) as InternalNode
        }

        given("a page with some records deleted") {
            val page = page(1L, PageType.LEAF_NODE)
            val sizes = listOf(10, 40, 25, 60, 5)
            sizes.forEachIndexed { i, size -> page.insertData(i, bytes(1, i), bytes(size, 0)) }
            page.deleteData(3)
            page.deleteData(1)
            // The live records: values of 10, 25 and 5 bytes, each with a 1-byte key and two 1-byte length prefixes.
            val live = listOf(10, 25, 5).sumOf { 1 + 1 + 1 + it }

            `when`("recordBytes is read") {
                then("it counts only the live records, not the holes the deletes left") {
                    page.recordBytes shouldBe live
                }
            }

            `when`("freeSpaceAfterCompaction is read") {
                then("it counts the holes as free too - more than freeSpace, which only sees the gap in the middle") {
                    val expected = indexConfig.pageSize - HEADER_SIZE - SLOT_SIZE * 3 - live
                    page.freeSpaceAfterCompaction shouldBe expected
                    (page.freeSpace < expected) shouldBe true
                }
            }

            `when`("the page is compacted") {
                then("recordBytes is exactly the data area the records take up afterwards") {
                    val promised = page.freeSpaceAfterCompaction
                    page.compaction()
                    page.recordBytes shouldBe live
                    page.freeSpace shouldBe indexConfig.pageSize - HEADER_SIZE - SLOT_SIZE * page.recordCount - live
                    page.freeSpace shouldBe promised
                }
            }
        }

        given("two leaves, one record each") {
            // Header + two records: 56 + (1 + 1 + 1 + a + 4) + (1 + 1 + 1 + b + 4) = 70 + a + b.
            // A leaf merge pulls nothing down, so a + b = 186 fills the 256-byte page exactly.
            `when`("their records add up to exactly one page") {
                then("they fit, and merging them really does not overflow") {
                    val left = leaf(leftId, bytes(1, 1), 93)
                    val right = leaf(rightId, bytes(1, 3), 93)
                    val parent = parent(bytes(1, 2))

                    left.fitsInOnePageWith(right, parent, 0) shouldBe true
                    left.merge(right, parent, 0)
                    left.page.recordCount shouldBe 2
                    left.page.freeSpace shouldBe 0
                }
            }

            `when`("they are one byte over") {
                then("they don't fit - and merging anyway really would throw PAGE_FULL") {
                    val left = leaf(leftId, bytes(1, 1), 93)
                    val right = leaf(rightId, bytes(1, 3), 94)
                    val parent = parent(bytes(1, 2))

                    left.fitsInOnePageWith(right, parent, 0) shouldBe false
                    shouldThrowCode<StorageEngineException>(ErrorCode.PAGE_FULL) { left.merge(right, parent, 0) }
                }
            }

            `when`("asked from the right one's side") {
                then("the answer is the same - which of the two calls doesn't matter") {
                    val left = leaf(leftId, bytes(1, 1), 93)
                    val right = leaf(rightId, bytes(1, 3), 94)
                    val parent = parent(bytes(1, 2))

                    right.fitsInOnePageWith(left, parent, 1) shouldBe false
                }
            }
        }

        given("two internal nodes, one key each") {
            // An internal record is 1 + key + 1 + 8 (child page id) + 4. With 50-byte keys that's 64 each, so the two
            // nodes alone take 56 + 64 + 64 = 184. Merging also brings the parent's separator down, paired with the
            // right node's leftmost child: 1 + s + 1 + 8 + 4 = s + 14. So s = 58 fills the page exactly.
            fun nodes(separatorSize: Int): Triple<InternalNode, InternalNode, InternalNode> = Triple(
                internal(leftId, bytes(50, 1), 100L),
                internal(rightId, bytes(50, 3), 200L),
                parent(bytes(separatorSize, 2)),
            )

            `when`("the two nodes plus the separator they pull down make exactly one page") {
                then("they fit, and merging them really does not overflow") {
                    val (left, right, parent) = nodes(58)

                    left.fitsInOnePageWith(right, parent, 0) shouldBe true
                    left.merge(right, parent, 0)
                    left.page.recordCount shouldBe 3
                    left.page.freeSpace shouldBe 0
                }
            }

            `when`("the nodes alone would fit, but not with the separator") {
                then("they don't fit - the separator is counted, and merging anyway really would throw PAGE_FULL") {
                    val (left, right, parent) = nodes(59)

                    left.fitsInOnePageWith(right, parent, 0) shouldBe false
                    shouldThrowCode<StorageEngineException>(ErrorCode.PAGE_FULL) { left.merge(right, parent, 0) }
                }
            }
        }
    })
