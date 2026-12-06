package index.btree.node

import config.IndexConfig
import index.btree.BTreeOptMode
import index.serializer.PageIDSerializer
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import storageEngine.page.SlottedPage
import util.PageType
import java.nio.ByteBuffer

/**
 * #96-c: an internal node's safety, for latch crabbing, is judged from below - by what its child would push up, not by
 * the leaf's record. [InternalNode.canTakeDownlink] is the check a split makes before inserting its promoted key into
 * the parent, and [InternalNode.isSafeNode] has to agree with it, or the descent lets go of a node the split then has
 * to change.
 *
 * Same tiny 256-byte page as [BorrowFitTest]: a header of 56 leaves 200 bytes, and an internal record - a key under
 * 128 bytes and an 8-byte page id - costs `1 + key + 1 + 8 + SLOT_SIZE` = `key + 14`.
 */
class InternalNodeSafetyTest :
    BehaviorSpec({
        val pageIds = PageIDSerializer()

        /** [size] bytes, all [fill] - keys made of different fills sort apart. */
        fun bytes(size: Int, fill: Int) = ByteArray(size) { fill.toByte() }

        /** An internal node holding [keys] in the order given (give them sorted), with made-up child page ids. */
        fun internal(indexConfig: IndexConfig, vararg keys: ByteArray): InternalNode {
            val page = SlottedPage(indexConfig, 1L, ByteBuffer.allocate(indexConfig.pageSize)).apply {
                initData()
                type = PageType.INTERNAL_NODE
                leftMostChildPageId = 100L
            }
            keys.forEachIndexed { i, key -> page.insertData(i, key, pageIds.serialize(101L + i)) }
            return InternalNode(indexConfig, page)
        }

        given("an internal node with one 100-byte key, so 86 bytes left") {
            val indexConfig = IndexConfig(pageSize = 256, maxKeys = 64)

            `when`("a downlink of a 72-byte key would fill it exactly") {
                then("it can take it, and inserting it really fits") {
                    val node = internal(indexConfig, bytes(100, 1))
                    val downlinkKey = bytes(72, 2)

                    node.canTakeDownlink(downlinkKey) shouldBe true
                    node.insertAt(1, downlinkKey, pageIds.serialize(200L))
                    node.page.freeSpaceAfterCompaction shouldBe 0
                }
            }

            `when`("a downlink of a 73-byte key would need one byte more") {
                then("it can't take it") {
                    internal(indexConfig, bytes(100, 1)).canTakeDownlink(bytes(73, 2)) shouldBe false
                }
            }
        }

        given("an internal node whose only room is the hole a deleted key left") {
            `when`("a downlink fits once the page is compacted, though not in the free space as it is") {
                then("it can take it - inserting compacts first - and inserting it really works") {
                    val node = internal(IndexConfig(pageSize = 256, maxKeys = 64), bytes(100, 1), bytes(40, 2))
                    node.deleteData(0)
                    val downlinkKey = bytes(100, 1)
                    node.page.freeSpace shouldBeLessThan SlottedPage.getRequiredSpace(downlinkKey, ByteArray(8))

                    node.canTakeDownlink(downlinkKey) shouldBe true
                    node.insertAt(0, downlinkKey, pageIds.serialize(200L))
                    node.keyCount shouldBe 2
                }
            }
        }

        given("an internal node already holding maxKeys keys") {
            `when`("there are bytes to spare for a downlink") {
                then("it still can't take one: a node splits by count too") {
                    val node = internal(IndexConfig(pageSize = 256, maxKeys = 2), bytes(1, 1), bytes(1, 2))

                    node.canTakeDownlink(bytes(1, 3)) shouldBe false
                }
            }
        }

        given("internal nodes with and without a key to spare (maxKeys 4, so more than 2 keys is a surplus)") {
            val indexConfig = IndexConfig(pageSize = 256, maxKeys = 4)
            val small = bytes(1, 9)
            // 160 + 2 (a 2-byte length) + 1 + 8 + 4 = 175 bytes: more than either node has left (155 or 170).
            val tooBig = bytes(160, 9)

            fun withSurplus() = internal(indexConfig, bytes(1, 1), bytes(1, 2), bytes(1, 3))

            fun withoutSurplus() = internal(indexConfig, bytes(1, 1), bytes(1, 2))

            data class Case(
                val description: String,
                val node: () -> InternalNode,
                val mode: BTreeOptMode,
                val childPromotionKey: ByteArray?,
                val isSafe: Boolean,
            )

            // "No child key": the child is too small to split, so nothing would come up.
            listOf(
                Case("INSERT, child key fits", ::withSurplus, BTreeOptMode.INSERT, small, true),
                Case("INSERT, child key doesn't fit", ::withSurplus, BTreeOptMode.INSERT, tooBig, false),
                Case("INSERT, no child key", ::withSurplus, BTreeOptMode.INSERT, null, true),
                Case("DELETE, a key to spare (child key ignored)", ::withSurplus, BTreeOptMode.DELETE, tooBig, true),
                Case("DELETE, no key to spare", ::withoutSurplus, BTreeOptMode.DELETE, small, false),
                Case("UPDATE, child key fits, a key to spare", ::withSurplus, BTreeOptMode.UPDATE, small, true),
                Case("UPDATE, child key fits, no key to spare", ::withoutSurplus, BTreeOptMode.UPDATE, small, false),
                Case("UPDATE, child key doesn't fit", ::withSurplus, BTreeOptMode.UPDATE, tooBig, false),
                Case("UPDATE, no child key, a key to spare", ::withSurplus, BTreeOptMode.UPDATE, null, true),
                Case("SELECT, whatever the node holds", ::withoutSurplus, BTreeOptMode.SELECT, tooBig, true),
            ).forEach { case ->
                `when`(case.description) {
                    then("isSafeNode is ${case.isSafe}") {
                        case.node().isSafeNode(case.mode) { case.childPromotionKey } shouldBe case.isSafe
                    }
                }
            }

            // Finding the child's key scans its records, so it's left alone where the answer doesn't depend on it.
            fun keyNeverRead(): ByteArray? = error("the child's promotion key was read")

            listOf(
                Case("DELETE", ::withSurplus, BTreeOptMode.DELETE, null, true),
                Case("SELECT", ::withoutSurplus, BTreeOptMode.SELECT, null, true),
                Case("UPDATE with no key to spare", ::withoutSurplus, BTreeOptMode.UPDATE, null, false),
            ).forEach { case ->
                `when`("${case.description}, where the child's key can't change the answer") {
                    then("isSafeNode is ${case.isSafe} without reading it") {
                        case.node().isSafeNode(case.mode, ::keyNeverRead) shouldBe case.isSafe
                    }
                }
            }
        }
    })
