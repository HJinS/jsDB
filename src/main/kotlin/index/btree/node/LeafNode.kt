package index.btree.node

import config.IndexConfig
import exception.IndexException
import index.btree.BTreeOptMode
import index.data.NodeSplitData
import storageEngine.page.SlottedPage
import util.EngineErrorDetail
import util.ErrorCode
import util.requireOrThrow

class LeafNode(indexConfig: IndexConfig, page: SlottedPage) : Node(indexConfig, page) {
    private companion object {
        /** One record for each half: a leaf keeps every key, so a split doesn't use one up. */
        const val MIN_RECORDS_TO_SPLIT = 2
    }

    val next: Long
        get() = page.rightSiblingPageId

    val prev: Long
        get() = page.leftSiblingPageId

    /**
     * Split the leaf node into 2 pieces.
     *
     * Unlike [InternalNode.split], the promotion key is **copied**, not moved: B+Tree leaves must
     * hold every actual key, so it stays as the new (right) node's first key while also being
     * handed up to the parent as the separator (see BUG-030 in `history/bugs/`).
     * - Key separation: [0, promotionKeyIdx], [promotionKeyIdx+1, len-1]
     * - Value separation: [0, promotionKeyIdx], [promotionKeyIdx+1, len-1]
     *
     * @param promotionKeyIdx The last slot that stays in this node, chosen by the caller (usually [promotionKeyIdx]).
     * @see splitData
     * @return [NodeSplitData] holding the right node's split keys/values and the promotion key.
     * */
    fun split(promotionKeyIdx: Int): NodeSplitData {
        val (splitKeys, splitValues) = splitData(promotionKeyIdx)
        val promotionKey = splitKeys.first()
        return NodeSplitData(
            splitKeys,
            splitValues,
            promotionKey,
            -1,
        )
    }

    /**
     * Split keys into 2 pieces.
     * [[promotionKeyIdx]+1, len-1]
     *
     * @param promotionKeyIdx Standard for splitting values
     * @return split key array
     * */
    private fun splitData(promotionKeyIdx: Int): Pair<MutableList<ByteArray>, MutableList<ByteArray>> {
        val keyList: MutableList<ByteArray> = mutableListOf()
        val values: MutableList<ByteArray> = mutableListOf()
        val totalRecordCount = page.recordCount
        for (slotId in totalRecordCount - 1 downTo promotionKeyIdx + 1) {
            val (key, value) = page.deleteData(slotId)
            keyList.addFirst(key)
            values.addFirst(value)
        }
        page.compaction()
        return keyList to values
    }

    /**
     * Links [siblingNode], the new right half of a split, in between this leaf and [originalSiblingNode] (this leaf's
     * right neighbour before the split, or null if it had none), in both directions.
     * */
    fun linkNewSiblingNode(siblingNode: LeafNode, originalSiblingNode: LeafNode?) {
        val nextTemp = page.rightSiblingPageId
        siblingNode.page.rightSiblingPageId = nextTemp
        siblingNode.page.leftSiblingPageId = this.page.pageId
        page.rightSiblingPageId = siblingNode.page.pageId
        originalSiblingNode?.let { it.page.leftSiblingPageId = siblingNode.pageId }
    }

    override fun deleteAllData(): Pair<List<ByteArray>, List<ByteArray>> {
        val endSlotId = page.recordCount - 1
        val resultKey = mutableListOf<ByteArray>()
        val resultValue = mutableListOf<ByteArray>()
        for (slotId in endSlotId downTo 0) {
            val (key, value) = page.deleteData(slotId)
            resultKey.addFirst(key)
            resultValue.addFirst(value)
        }
        return resultKey to resultValue
    }

    override fun appendAllData(keys: List<ByteArray>, values: List<ByteArray>) {
        val startSlot = page.recordCount
        for (slotId in keys.indices) {
            page.insertData(startSlot + slotId, keys[slotId], values[slotId])
        }
    }

    /**
     * ### Leaf Redistribution
     * Do not rotate keys.
     *
     * Get the key from the sibling directly.
     *
     * #### borrow from the left sibling
     * separateKey - (keyIdx - 1)
     * 1. Take the biggest key of the left sibling.
     * 2. Take a right most value of the left sibling.
     * 3. Insert key and value to me as the smallest one
     * 4. Update the parent node's separator keys to the key of 3.
     *
     * #### borrow from the right sibling
     * separateKey - (keyIdx)
     * 1. Take the smallest key of the right sibling.
     * 2. Take the left most value of the right sibling.
     * 3. Insert key and value to me as the biggest one.
     * 4. Update the parent node's separator keys to the new smallest key of the right sibling
     *
     * @param targetNode The target node to get key from.
     * @param parentNode Parent node to update new separation key.
     * @param keyIdx Separation key.
     * */
    override fun redistribute(targetNode: Node, parentNode: InternalNode, keyIdx: Int) {
        // borrow from right sibling
        if (isLeft(targetNode.page.pageId, parentNode, keyIdx)) {
            val (key, value) = targetNode.deleteData(0)
            insert(key, value)
            val newSep = targetNode.page.getData(0).first
            parentNode.updateKey(keyIdx, newSep)
        } else {
            val recordCount = targetNode.keyCount
            val (key, value) = targetNode.deleteData(recordCount - 1)
            insert(key, value)
            parentNode.updateKey(keyIdx - 1, key)
        }
    }

