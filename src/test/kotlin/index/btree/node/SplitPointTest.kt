package index.btree.node

import config.IndexConfig
import exception.IndexException
import helper.shouldThrowCode
import index.serializer.PageIDSerializer
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import storageEngine.page.SlottedPage
import util.ErrorCode
import util.PageType
import java.nio.ByteBuffer

/**
 * #96-d: [Node.promotionKeyIdx] splits a node in the middle of its *bytes*, not of its record count - with records
 * of very different sizes, the count's middle can leave nearly all the bytes on one side, and no room there for the
 * record (or downlink) that goes in next.
 *
 * `k` is the first record whose running total of bytes reaches half the node's total - the one the middle falls in.
 * - A leaf keeps `0..m` and copies `key[m+1]` up, with `m` either `k-1` or `k`: whichever leaves the bigger half
 *   smaller (`k-1` on a tie), and never leaving a half empty.
 * - An internal node moves `key[k]` itself up, so neither half holds it.
 *
 * A record's bytes are what it takes in a page, its slot included ([SlottedPage.getRequiredSpace]). With 1-byte keys
 * and values under 128 bytes, a leaf record of value `v` costs `1 + 1 + 1 + v + 4` = `v + 7`; an internal record of
 * key `q` (and an 8-byte page id) costs `1 + q + 1 + 8 + 4` = `q + 14`.
 */
class SplitPointTest :
    BehaviorSpec({
        val indexConfig = IndexConfig(pageSize = 4096, maxKeys = 64)
        val pageIds = PageIDSerializer()

        fun page(type: PageType): SlottedPage =
            SlottedPage(indexConfig, 1L, ByteBuffer.allocate(indexConfig.pageSize)).apply {
                initData()
                this.type = type
            }

        /** A leaf of 1-byte keys 0, 1, 2, ... with values of [valueSizes] bytes. */
        fun leaf(vararg valueSizes: Int): LeafNode {
            val page = page(PageType.LEAF_NODE)
            valueSizes.forEachIndexed { i, size -> page.insertData(i, byteArrayOf(i.toByte()), ByteArray(size)) }
            return LeafNode(indexConfig, page)
        }

        /** An internal node of keys [keySizes] bytes long, sorting in the order given. */
        fun internal(vararg keySizes: Int): InternalNode {
            val page = page(PageType.INTERNAL_NODE)
            page.leftMostChildPageId = 100L
            keySizes.forEachIndexed { i, size ->
                page.insertData(i, ByteArray(size) { i.toByte() }, pageIds.serialize(101L + i))
            }
            return InternalNode(indexConfig, page)
        }

        given("a leaf") {
            `when`("three big records come first and a small one last (127, 127, 127, 9 bytes)") {
                then("it splits after the second: 254 | 136, not 381 | 9 as the middle record would") {
                    // Half of 390 is 195, which falls in record 1 (127..254). Keeping it left leaves the bigger half
                    // at 254; sending it right, at 263.
                    leaf(120, 120, 120, 2).promotionKeyIdx shouldBe 1
                }
            }

            `when`("all six records are the same size") {
                then("it splits them three and three") {
                    leaf(10, 10, 10, 10, 10, 10).promotionKeyIdx shouldBe 2
                }
            }

            `when`("the middle falls exactly in the middle of a record (10, 20, 10 bytes)") {
                then("either way the bigger half is 30 bytes, and the tie sends that record right: 10 | 30") {
                    leaf(3, 13, 3).promotionKeyIdx shouldBe 0
                }
            }

            `when`("the first record holds more than half the bytes (127, 9, 9 bytes)") {
                then("it stays alone on the left - the left half can't be empty") {
                    leaf(120, 2, 2).promotionKeyIdx shouldBe 0
                }
            }

            `when`("the last record holds more than half the bytes (9, 9, 127 bytes)") {
                then("it goes alone to the right - the right half can't be empty") {
                    leaf(2, 2, 120).promotionKeyIdx shouldBe 1
                }
            }
        }

        given("an internal node") {
            `when`("three big keys come first and a small one last (114, 114, 114, 15 bytes)") {
                then("the key the middle falls in goes up: 114 | 129 are left, not 228 | 15") {
                    // Half of 357 is 178.5, which falls in record 1 (114..228).
                    internal(100, 100, 100, 1).promotionKeyIdx shouldBe 1
                }
            }

            `when`("all five keys are the same size") {
                then("the middle one goes up") {
                    internal(10, 10, 10, 10, 10).promotionKeyIdx shouldBe 2
                }
            }
        }

        given("an empty node") {
            then("there's nothing to split, for a leaf or an internal node") {
                shouldThrowCode<IndexException>(ErrorCode.TOO_FEW_RECORDS_TO_SPLIT) { leaf().promotionKeyIdx }
                shouldThrowCode<IndexException>(ErrorCode.TOO_FEW_RECORDS_TO_SPLIT) { internal().promotionKeyIdx }
            }
        }
    })
