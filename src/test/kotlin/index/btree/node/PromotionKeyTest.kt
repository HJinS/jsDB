package index.btree.node

import config.IndexConfig
import index.serializer.PageIDSerializer
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import storageEngine.page.SlottedPage
import util.PageType
import java.nio.ByteBuffer

/**
 * #96-c: on the way down, a parent is judged safe by whether it can take its child's [Node.promotionKey]. That only
 * holds if the key is exactly the one a split of the child really hands up - otherwise the descent lets go of a node
 * the split then has to change. So each count is checked against a real split.
 *
 * A node too small to split has no promotion key: a deletion or an update can reach one on the way down, and reading
 * past its last record used to throw.
 */
class PromotionKeyTest :
    BehaviorSpec({
        val indexConfig = IndexConfig(pageSize = 4096, maxKeys = 64)
        val pageIds = PageIDSerializer()

        fun key(i: Int) = byteArrayOf(i.toByte())

        fun page(type: PageType): SlottedPage =
            SlottedPage(indexConfig, 1L, ByteBuffer.allocate(indexConfig.pageSize)).apply {
                initData()
                this.type = type
            }

        fun leaf(recordCount: Int): LeafNode {
            val page = page(PageType.LEAF_NODE)
            repeat(recordCount) { page.insertData(it, key(it), byteArrayOf(0)) }
            return LeafNode(indexConfig, page)
        }

        fun internal(keyCount: Int): InternalNode {
            val page = page(PageType.INTERNAL_NODE)
            page.leftMostChildPageId = 100L
            repeat(keyCount) { page.insertData(it, key(it), pageIds.serialize(101L + it)) }
            return InternalNode(indexConfig, page)
        }

        given("a leaf") {
            (3..10).forEach { count ->
                `when`("it holds $count records") {
                    then("its promotion key is the one its split hands up") {
                        val node = leaf(count)
                        val promotionKey = node.promotionKey

                        val promoted = node.split(node.promotionKeyIdx()).promotionKey

                        promotionKey?.toList() shouldBe promoted.toList()
                    }
                }
            }

            (0..2).forEach { count ->
                `when`("it holds only $count records") {
                    then("it has no promotion key, being too small to split") {
                        leaf(count).promotionKey.shouldBeNull()
                    }
                }
            }
        }

        given("an internal node") {
            (1..10).forEach { count ->
                `when`("it holds $count keys") {
                    then("its promotion key is the one its split hands up") {
                        val node = internal(count)
                        val promotionKey = node.promotionKey

                        val promoted = node.split(node.promotionKeyIdx()).promotionKey

                        promotionKey?.toList() shouldBe promoted.toList()
                    }
                }
            }

            `when`("it holds no keys") {
                then("it has no promotion key") {
                    internal(0).promotionKey.shouldBeNull()
                }
            }
        }
    })