    /**
     * Merge right node into left one.
     *
     * @see Node.merge
     * */
    override fun merge(targetNode: Node, parentNode: InternalNode, keyIdx: Int): Pair<Long, Long> {
        orderNode(targetNode, parentNode, keyIdx).let { (separationKey, lNode, rNode) ->
            val leftNode = lNode as LeafNode
            val rightNode = rNode as LeafNode
            val (rKey, rValue) = rightNode.deleteAllData()
            leftNode.appendAllData(rKey, rValue)

            val newRightSiblingPageId = rightNode.page.rightSiblingPageId
            leftNode.page.rightSiblingPageId = newRightSiblingPageId
            parentNode.deleteData(separationKey)
            return leftNode.pageId to rightNode.pageId
        }
    }

    /**
     * A leaf takes in the sibling's own record. From the right: its first record, and the parent's separator becomes
     * the sibling's second key (its first once the record has moved). From the left: its last record, which also
     * becomes the separator, as this leaf's new first key.
     *
     * @see Node.canBorrowFrom
     * */
    override fun canBorrowFrom(sibling: Node, parentNode: InternalNode, keyIdx: Int): Boolean {
        val fromRight = isLeft(sibling.pageId, parentNode, keyIdx)
        val (borrowedKey, borrowedValue) = sibling.page.getData(if (fromRight) 0 else sibling.keyCount - 1)
        val (separatorIdx, newSeparator) = if (fromRight) {
            keyIdx to sibling.page.getData(1).first
        } else {
            keyIdx - 1 to borrowedKey
        }
        return hasRoomFor(SlottedPage.getRequiredSpace(borrowedKey, borrowedValue)) &&
            separatorFits(parentNode, separatorIdx, newSeparator)
    }

    /** The right half's first key - copied up, not moved (see [split]). */
    override val promotionKey: ByteArray?
        get() = if (keyCount < MIN_RECORDS_TO_SPLIT) null else keyView[promotionKeyIdx + 1]

    /**
     * The record the middle of the bytes falls in can't be cut in two, so it goes whole to the side that is lighter
     * without it: kept on the left (cut after it) if the records before it weigh less than those after, sent right
     * (cut before it) otherwise - a tie included. That's the cut leaving the bigger half smallest.
     *
     * It never leaves a half empty once there are [MIN_RECORDS_TO_SPLIT] records: cutting before the first record
     * would need nothing after it, and cutting after the last, the records before it to weigh less than nothing.
     * */
    override val promotionKeyIdx: Int
        get() {
            val (midpointSlotId, bytesBefore, bytesAfter) = byteMidpoint
            return if (bytesBefore < bytesAfter) midpointSlotId else midpointSlotId - 1
        }

    /**
     * Whether, for latch crabbing, everything above this leaf can be let go once the descent has reached it: the
     * [optMode] operation is then sure to change this leaf alone.
     * - INSERT: [key]/[value] fit without a split - the same check the insert makes before splitting.
     * - DELETE: a record can go without underflowing ([hasSurplusKey]).
     * - UPDATE: both, since the descent doesn't know yet whether the update stays here (replace in place) or turns
     *   into a delete here and an insert elsewhere.
     * - SELECT: always - reads never change the tree.
     *
     * If this is false, the parent may still be safe: see [InternalNode.isSafeNode].
     * */
    fun isSafeNode(optMode: BTreeOptMode, key: ByteArray? = null, value: ByteArray? = null): Boolean = when (optMode) {
        BTreeOptMode.INSERT -> fitsWithoutSplit(key, value)
        BTreeOptMode.DELETE -> hasSurplusKey
        BTreeOptMode.UPDATE -> fitsWithoutSplit(key, value) && hasSurplusKey
        BTreeOptMode.SELECT -> true
    }

    private fun fitsWithoutSplit(key: ByteArray?, value: ByteArray?): Boolean {
        requireOrThrow(key != null && value != null) {
            IndexException(
                ErrorCode.INVALID_SAFE_CHECK,
                EngineErrorDetail(
                    reason = "Key and value must be provided for safe check when optMode is Insert or Update",
                ),
            )
        }
        return !wouldOverflowWithCompaction(key, value)
    }

    /**
     * Points [rightNode]'s left link back at this leaf. After a merge, [merge] has already set this leaf's right link
     * to [rightNode]; the caller has to fetch [rightNode] to finish the other direction, since it's a third page.
     */
    fun linkNewRightNode(rightNode: LeafNode) {
        rightNode.page.leftSiblingPageId = this.pageId
    }
}
