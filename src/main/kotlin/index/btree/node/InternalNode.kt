package index.btree.node

import config.IndexConfig
import index.btree.BTreeOptMode
import index.data.NodeSplitData
import index.serializer.PageIDSerializer
import storageEngine.page.SlottedPage

class InternalNode(
    indexConfig: IndexConfig,
    page: SlottedPage,
    private val valueSerializer: PageIDSerializer = PageIDSerializer(),
) : Node(indexConfig, page) {
    override val valueView: List<ByteArray>
        get() =
            object : AbstractList<ByteArray>() {
                override val size: Int
                    get() = page.recordCount + 1

                override fun get(index: Int): ByteArray = if (index == 0) {
                    valueSerializer.serialize(page.leftMostChildPageId)
                } else {
                    page.getData(index - 1).second
                }
            }

    val rightMostChildPageId: Long
        get() = childPageId(page.recordCount)

    fun childPageId(index: Int): Long = if (index == 0) {
        page.leftMostChildPageId
    } else {
        valueSerializer.deserialize(page.getData(index - 1).second)
    }

    fun updateKey(slotId: Int, key: ByteArray) {
        val (_, value) = page.getData(slotId)
        page.updateData(slotId, key, value)
    }

    /**
     * Split the internal node into 2 pieces.
     * - PromotionKey goes to parent node.
     * - len: total count of key.
     * - Key separation: [0, promotionKey-1], [promotionKey+1, len-1]
     * - Children separation: [0, promotionKey], [promotionKey+1, len]
     *
     * @param promotionKeyIdx Where to split, chosen by the caller (usually [promotionKeyIdx]) - the caller needs the
     * same index to tell which half each child ends up in.
     * @see splitData
     * @see NodeSplitData
     * @return key, value for a new node.
     * */
    fun split(promotionKeyIdx: Int): NodeSplitData {
        val (promotionKey, leftMostChildPageId) = page.getData(promotionKeyIdx)
        val leftMostChildPageIdDecoded = valueSerializer.deserialize(leftMostChildPageId)
        val (splitKeyList, splitChildrenId) = splitData(promotionKeyIdx)
        page.deleteData(promotionKeyIdx)
        return NodeSplitData(
            splitKeyList,
            splitChildrenId,
            promotionKey,
            leftMostChildPageIdDecoded,
        )
    }

    override fun deleteAllData(): Pair<MutableList<ByteArray>, MutableList<ByteArray>> {
        val endSlotId = page.recordCount - 1
        val resultKey = mutableListOf<ByteArray>()
        val resultValue = mutableListOf<ByteArray>()
        val leftMostChildPageIdSerialized = valueSerializer.serialize(page.leftMostChildPageId)
        for (slotId in endSlotId downTo 0) {
            val (key, value) = page.deleteData(slotId)
            resultKey.addFirst(key)
            resultValue.addFirst(value)
        }
        resultValue.addFirst(leftMostChildPageIdSerialized)
        return resultKey to resultValue
    }

    override fun appendAllData(keys: List<ByteArray>, values: List<ByteArray>) {
        val startSlot = page.recordCount
        for (slotId in keys.indices) {
            page.insertData(startSlot + slotId, keys[slotId], values[slotId])
        }
    }

    /** The key at the cut itself - moved up, so neither half keeps it (see [split]). */
    override val promotionKey: ByteArray?
        get() = if (keyCount == 0) null else keyView[promotionKeyIdx]

    /**
     * The key the middle of the bytes falls in goes up. Taking it out leaves the keys before it and the keys after
     * it, neither more than half the bytes - nothing to choose, unlike [LeafNode.promotionKeyIdx].
     * */
    override val promotionKeyIdx: Int
        get() = byteMidpoint.slotId

    /**
     * Whether this node can take in a downlink for a child: [key] paired with the child's page id. A split checks it
     * before inserting its promoted key here, and the descent checks it before letting go of what's above this node -
     * the two have to agree, or the descent lets go of a node the split then has to change (#96).
     * */
    fun canTakeDownlink(key: ByteArray): Boolean = !wouldOverflowWithCompaction(key, ByteArray(Long.SIZE_BYTES))

    /**
     * Whether, for latch crabbing, everything above this node can be let go. Judged from below, once the descent holds
     * the child it goes into next (#96-c): what this node may have to take in is that child's [promotionKey], not the
     * leaf's record, and that's only known after reading the child.
     * - INSERT: the child's promotion key fits here ([canTakeDownlink]), so a split stops at this node - or the child
     *   has none ([Node.promotionKey] is null), being too small to split.
     * - DELETE: an entry can go without underflowing ([hasSurplusKey]).
     * - UPDATE: both, as for [LeafNode.isSafeNode].
     * - SELECT: always - reads never change the tree.
     *
     * @param childPromotionKey Gives the child's [Node.promotionKey]. Only called when it matters - for INSERT, and
     * for UPDATE once this node has a key to spare - as finding it scans the child's records.
     * */
    fun isSafeNode(optMode: BTreeOptMode, childPromotionKey: () -> ByteArray?): Boolean = when (optMode) {
        BTreeOptMode.SELECT -> true

        BTreeOptMode.DELETE -> hasSurplusKey

        BTreeOptMode.INSERT, BTreeOptMode.UPDATE -> {
            val isSafeFromUnderflow = optMode == BTreeOptMode.INSERT || hasSurplusKey
            isSafeFromUnderflow && (childPromotionKey()?.let(::canTakeDownlink) ?: true)
        }
    }

    /**
     * Split keys into 2 pieces.
     * [[promotionKeyIdx]+1, len-1]
     *
     * @param promotionKeyIdx Standard for splitting values
     * @return split key array
     * */
    private fun splitData(promotionKeyIdx: Int): Pair<MutableList<ByteArray>, MutableList<ByteArray>> {
        val keyList = mutableListOf<ByteArray>()
        val childPageIdList = mutableListOf<ByteArray>()
        val totalRecordCount = page.recordCount
        for (slotId in totalRecordCount - 1 downTo promotionKeyIdx + 1) {
            val (key, value) = page.deleteData(slotId)
            keyList.addFirst(key)
            childPageIdList.addFirst(value)
        }
        page.compaction()
        return keyList to childPageIdList
    }

    /**
     * ### redistribution
     * Rotate keys using parent node.
     *
     * #### borrow from the left sibling
     * separateKey - (keyIdx - 1)
     * 1. Take a separateKey from the parent Node and insert to my node as the smallest key
     * 2. Insert the biggest key of the left sibling node to the location of the parent's separateKey
     * 3. Insert a right most child pointer of the left sibling to me as a left most key
     *
     * #### borrow from the right sibling
     * separateKey - (keyIdx)
     * 1. Take a separateKey from the parent Node and insert to my node as the biggest key
     * 2. Insert the smallest key of the right sibling node to the location of the parent's separateKey
     * 3. Insert a left most child pointer of the right sibling to me as the right most key
     *
     * @param targetNode The target node to get key from.
     * @param parentNode Parent node to update new separation key.
     * @param keyIdx Separation key.
     * */
    override fun redistribute(targetNode: Node, parentNode: InternalNode, keyIdx: Int) {
        // Borrow from right sibling
        if (isLeft(targetNode.page.pageId, parentNode, keyIdx)) {
            val removedParentKey = parentNode.page.getData(keyIdx).first
            val (siblingKey, siblingValue) = targetNode.page.deleteData(0)
            val siblingLeftMostChild = targetNode.page.leftMostChildPageId
            page.insertData(page.recordCount, removedParentKey, valueSerializer.serialize(siblingLeftMostChild))
            parentNode.updateKey(keyIdx, siblingKey)
            targetNode.page.leftMostChildPageId = valueSerializer.deserialize(siblingValue)
        } else {
            val leftMostChild = valueSerializer.serialize(page.leftMostChildPageId)
            val removedParentKey = parentNode.page.getData(keyIdx - 1).first
            val (siblingKey, siblingValue) = targetNode.page.deleteData(targetNode.page.recordCount - 1)
            page.insertData(0, removedParentKey, leftMostChild)
            page.leftMostChildPageId = valueSerializer.deserialize(siblingValue)
            parentNode.updateKey(keyIdx - 1, siblingKey)
        }
    }

    /**
     * Merge right node into left one.
     *
     * @see Node.merge
     * */
    override fun merge(targetNode: Node, parentNode: InternalNode, keyIdx: Int): Pair<Long, Long> {
        orderNode(targetNode, parentNode, keyIdx).let { (separationKeyIdx, lNode, rNode) ->
            val separationKey = parentNode.page.deleteData(separationKeyIdx).first
            val leftNode = lNode as InternalNode
            val rightNode = rNode as InternalNode
            val (rKey, rValue) = rightNode.deleteAllData()
            rKey.addFirst(separationKey)
            leftNode.appendAllData(rKey, rValue)
            return leftNode.pageId to rightNode.pageId
        }
    }

    /**
     * An internal node rotates through the parent: the separator between the two comes down into this node (paired
     * with a child page id), and the sibling's nearest key - its first from the right, its last from the left - goes
     * up in its place.
     *
     * @see Node.canBorrowFrom
     * */
    override fun canBorrowFrom(sibling: Node, parentNode: InternalNode, keyIdx: Int): Boolean {
        val (separatorIdx, newSeparator) = if (isLeft(sibling.pageId, parentNode, keyIdx)) {
            keyIdx to sibling.page.getData(0).first
        } else {
            keyIdx - 1 to sibling.page.getData(sibling.keyCount - 1).first
        }
        val pulledDown = parentNode.page.getData(separatorIdx).first
        return hasRoomFor(childEntrySpace(pulledDown)) && separatorFits(parentNode, separatorIdx, newSeparator)
    }
}
