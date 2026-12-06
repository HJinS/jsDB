package index.btree.node

import config.IndexConfig
import exception.IndexException
import exception.catchCode
import index.btree.BTreeOptMode
import storageEngine.page.SlottedPage
import util.EngineErrorDetail
import util.ErrorCode
import util.PageType
import kotlin.math.floor

sealed class Node(val indexConfig: IndexConfig, val page: SlottedPage) {

    companion object {
        /** An internal node's value: the child's page id. */
        private const val CHILD_POINTER_BYTES = Long.SIZE_BYTES

        fun from(indexConfig: IndexConfig, page: SlottedPage): Node = when (page.type) {
            PageType.LEAF_NODE -> LeafNode(indexConfig, page)

            PageType.INTERNAL_NODE -> InternalNode(indexConfig, page)

            else -> throw IndexException(
                ErrorCode.INVALID_NODE_TYPE,
                EngineErrorDetail(
                    pageType = page.type,
                    reason = "Invalid node type",
                ),
            )
        }
    }

    val keyView: List<ByteArray>
        get() = object : AbstractList<ByteArray>() {
            override val size: Int
                get() = page.recordCount

            override fun get(index: Int): ByteArray = page.getData(index).first
        }

    open val valueView: List<ByteArray>
        get() = object : AbstractList<ByteArray>() {
            override val size: Int
                get() = page.recordCount

            override fun get(index: Int): ByteArray = page.getData(index).second
        }

    val isLeaf: Boolean
        get() = page.type == PageType.LEAF_NODE

    val isOverflow: Boolean
        get() = page.recordCount > indexConfig.maxKeys

    val isUnderflow: Boolean
        get() = page.recordCount < indexConfig.maxKeys / 2

    val hasSurplusKey: Boolean
        get() = page.recordCount > indexConfig.maxKeys / 2

    val pageId: Long
        get() = page.pageId

    val keyCount: Int
        get() = page.recordCount

    /**
     * The first slot whose key is `>=` [key] (see [SlottedPage.lowerBound]). In a leaf that is where a
     * range scan starts; in an internal node it is also the child to descend into, since child `i`
     * sits left of separator `i` - so equal separators send the search *left*, to where the first
     * duplicate lives, instead of right as [search] does.
     * */
    fun lowerBound(key: ByteArray): Int = page.lowerBound(key)

    /**
     * Find value or child pointer using key.
     *
     * If find the path to the leaf node, go down to idx+1 (if exists).
     * - If the key exists, corresponding children are in right subtree.
     *
     * If key doesn't exist, then goes to (-(idx+1)).
     * - Kotlin's binary search return inverted insertion point.
     *
     * If find the exact value using the key at leaf node, use idx (if exists).
     *
     * @param key Key to find.
     * @param exactIndex Use this parameter to get the exact node from the leaf node.
     * @return Search result. Pair of index, isExist.
     * */
    fun search(key: ByteArray, exactIndex: Boolean = false): Pair<Int, Boolean> {
        val idx = page.binarySearch(key)
        return if (idx >= 0) {
            if (exactIndex) idx to true else idx + 1 to true
        } else {
            -(idx + 1) to false
        }
    }

    fun isLeft(targetPageId: Long, parentNode: InternalNode, keyIdx: Int): Boolean = catchCode(
        ErrorCode.SLOT_OUT_OF_BOUND,
        onCaught = {
            val leftChildId = parentNode.childPageId(keyIdx - 1)
            targetPageId != leftChildId
        },
    ) {
        val rightChildId = parentNode.childPageId(keyIdx + 1)
        targetPageId == rightChildId
    }

    fun insert(key: ByteArray, value: ByteArray) {
        val insertSlotId = search(key).first
        page.insertData(insertSlotId, key, value)
    }

    fun insertAt(slotId: Int, key: ByteArray, data: ByteArray) {
        page.insertData(slotId, key, data)
    }

    fun deleteData(slotId: Int) = page.deleteData(slotId)

    abstract fun redistribute(targetNode: Node, parentNode: InternalNode, keyIdx: Int)

    /**
     * Merge the right node into the left node.
     * - Separation Key should be removed.
     * - [InternalNode] Separation Key should be added to the left node.
     * - [InternalNode] All keys, children from the right node should be added to the left node.
     * - [LeafNode] All keys, values from the right node should be added to the left node.
     * - [LeafNode] Should reconnect the left, right node's link.
     * - Parent's child pointer of separationKey + 1 should be removed.
     *
     * Separation Key:
     * - keyIdx - 1 when merging with the left sibling.
     * - keyIdx when merging with the right sibling.
     *
     * @param targetNode One of my sibling nodes.
     * @param parentNode My parent node. It should be the internal node.
     * @param keyIdx Index which I used to get to the leaf node.
     * @return Page ID pair of left, right node.
     * */
    abstract fun merge(targetNode: Node, parentNode: InternalNode, keyIdx: Int): Pair<Long, Long>

    abstract fun deleteAllData(): Pair<List<ByteArray>, List<ByteArray>>

    abstract fun appendAllData(keys: List<ByteArray>, values: List<ByteArray>)

    fun promotionKeyIdx() = floor(page.recordCount.toDouble() / 2.0).toInt()

    /**
     * Order node and return separationKey by the following rule.
     * Separation Key:
     * 1. keyIdx - 1 when merging with the left sibling.
     * 2. keyIdx when merging with the right sibling.
     *
     * @return Triple<separationKey, leftNode, rightNode>
     * */
    internal fun orderNode(targetNode: Node, parentNode: InternalNode, keyIdx: Int): Triple<Int, Node, Node> =
        if (isLeft(targetNode.page.pageId, parentNode, keyIdx)) {
            Triple(keyIdx, this, targetNode)
        } else {
            Triple(keyIdx - 1, targetNode, this)
        }

    /**
     * Whether [redistribute] from [sibling] fits (#96) - checked *before* anything moves, like [fitsInOnePageWith].
     * Underflow goes by key count, but the one record this node takes in, or the parent's new separator, can still be
     * too big for the room left. [redistribute] used to delete from the sibling first and then throw PAGE_FULL, losing
     * the record.
     * */
    abstract fun canBorrowFrom(sibling: Node, parentNode: InternalNode, keyIdx: Int): Boolean

    /**
     * Whether it's safe, for latch crabbing, to release the ancestor locks/pins already held once
     * the descent has reached this node for the given [optMode] — i.e. whether the actual
     * operation at this node is guaranteed not to trigger a split/merge that propagates upward.
     * - INSERT: safe only if this node has both a free key slot and enough physical space for
     *   [key]/[value] ([wouldOverflow]) — otherwise a split here could propagate to the parent.
     * - DELETE: safe if this node has more than the minimum key count ([hasSurplusKey]) —
     *   otherwise a merge/redistribute here could propagate to the parent.
     * - UPDATE: safe only if both [hasSurplusKey] (a same-node delete could still underflow) and
     *   `!wouldOverflow` (a same-node re-insert could still overflow) hold — the descent doesn't
     *   yet know which of the two the update will actually turn into (in-place replace vs.
     *   delete-here-then-insert-elsewhere), so both must be safe.
     * - SELECT: always safe — reads never trigger structural changes.
     * */
    fun isSafeNode(optMode: BTreeOptMode, key: ByteArray? = null, value: ByteArray? = null) = when (optMode) {
        BTreeOptMode.INSERT -> {
            if (!(key != null && value != null)) {
                throw IndexException(
                    ErrorCode.INVALID_SAFE_CHECK,
                    EngineErrorDetail(
                        reason = "Key, Value must be provided for safe check when optMode is Insert or Update",
                    ),
                )
            }
            // TODO(#96-c): for an internal node, key/value here are the leaf's - but what an internal node would take
            //  in is (promoted key, 8-byte page id). Needs a bound on key size first.
            keyCount < indexConfig.maxKeys && !wouldOverflow(key, value)
        }

        BTreeOptMode.DELETE -> hasSurplusKey

        BTreeOptMode.UPDATE -> {
            if (!(key != null && value != null)) {
                throw IndexException(
                    ErrorCode.INVALID_SAFE_CHECK,
                    EngineErrorDetail(
                        reason = "Key, Value must be provided for safe check when optMode is Insert or Update",
                    ),
                )
            }
            !wouldOverflow(key, value) && hasSurplusKey
        }

        BTreeOptMode.SELECT -> true
    }

    fun wouldOverflow(key: ByteArray, value: ByteArray) =
        page.freeSpace < SlottedPage.getRequiredSpace(key, value) || keyCount >= indexConfig.maxKeys

    fun wouldOverflowWithCompaction(key: ByteArray, value: ByteArray) =
        page.freeSpaceAfterCompaction < SlottedPage.getRequiredSpace(key, value) || keyCount >= indexConfig.maxKeys

    /**
     * Whether [merge] with [sibling] fits in one page (#89). Underflow and merge go by key count, but a few big
     * records can still need more than a page. An internal merge also pulls the parent's separator down, paired with
     * the right node's leftmost child (moved out of the page header into a slot).
     * */
    fun fitsInOnePageWith(sibling: Node, parentNode: InternalNode, keyIdx: Int): Boolean {
        val siblingRecords = sibling.page.recordBytes + SlottedPage.SLOT_SIZE * sibling.page.recordCount
        val pulledDown = if (isLeaf) {
            0
        } else {
            val (separationKeyIdx, _, _) = orderNode(sibling, parentNode, keyIdx)
            childEntrySpace(parentNode.page.getData(separationKeyIdx).first)
        }
        return hasRoomFor(siblingRecords + pulledDown)
    }

    /** Bytes an internal-node entry takes in a page: [key] paired with a child page id, plus its slot. */
    protected fun childEntrySpace(key: ByteArray): Int =
        SlottedPage.getRequiredSpace(key, ByteArray(CHILD_POINTER_BYTES))

    /** Whether [bytes] more fit in this page - holes left by deletes included, as an insert compacts first. */
    protected fun hasRoomFor(bytes: Int): Boolean = bytes <= page.freeSpaceAfterCompaction

    /**
     * Whether [parentNode] still fits once its separator at [slotId] is replaced by [newSeparator]. The old one is
     * deleted first ([InternalNode.updateKey]), so only the difference in length has to fit.
     * */
    protected fun separatorFits(parentNode: InternalNode, slotId: Int, newSeparator: ByteArray): Boolean {
        val growth = childEntrySpace(newSeparator) - childEntrySpace(parentNode.page.getData(slotId).first)
        return growth <= parentNode.page.freeSpaceAfterCompaction
    }
}
