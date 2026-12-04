package index.btree

import config.IndexConfig
import exception.IndexException
import exception.catchCode
import index.btree.node.InternalNode
import index.btree.node.LeafNode
import index.btree.node.Node
import index.data.NodeSplitData
import index.data.SearchPosition
import index.serializer.PageIDSerializer
import io.github.oshai.kotlinlogging.KotlinLogging
import storageEngine.StorageManager
import storageEngine.page.PageLock
import storageEngine.page.SlottedPage
import util.EngineErrorDetail
import util.ErrorCode
import util.INVALID_PAGE_ID
import util.LockMode
import util.PageType
import java.util.Arrays
import java.util.EmptyStackException
import java.util.Stack
import kotlin.collections.ArrayDeque

val logger = KotlinLogging.logger {}

/**
 * Disk-based B+tree implementation, keyed off latch crabbing (see
 * `docs/index/btree-latch-crabbing.md`) for concurrency.
 *
 * Byte-only: every public method takes/returns already-serialized `ByteArray` keys and values. This
 * class knows nothing about columns, types, or ASC/DESC — that's entirely the caller's
 * responsibility (in practice, `IndexHandle`'s `keySerializer`/`valueSerializer`, called from
 * `database.Table`). See `docs/index/range-scan-design.md` for the byte-comparable encoding this
 * relies on.
 *
 * @property name Name of this index.
 * @property targetTable Name of the table this index belongs to (used only for error messages).
 * @property storageManager Provides the page fetch/allocate/delete operations this tree's nodes are
 *   built on.
 * @property indexConfig Index/page sizing configuration (e.g. `maxKeys`, `pageSize`).
 * @property rootPageId Page id of the current root node, or [INVALID_PAGE_ID] for an empty tree.
 *   Mutated in place as splits/root-shrinks change the root; see [changeRootPageId].
 * @property onRootChanged Callback invoked whenever [rootPageId] changes, so the owner (typically
 *   `CatalogManager`) can persist the new root id.
 * @constructor Wraps an existing (possibly empty) tree rooted at [rootPageId]; does not create any
 *   pages itself.
 */
class BTree(
    val name: String,
    val targetTable: String,
    private val storageManager: StorageManager,
    private val indexConfig: IndexConfig,
    // Volatile: one BTree per index is shared by every Table on it (#90), so other threads read the root changes.
    @Volatile private var rootPageId: Long,
    private val onRootChanged: ((Long) -> Unit)? = null,
) {
    companion object {
        private val pageIDSerializer: PageIDSerializer = PageIDSerializer()
    }

    /**
     * Insert the provided key and value into the B+tree.
     * - Find the place to insert.
     * - Insert the key and value.
     * - Split the node at overflow.
     *
     * A split never waits for the leaf's right neighbour while holding other pages (#84): if it's latched by someone
     * else, every lock is released, the insert waits until that page is free, and starts over (#88).
     *
     * @param key Already-serialized key bytes (the caller — [database.Table] via an `IndexHandle`'s
     *   `keySerializer` — owns domain <-> byte conversion; this class is byte-only).
     * @param value Already-serialized value bytes.
     * @see split
     */
    fun insert(key: ByteArray, value: ByteArray) {
        while (true) {
            try {
                insertOnce(key, value)
                return
            } catch (busy: SiblingBusyException) {
                waitUntilFree(busy.pageId)
            }
        }
    }

    /**
     * Blocks until whoever latched [pageId] lets go, then lets go too - only safe because the caller holds nothing
     * (#88): a waiting thread that holds no latch can't be part of a deadlock. The page itself isn't used: the caller
     * starts over from the root, since the tree may have changed in the meantime.
     *
     * A Cursor keeps its leaf latched between `step()` calls, so this can last as long as the reader takes - which is
     * why it waits instead of spinning against a retry limit.
     */
    private fun waitUntilFree(pageId: Long) {
        // The page may have been freed (merged away) meanwhile: then there's nothing left to wait for. Freed pages keep
        // their node type for now, so this only matters once #90 marks them EMPTY.
        catchCode(ErrorCode.INVALID_PAGE_TYPE, onCaught = { }) {
            storageManager.fetchPage(pageId, LockMode.WRITE).close()
        }
    }

    /** One attempt at [insert], on fresh locks; throws [SiblingBusyException] if a split has to give up. */
    private fun insertOnce(key: ByteArray, value: ByteArray) {
        val traceNode: Stack<Triple<Long, Int, PageLock>> = Stack<Triple<Long, Int, PageLock>>()
        LockManager(LockMode.WRITE).use { lockManager ->
            if (rootPageId != INVALID_PAGE_ID) {
                val (leafNodePageId, _, _) =
                    searchLeafNode(
                        key,
                        value,
                        traceNode,
                        lockManager,
                        BTreeOptMode.INSERT,
                    )
                val writeLock = storageManager.fetchPage(leafNodePageId, lockManager.lockMode)
                lockManager.push(writeLock)
                writeLock.asWriteView { buffer ->
                    val page = SlottedPage(indexConfig, leafNodePageId, buffer)
                    val node = Node.from(indexConfig, page)
                    checkOverflowAndSplitFirst(node, page, key, value, lockManager, traceNode)
                }
            } else {
                val writeLock = storageManager.newPage(PageType.LEAF_NODE, lockManager.lockMode)
                changeRootPageId(writeLock.pageId)
                lockManager.push(writeLock)

                writeLock.asWriteView { buffer ->
                    val newPage = SlottedPage(indexConfig, rootPageId, buffer)
                    val newNode = LeafNode(indexConfig, newPage)
                    newNode.insertAt(0, key, value)
                }
            }
        }
    }

    /**
     * Delete certain key.
     *
     * If the key not exist, do nothing.
     *
     * If underflow, re-balance tree by [handleUnderflow]
     * - Underflow condition: keySize < maxKeys / 2
     *
     * @param key Already-serialized key bytes.
     * @see handleUnderflow
     * @see Node.isUnderflow
     */
    fun delete(key: ByteArray) {
        val traceNode: Stack<Triple<Long, Int, PageLock>> = Stack<Triple<Long, Int, PageLock>>()
        LockManager(LockMode.WRITE).use { lockManager ->
            val (leafNodePageId, keyIdx, isExist) =
                searchLeafNode(
                    key,
                    null,
                    traceNode,
                    lockManager,
                    BTreeOptMode.DELETE,
                )
            if (isExist) {
                var isUnderflow = false
                val leafLock = lockManager.last
                if (leafNodePageId != leafLock.pageId) {
                    throw IndexException(
                        ErrorCode.INVALID_TRACE_OBJECT,
                        EngineErrorDetail(
                            pageId = leafNodePageId,
                            reason =
                            "The provided trace object does not match the most recently pushed lock in the latch queue.",
                        ),
                    )
                }
                leafLock.asWriteView { buffer ->
                    val page = SlottedPage(indexConfig, leafNodePageId, buffer)
                    val node = Node.from(indexConfig, page)
                    node.deleteData(keyIdx)
                    isUnderflow = checkUnderflow(node, leafNodePageId)
                    // When the first key of a leaf is deleted, the ancestor separator that points
                    // to this subtree becomes stale. Propagate the new first key upward.
                    // (Underflow case: handleUnderflow may overwrite this with the correct value.)
                    if (keyIdx == 0 && node.keyCount > 0) {
                        val newFirstKey = page.getData(0).first
                        propagateSeparatorUpdate(traceNode, newFirstKey, lockManager)
                    }
                }
                if (isUnderflow) {
                    handleUnderflow(traceNode, lockManager)
                }
            }
        }
    }

    /**
     * Update the key and value stored at [key]. If [newKey] differs from [key] (a key-column
     * change, not just a value-column change), the entry is moved to its new sort position;
     * otherwise the value is replaced in place (splitting first if the new value overflows).
     *
     * If [key] does not exist, do nothing.
     *
     * @param key Already-serialized bytes of the existing key to find.
     * @param newKey Already-serialized bytes of the key to replace it with (same as [key] for a
     *   value-only update).
     * @param newValue Already-serialized bytes of the new value.
     */
    fun update(key: ByteArray, newKey: ByteArray, newValue: ByteArray) {
        val traceNode: Stack<Triple<Long, Int, PageLock>> = Stack()
        LockManager(LockMode.WRITE).use { lockManager ->
            val (leafNodePageId, keyIdx, isExist) =
                searchLeafNode(
                    key,
                    newValue,
                    traceNode,
                    lockManager,
                    BTreeOptMode.UPDATE,
                )
            val isSameKey = key.contentEquals(newKey)
            var searchAnotherPage = false
            var isUnderflow = false
            if (isExist) {
                val leafLock = lockManager.last
                if (leafNodePageId != leafLock.pageId) {
                    throw IndexException(
                        ErrorCode.INVALID_TRACE_OBJECT,
                        EngineErrorDetail(
                            pageId = leafNodePageId,
                            reason =
                            "The provided trace object does not match the most recently pushed lock in the latch queue.",
                        ),
                    )
                }
                // Both checkOverflowAndSplitFirst calls below can split, and a split can give up (#84). deleteData has
                // removed the old entry by then, so re-running update would no longer find the key: finish the way a
                // key move does instead (see searchAnotherPage below) - every lock is already released.
                try {
                    leafLock.asWriteView { buffer ->
                        val page = SlottedPage(indexConfig, leafNodePageId, buffer)
                        val node = Node.from(indexConfig, page)
                        page.deleteData(keyIdx)
                        if (isSameKey) {
                            checkOverflowAndSplitFirst(node, page, newKey, newValue, lockManager, traceNode)
                        } else {
                            if (keyIdx == 0 && node.keyCount > 0) {
                                val newFirstKey = page.getData(0).first
                                propagateSeparatorUpdate(traceNode, newFirstKey, lockManager)
                            }
                            val insertSlot = node.search(newKey).first
                            if (0 < insertSlot && insertSlot < node.keyCount - 1) {
                                checkOverflowAndSplitFirst(
                                    node,
                                    page,
                                    newKey,
                                    newValue,
                                    lockManager,
                                    traceNode,
                                )
                            } else {
                                isUnderflow = checkUnderflow(node, leafNodePageId)
                                searchAnotherPage = true
                            }
                        }
                    }
                } catch (busy: SiblingBusyException) {
                    traceNode.clear()
                    waitUntilFree(busy.pageId)
                    insert(newKey, newValue)
                    return
                }
                if (searchAnotherPage) {
                    if (isUnderflow) handleUnderflow(traceNode, lockManager)
                    traceNode.clear()
                    lockManager.close()
                    insert(newKey, newValue)
                    return
                }
            }
        }
    }

    /**
     * Point lookup: the value stored at exactly [key], or null if [key] doesn't exist (or the tree
     * is empty).
     *
     * For a range/prefix scan instead of an exact match, use the other `search` overload that takes
     * a `direction` and returns a [Cursor].
     *
     * @param key Already-serialized key bytes.
     */
    fun search(key: ByteArray): ByteArray? {
        if (rootPageId == INVALID_PAGE_ID) return null
        val traceNode: Stack<Triple<Long, Int, PageLock>> = Stack<Triple<Long, Int, PageLock>>()
        val lockManager = LockManager(LockMode.READ)
        val (leafNodePageId, keyIdx, isExist) =
            searchLeafNode(key, null, traceNode, lockManager, BTreeOptMode.SELECT)
        // The leaf's lock was already fetched and pushed by searchLeafNode above - just reuse it,
        val lock = lockManager.last
        val value: ByteArray? = lock.asReadView { buffer ->
            val currentPage = SlottedPage(indexConfig, leafNodePageId, buffer)
            val node = Node.from(indexConfig, currentPage)
            if (node.isSafeNode(BTreeOptMode.SELECT)) lockManager.releaseAncestor(lock)
            if (isExist) currentPage.getData(keyIdx).second else null
        }
        lockManager.close()
        traceNode.clear()
        return value
    }

    /**
     * Opens a range/prefix scan: a [Cursor] positioned just before the first entry the walk should
     * yield in [direction], or null if the tree is empty or the bound rules out every entry. The
     * actual seek position is computed by [findSearchPosition] — see its doc for how
     * [key]/[boundGiven] map to "no bound", "bound past the tree's edge", and the normal case.
     *
     * This method only opens the walk; it doesn't know where the caller wants to stop. The returned
     * [Cursor] must be driven with `.use { }` and [Cursor.step] — see [Cursor]'s doc.
     *
     * @param key The boundary this scan direction starts from, already built by the caller
     *   ([database.Table]) via `serialize`/`serializeUpper` per its own inclusive/exclusive rule —
     *   or null (see [boundGiven]/[findSearchPosition]).
     * @param direction Which way the resulting [Cursor] walks.
     * @param boundGiven Whether the caller had an actual domain-level bound for this direction at
     *   all (false = no WHERE condition on that side — scan from the tree's own edge).
     */
    fun search(key: ByteArray?, direction: ScanDirection, boundGiven: Boolean): Cursor? {
        if (rootPageId == INVALID_PAGE_ID) return null
        val traceNode: Stack<Triple<Long, Int, PageLock>> = Stack<Triple<Long, Int, PageLock>>()
        val lockManager = LockManager(LockMode.READ)
        val searchPosition =
            findSearchPosition(key, boundGiven, direction, lockManager, traceNode) ?: return null
        return Cursor(lockManager, searchPosition, direction, storageManager, indexConfig)
    }

    /**
     * Traverse all the leaf nodes from left to right and return key, value of leaf node.
     *
     * @return Key, Value of the leaf node.
     * @see findLeftMostLeafPageId
     */
    fun traverse(): List<Pair<ByteArray, ByteArray>> {
        val result = mutableListOf<Pair<ByteArray, ByteArray>>()
        val lockManager = LockManager(LockMode.READ)
        var leafNodePageIdCursor: Long? = findLeftMostLeafPageId(lockManager) ?: return emptyList()
        lockManager.push(storageManager.fetchPage(leafNodePageIdCursor!!, LockMode.READ))
        while (true) {
            val currentLock = lockManager.last
            var isSafeToUnlockAncestor = false
            val nextLeafNodePageId = currentLock.asReadView { buffer ->
                val page = SlottedPage(indexConfig, leafNodePageIdCursor!!, buffer)
                val currentNode = Node.from(indexConfig, page)
                isSafeToUnlockAncestor = currentNode.isSafeNode(BTreeOptMode.SELECT)
                val keys = currentNode.keyView
                val values = currentNode.valueView
                for (idx in keys.indices) {
                    val key = keys[idx]
                    val value = values[idx]
                    result += key to value
                }
                page.rightSiblingPageId
            }
            if (isSafeToUnlockAncestor) lockManager.releaseAncestor(currentLock)
            currentLock.close()
            if (nextLeafNodePageId == INVALID_PAGE_ID) break
            val nextLock = storageManager.fetchPage(nextLeafNodePageId, LockMode.READ)
            lockManager.push(nextLock)
            leafNodePageIdCursor = nextLeafNodePageId
        }
        lockManager.close()
        return result
    }

    /**
     * Frees every page in this tree back to the free list (issue #50: DROP TABLE/INDEX). Unlike
     * delete(key), doesn't maintain any B+Tree invariant since the whole structure is being
     * discarded - a single post-order walk (children freed before their parent, so a page's child
     * pointers are always read before that page itself is gone), O(page count) not O(key count).
     *
     * No WAL yet, so this isn't crash-atomic: a failure mid-walk can leave this one tree with some
     * pages freed and some not - the same class of risk every other multi-page BTree mutation
     * (split/merge) already has. A real fix needs WAL, tracked separately.
     *
     * Callers must ensure no concurrent reader/writer is using this tree - destroy bypasses latch
     * crabbing entirely.
     */
    fun destroy() {
        if (rootPageId == INVALID_PAGE_ID) return
        destroySubtree(rootPageId)
        changeRootPageId(INVALID_PAGE_ID)
    }

    private fun checkOverflowAndSplitFirst(
        node: Node,
        page: SlottedPage,
        key: ByteArray,
        value: ByteArray,
        lockManager: LockManager,
        traceNode: Stack<Triple<Long, Int, PageLock>>,
    ) {
        if (node.wouldOverflow(key, value)) {
            val separatorKey = page.getData(node.promotionKeyIdx() + 1).first
            try {
                val currentLockSize = lockManager.size
                split(traceNode, lockManager)
                if (Arrays.compareUnsigned(key, separatorKey) >= 0) {
                    val rightLeafPageLock = lockManager.at(currentLockSize)
                    rightLeafPageLock.asWriteView { rightLeafBuffer ->
                        val rightPage =
                            SlottedPage(indexConfig, rightLeafPageLock.pageId, rightLeafBuffer)
                        val rightNode = Node.from(indexConfig, rightPage) as LeafNode
                        rightNode.insert(key, value)
                    }
                } else {
                    node.insert(key, value)
                }
            } catch (e: Exception) {
                lockManager.close()
                throw e
            }
        } else {
            node.insert(key, value)
        }
    }

    private fun checkUnderflow(node: Node, leafNodePageId: Long): Boolean =
        node.isUnderflow && (leafNodePageId != rootPageId || node.keyCount == 0)

    /**
     * After deleting the first key of a leaf (no underflow), walk up the traceNode stack and update
     * the first ancestor separator that points to the leaf's subtree as a non-leftmost child. This
     * keeps the strict B+tree separator invariant: `sep.at(i) == leftmostLeafFirstKey(child[i+1])`
     */
    private fun propagateSeparatorUpdate(
        traceNode: Stack<Triple<Long, Int, PageLock>>,
        newFirstKey: ByteArray,
        lockManager: LockManager,
    ) {
        val stackList = traceNode.toList()
        for (i in stackList.size - 1 downTo 1) {
            val childIdx = stackList[i].second
            if (childIdx > 0) {
                val parentTrace = stackList[i - 1]
                val lock =
                    if (parentTrace.third.isWriteLocked) {
                        parentTrace.third
                    } else {
                        val refetchedLock =
                            storageManager.fetchPage(parentTrace.first, LockMode.WRITE)
                        lockManager.push(refetchedLock)
                        refetchedLock
                    }
                lock.asWriteView { parentBuffer ->
                    val parentPage = SlottedPage(indexConfig, parentTrace.first, parentBuffer)
                    val parentNode = Node.from(indexConfig, parentPage) as InternalNode
                    parentNode.updateKey(childIdx - 1, newFirstKey)
                }
                return
            }
        }
    }

    /**
     * Handle underflow by following steps.
     *
     * Redistribution
     *
     * @see LeafNode.redistribute
     * @see InternalNode.redistribute
     *     - The minimum key of the right node became a new separate key.
     *
     * Merge
     *
     * @see LeafNode.merge
     * @see InternalNode.merge
     *     - The right node will be merged into the left node.
     *
     * Should rebalance continuously to the root node.
     *
     * Siblings (and a merged leaf's new right neighbour) are only tried, never waited for (#84): a busy one is
     * treated as absent. If no sibling can be used, rebalancing stops at this level and the node stays underflowed.
     */
    private fun handleUnderflow(traceNode: Stack<Triple<Long, Int, PageLock>>, lockManager: LockManager) {
        var currentTrace = traceNode.pop()

        var currentPageId: Long = currentTrace.first
        var keyIdx: Int = currentTrace.second
        var currentLock: PageLock = currentTrace.third
        var isRoot: Boolean = traceNode.isEmpty()
        var isUnderflow = true

        while (!isRoot && isUnderflow) {
            val nextTrace = traceNode.peek()
            val parentLock =
                if (nextTrace.third.isWriteLocked) {
                    nextTrace.third
                } else {
                    val refetchedLock = storageManager.fetchPage(nextTrace.first, LockMode.WRITE)
                    lockManager.push(refetchedLock)
                    refetchedLock
                }
            var isDone = false
            // No sibling could be used - busy (#84) or too big to merge with (#89): nothing changed in the parent, so
            // stop here and leave this node underflowed - still a valid tree, and the next delete that lands here
            // tries again.
            var gaveUp = false
            var skippedSibling = false

            currentLock.asWriteView { currentBuffer ->
                val currentPage = SlottedPage(indexConfig, currentPageId, currentBuffer)
                val currentNode = Node.from(indexConfig, currentPage)
                isUnderflow = currentNode.isUnderflow

                if (isUnderflow) {
                    parentLock.asWriteView { parentBuffer ->
                        val parentPage = SlottedPage(indexConfig, nextTrace.first, parentBuffer)
                        val parentNode = Node.from(indexConfig, parentPage) as InternalNode
                        val leftSiblingPageId = catchCode(ErrorCode.SLOT_OUT_OF_BOUND, onCaught = { null }) {
                            parentNode.childPageId(keyIdx - 1)
                        }
                        val rightSiblingPageId = catchCode(ErrorCode.SLOT_OUT_OF_BOUND, onCaught = { null }) {
                            parentNode.childPageId(keyIdx + 1)
                        }
                        val siblingPageIds = listOf(leftSiblingPageId, rightSiblingPageId)
                        val siblingLocks = mutableListOf<PageLock>()
                        for (siblingId in siblingPageIds) {
                            if (siblingId != null && !isDone) {
                                // Never wait for a sibling while holding this node (#84): a busy one is one we don't have.
                                val siblingLock = storageManager.tryFetchPage(siblingId, lockManager.lockMode) ?: run {
                                    skippedSibling = true
                                    continue
                                }
                                lockManager.push(siblingLock)
                                siblingLocks.add(siblingLock)
                                siblingLock.asWriteView { siblingBuffer ->
                                    val siblingPage = SlottedPage(indexConfig, siblingId, siblingBuffer)
                                    val siblingNode = Node.from(indexConfig, siblingPage)
                                    if (siblingNode.hasSurplusKey) {
                                        currentNode.redistribute(siblingNode, parentNode, keyIdx)
                                        isDone = true
                                    }
                                }
                            }
                        }
                        var isMerged = false
                        if (!isDone) {
                            /*
                             * Handle deleting the right node after a merge.
                             * For a leaf node, sibling relinking is also needed.
                             * */
                            siblings@ for (siblingLock in siblingLocks) {
                                if (!isMerged) {
                                    siblingLock.asWriteView { siblingBuffer ->
                                        val siblingPage =
                                            SlottedPage(
                                                indexConfig,
                                                siblingLock.pageId,
                                                siblingBuffer,
                                            )
                                        val siblingNode = Node.from(indexConfig, siblingPage)
                                        // A leaf merge deletes the right one of the pair, and the leaf after it has to
                                        // point back at the survivor (#78). Taken before merge() changes anything.
                                        val newRightPageId =
                                            if (siblingNode.pageId == rightSiblingPageId) {
                                                siblingPage.rightSiblingPageId
                                            } else {
                                                currentNode.page.rightSiblingPageId
                                            }
                                        val needsNewRight = siblingNode.isLeaf && newRightPageId != INVALID_PAGE_ID
                                        val fits = currentNode.fitsInOnePageWith(siblingNode, parentNode, keyIdx)
                                        val newRightLock =
                                            if (fits && needsNewRight) {
                                                storageManager.tryFetchPage(newRightPageId, lockManager.lockMode)
                                            } else {
                                                null
                                            }
                                        // Too big for one page (#89), or the leaf after the pair is busy (#84): try
                                        // the other sibling instead.
                                        if (!fits || (needsNewRight && newRightLock == null)) {
                                            skippedSibling = true
                                            continue@siblings
                                        }
                                        newRightLock?.let { lockManager.push(it) }
                                        val (leftPageId, rightPageId) =
                                            currentNode.merge(siblingNode, parentNode, keyIdx)
                                        // A leaf merge only repoints left.right; the leaf after the deleted one
                                        // still points back at it, so repoint its left link too (#78).
                                        val leftNode =
                                            if (leftPageId == currentLock.pageId) currentNode else siblingNode
                                        if (leftNode is LeafNode && newRightLock != null) {
                                            newRightLock.asWriteView { newRightBuffer ->
                                                val newRightPage =
                                                    SlottedPage(indexConfig, newRightPageId, newRightBuffer)
                                                val newRightNode = Node.from(indexConfig, newRightPage) as LeafNode
                                                leftNode.linkNewRightNode(newRightNode)
                                            }
                                        }
                                        isMerged = true
                                        val victimPageLock: PageLock =
                                            if (rightPageId == currentLock.pageId) {
                                                currentLock
                                            } else {
                                                siblingLock
                                            }
                                        lockManager.closeAndRemoveLock(victimPageLock)
                                        storageManager.deletePage(rightPageId)
                                    }
                                }
                            }
                        }
                        // Only a sibling we couldn't use stops here. With no sibling at all (the parent has a single
                        // child), the parent is what needs rebalancing, so carry on up (#88).
                        if (!isDone && !isMerged && skippedSibling) gaveUp = true
                    }
                }
            }
            if (isDone || gaveUp) break
            currentTrace = traceNode.pop()
            currentPageId = currentTrace.first
            keyIdx = currentTrace.second
            isRoot = traceNode.isEmpty()
            currentLock = parentLock
        }

        if (isRoot) {
            var needChangeRoot = false
            var newRootId: Long? = null
            currentLock.asReadView { buffer ->
                val page = SlottedPage(indexConfig, currentPageId, buffer)
                val node = Node.from(indexConfig, page)
                when {
                    node is InternalNode && node.keyCount == 0 -> {
                        newRootId = node.childPageId(0)
                        needChangeRoot = true
                    }

                    node.isLeaf && node.keyCount == 0 -> {
                        newRootId = INVALID_PAGE_ID
                        needChangeRoot = true
                    }
                }
            }
            if (needChangeRoot && newRootId != null) {
                changeRootPageId(newRootId)
                lockManager.closeAndRemoveLock(currentLock)
                storageManager.deletePage(currentPageId)
                // NOTE: this used to be a TODO to persist the tree's metadata (rootPageId) to
                // disk — already handled by changeRootPageId's onRootChanged callback, which
                // catalog-registered indexes wire up to MetaPageManager/CatalogManager (see
                // BUG-034 in history/bugs/).
            }
        }
    }

    /**
     * Split the node so that the B+tree remains balanced.
     *
     * - Split the node using search history.
     * - Rearrange a linked list at the leaf node.
     * - Root node split means additional height to the B+tree.
     * - Clear the search history after the insert.
     *
     * @see LeafNode.split
     * @see InternalNode.split
     */
    private fun split(traceNode: Stack<Triple<Long, Int, PageLock>>, lockManager: LockManager) {
        var continueLoop = true
        while (traceNode.isNotEmpty() && continueLoop) {
            val (currentPageId, currentSlotIdx, currentPageLock) =
                try {
                    traceNode.pop()
                } catch (e: EmptyStackException) {
                    throw IndexException(
                        ErrorCode.INVALID_TRACE_STACK,
                        EngineErrorDetail(
                            reason =
                            "Unexpected node trace data invalid. IndexName: $name TargetTableName: $targetTable",
                        ),
                        e,
                    )
                }
            var newPageId: Long = INVALID_PAGE_ID
            if (currentPageLock.pageId != currentPageId) {
                throw IndexException(
                    ErrorCode.INVALID_TRACE_OBJECT,
                    EngineErrorDetail(
                        pageId = currentPageId,
                        reason =
                        "The provided trace object does not match the most recently pushed lock in the latch queue.",
                    ),
                )
            }

            currentPageLock.asWriteView { buffer ->
                val page = SlottedPage(indexConfig, currentPageId, buffer)
                val node = Node.from(indexConfig, page)

                // InternalNode: only split if it actually overflowed after receiving the promotion
                // key
                if (node is InternalNode && !node.isOverflow) {
                    continueLoop = false
                    return@asWriteView
                }

                val nodeSplitData =
                    when (node) {
                        is LeafNode -> {
                            // The new leaf goes between node and its old right neighbour, whose left link has to
                            // move to the new leaf too (#78). Waiting for it while holding node deadlocks with a
                            // backward Cursor (#84), so it's only tried - before anything changes, so giving up
                            // leaves nothing to undo.
                            val oldSiblingPageId = node.next
                            val oldSiblingLock =
                                if (oldSiblingPageId == INVALID_PAGE_ID) {
                                    null
                                } else {
                                    storageManager.tryFetchPage(oldSiblingPageId, lockManager.lockMode)
                                        ?: throw SiblingBusyException(oldSiblingPageId)
                                }
                            val nodeSplitData: NodeSplitData
                            val newLock =
                                try {
                                    nodeSplitData = node.split()
                                    storageManager.newPage(PageType.LEAF_NODE, lockManager.lockMode)
                                } catch (e: Exception) {
                                    oldSiblingLock?.close() // not pushed yet, so nothing else would release it
                                    throw e
                                }
                            // Pushed first: checkOverflowAndSplitFirst reads the new leaf's lock at this position.
                            lockManager.push(newLock)
                            oldSiblingLock?.let { lockManager.push(it) }
                            newLock.asWriteView { newBuffer ->
                                newPageId = newLock.pageId
                                val newPage = SlottedPage(indexConfig, newPageId, newBuffer)
                                val newNode = Node.from(indexConfig, newPage) as LeafNode
                                newNode.appendAllData(
                                    nodeSplitData.splitKeys,
                                    nodeSplitData.splitValues,
                                )
                                if (oldSiblingLock == null) {
                                    node.linkNewSiblingNode(newNode, null)
                                } else {
                                    oldSiblingLock.asWriteView { buffer ->
                                        val oldSiblingPage = SlottedPage(indexConfig, oldSiblingPageId, buffer)
                                        val oldSiblingNode = Node.from(indexConfig, oldSiblingPage) as LeafNode
                                        node.linkNewSiblingNode(newNode, oldSiblingNode)
                                    }
                                }
                                nodeSplitData
                            }
                        }

                        is InternalNode -> {
                            val nodeSplitData = node.split()
                            val newLock =
                                storageManager.newPage(PageType.INTERNAL_NODE, lockManager.lockMode)
                            lockManager.push(newLock)
                            newLock.asWriteView { newBuffer ->
                                newPageId = newLock.pageId
                                val newPage = SlottedPage(indexConfig, newPageId, newBuffer)
                                val newNode = Node.from(indexConfig, newPage) as InternalNode
                                newPage.leftMostChildPageId = nodeSplitData.leftMostChildPageId
                                newNode.appendAllData(
                                    nodeSplitData.splitKeys,
                                    nodeSplitData.splitValues,
                                )
                                nodeSplitData
                            }
                        }

                        else -> {
                            throw IndexException(
                                ErrorCode.INVALID_NODE_TYPE,
                                EngineErrorDetail(
                                    pageType = node.page.type,
                                    reason = "Invalid node type",
                                ),
                            )
                        }
                    }
                if (traceNode.isEmpty()) {
                    val newLock = storageManager.newPage(PageType.INTERNAL_NODE, LockMode.WRITE)
                    lockManager.push(newLock)
                    newLock.asWriteView { newBuffer ->
                        val newRootPageId = newLock.pageId
                        val newRootPage = SlottedPage(indexConfig, newRootPageId, newBuffer)
                        val newRootNode = Node.from(indexConfig, newRootPage) as InternalNode
                        newRootPage.leftMostChildPageId = currentPageId
                        newRootNode.insert(
                            nodeSplitData.promotionKey,
                            pageIDSerializer.serialize(newPageId),
                        )
                        changeRootPageId(newRootPageId)
                    }
                } else {
                    val parentPageId = traceNode.peek().first
                    val rootPageLock = traceNode.peek().third
                    rootPageLock.asWriteView { rootBuffer ->
                        val parentPage = SlottedPage(indexConfig, parentPageId, rootBuffer)
                        val parentNode = Node.from(indexConfig, parentPage) as InternalNode
                        parentNode.insertAt(
                            currentSlotIdx,
                            nodeSplitData.promotionKey,
                            pageIDSerializer.serialize(newPageId),
                        )
                    }
                }
            }
        }
    }

    /**
     * Find leaf node using provided [key].
     *
     *       Key1   Key2   Key3
     *    P1     P2     P3     P4
     *
     * - ParentKey < All keys from the left subtree.
     * - ParentKey <= All keys from the right subtree.
     * - Find the key which is greater than provided key within key 1-3 and go down to left subtree
     *   of that key.
     * - Save the search path for future use.
     * - P1 < Key1
     * - Key1 <= P2 < Key2
     * - Key2 <= P3 < Key3
     * - Key3 <= P4
     *
     * Example
     *
     *        1      5     10
     *    P1     P2     P3     P4
     *
     * - Searching for 3, go P2.
     * - Searching for 5, go P3.
     *
     * @param key Key to find leaf node
     * @param lowerBound For a range-scan seek: descend and land on the *first* slot `>=` [key]
     *   ([Node.lowerBound]) instead of the slot [Node.search] finds. The two differ only when [key]
     *   is stored more than once (a non-unique index): equal separators then send the search left,
     *   and the leaf index is the first duplicate, not whichever one a binary search hit (#77).
     *   Insert/delete keep the default, since they only need *a* place for [key].
     * @see Node.search
     * @see Node.lowerBound
     */
    private fun searchLeafNode(
        key: ByteArray,
        value: ByteArray?,
        traceNode: Stack<Triple<Long, Int, PageLock>>,
        lockManager: LockManager,
        operationMode: BTreeOptMode,
        lowerBound: Boolean = false,
    ): Triple<Long, Int, Boolean> {
        if (rootPageId == INVALID_PAGE_ID) {
            throw IndexException(
                ErrorCode.EMPTY_TREE,
                EngineErrorDetail(
                    reason =
                    "Search function should be called when the tree is not empty. IndexName: $name TargetTableName: $targetTable",
                ),
            )
        }

        var pageIdCursor: Long = rootPageId
        val rootPageLock = storageManager.fetchPage(pageIdCursor, lockManager.lockMode)
        lockManager.push(rootPageLock)
        traceNode.push(Triple(rootPageId, -1, rootPageLock))
        while (true) {
            val currentLock = lockManager.last
            var isSafeToUnlockAncestor = false
            currentLock.asReadView { buffer ->
                val currentPage = SlottedPage(indexConfig, pageIdCursor, buffer)
                val currentNode = Node.from(indexConfig, currentPage)
                if (currentNode.isSafeNode(operationMode, key, value)) isSafeToUnlockAncestor = true

                if (currentNode.isLeaf) {
                    if (lowerBound) {
                        val idx = currentNode.lowerBound(key)
                        val isExist = idx < currentPage.recordCount && currentPage.getData(idx).first.contentEquals(key)
                        return Triple(pageIdCursor, idx, isExist)
                    }
                    val (searchIdx, isExist) = currentNode.search(key, true)
                    return Triple(pageIdCursor, searchIdx, isExist)
                } else {
                    val currentInternalNode = currentNode as InternalNode
                    val childIdx = if (lowerBound) currentNode.lowerBound(key) else currentNode.search(key).first
                    val nextPageId = currentInternalNode.childPageId(childIdx)
                    val nextLock = storageManager.fetchPage(nextPageId, lockManager.lockMode)
                    if (isSafeToUnlockAncestor) lockManager.releaseAncestor(currentLock)
                    lockManager.push(nextLock)
                    traceNode.push(Triple(nextPageId, childIdx, nextLock))
                    pageIdCursor = nextPageId
                }
            }
        }
    }

    /**
     * Find the left most leaf of the B+tree.
     *
     * @return The left most child of B+tree.
     */
    private fun findLeftMostLeafPageId(lockManager: LockManager): Long? =
        findExtremeLeafPageId(lockManager) { it.childPageId(0) }

    /**
     * Find the right most leaf of the B+tree.
     *
     * @return The right most child of B+tree.
     */
    private fun findRightMostLeafPageId(lockManager: LockManager): Long? =
        findExtremeLeafPageId(lockManager) { it.rightMostChildPageId }

    /**
     * Descend from the root to a leaf without comparing against any key, always following the child
     * that [selectChild] picks at each internal node — e.g. the left-most or right-most one. Used
     * when there's no key to seek by (e.g. no lower/upper bound), so [searchLeafNode]'s
     * comparison-based descent doesn't apply.
     *
     * @return The left/right-most leaf page id, or null if the tree is empty.
     */
    private fun findExtremeLeafPageId(lockManager: LockManager, selectChild: (InternalNode) -> Long): Long? {
        var pageIdCursor = if (rootPageId != INVALID_PAGE_ID) rootPageId else return null
        var isLeaf = false
        lockManager.push(storageManager.fetchPage(pageIdCursor, lockManager.lockMode))
        while (true) {
            val currentPageLock = lockManager.last
            var isSafeToUnlockAncestor = false
            val nextPageId = currentPageLock.asReadView { buffer ->
                val currentPage = SlottedPage(indexConfig, pageIdCursor, buffer)
                val currentNode = Node.from(indexConfig, currentPage)
                isSafeToUnlockAncestor = currentNode.isSafeNode(BTreeOptMode.SELECT)
                if (currentNode.isLeaf) {
                    isLeaf = true
                    pageIdCursor
                } else {
                    selectChild(currentNode as InternalNode)
                }
            }
            if (isSafeToUnlockAncestor) lockManager.releaseAncestor(currentPageLock)
            if (isLeaf) break
            val nextLock = storageManager.fetchPage(nextPageId, lockManager.lockMode)
            lockManager.push(nextLock)
            pageIdCursor = nextPageId
        }
        return pageIdCursor
    }

    private fun changeRootPageId(newRootPageId: Long) {
        rootPageId = newRootPageId
        onRootChanged?.invoke(newRootPageId)
    }

    /**
     * Computes the [SearchPosition] that the first [Cursor.step] will read, seeking off of
     * whichever bound this scan direction starts from (the lower bound for FORWARD, the upper bound
     * for BACKWARD).
     *
     * [key] is boundary bytes the caller (Table) has already built after resolving open vs. closed
     * on its own - inclusive calls `serialize`, exclusive calls `serializeUpper` - so this function
     * never knows which one produced it. There are three cases:
     *
     * - [boundGiven] is false: there's no condition at all on this direction's seek side (e.g. no
     *   WHERE clause on that column). With nothing to compare against, descend straight to the
     *   leftmost/rightmost leaf via [findExtremeLeafPageId].
     * - [key] is null: a condition existed, but `serializeUpper` couldn't produce a successor — the
     *   value's last column is DESC and exactly NULL, so that group already sits at the tree's
     *   physical right edge. For BACKWARD, that edge group *is* the seek target, so land on the
     *   rightmost leaf. For FORWARD, we were asked for something greater than the very end of the
     *   tree, which can't exist, so there's no result at all (null).
     * - Otherwise: [searchLeafNode] finds the first slot with key >= the given bytes (a plain
     *   lower-bound search). Because each direction's boundary bytes are already built to point at
     *   the right spot, FORWARD's result is the answer as-is, while BACKWARD's result points one
     *   slot past the last item we actually want - hence the `- 1`.
     */
    private fun findSearchPosition(
        key: ByteArray?,
        boundGiven: Boolean,
        direction: ScanDirection,
        lockManager: LockManager,
        traceNode: Stack<Triple<Long, Int, PageLock>>,
    ): SearchPosition? {
        if (!boundGiven) {
            // No condition on this direction's seek side — skip key comparison, go straight to
            // the tree's edge (leftmost/rightmost).
            val pageId =
                if (direction == ScanDirection.FORWARD) {
                    findLeftMostLeafPageId(lockManager)
                } else {
                    findRightMostLeafPageId(lockManager)
                }
            return pageId?.let { SearchPosition(it, null) }
        }
        if (key == null) {
            // serializeUpper couldn't produce a successor — that group is already the tree's
            // rightmost edge.
            if (direction == ScanDirection.BACKWARD) {
                // Upper-bound seek: the edge group itself is the seek target.
                val pageId = findRightMostLeafPageId(lockManager)
                return pageId?.let { SearchPosition(pageId, null) }
            } else {
                // Lower-bound seek (exclusive): nothing sorts past the tree's end, so no result.
                return null
            }
        }
        // First slot with key >= boundary (lower-bound), even when the boundary is stored many times.
        // FORWARD's result is already the answer; BACKWARD's result points one slot past it, hence the -1.
        val (pageId, keyIdx, _) =
            searchLeafNode(key, null, traceNode, lockManager, BTreeOptMode.SELECT, lowerBound = true)
        val idx = if (direction == ScanDirection.FORWARD) keyIdx else keyIdx - 1
        return SearchPosition(pageId, idx)
    }

    private fun destroySubtree(pageId: Long) {
        val lock = storageManager.fetchPage(pageId, LockMode.READ)
        val childPageIds = lock.asReadView { buffer ->
            val page = SlottedPage(indexConfig, pageId, buffer)
            val node = Node.from(indexConfig, page)
            if (node is InternalNode) {
                (0..node.keyCount).map { node.childPageId(it) }
            } else {
                emptyList()
            }
        }
        lock.close()
        childPageIds.forEach { destroySubtree(it) }
        storageManager.deletePage(pageId)
    }

    /** Print the tree with logger. Only for test. */
    fun printTree(format: (ByteArray) -> String) {
        data class QueueItem(
            val pageId: Long,
            val level: Int,
            val isLeaf: Boolean,
            val idx: Int,
            val pageLock: PageLock,
        )

        val startPageId = rootPageId
        val queue = ArrayDeque<QueueItem>()
        val lockManager = LockManager(LockMode.READ)
        val startLock = storageManager.fetchPage(startPageId, lockManager.lockMode)
        lockManager.push(startLock)
        val startNodeIsLeaf = startLock.asReadView { buffer ->
            val page = SlottedPage(indexConfig, startPageId, buffer)
            val node = Node.from(indexConfig, page)
            node.isLeaf
        }
        queue.addLast(QueueItem(startPageId, 0, startNodeIsLeaf, 0, startLock))
        var prevLevel = 0
        val viewBuilder = StringBuilder()
        while (queue.isNotEmpty()) {
            val item = queue.removeFirst()
            val (currentPageId, level, isLeaf, idx, currentLock) = item
            if (prevLevel != level) {
                viewBuilder.append("\n")
            }

            currentLock.asReadView { buffer ->
                val currentPage = SlottedPage(indexConfig, currentPageId, buffer)
                var currentNode = Node.from(indexConfig, currentPage)
                printNode(viewBuilder, currentNode, idx, format)
                if (!isLeaf) {
                    currentNode = currentNode as InternalNode
                    for (i in 0..<currentNode.keyCount + 1) {
                        val childNodePageId = currentNode.childPageId(i)
                        val childPageLock =
                            storageManager.fetchPage(childNodePageId, lockManager.lockMode)
                        lockManager.push(childPageLock)
                        val childIsLeaf = childPageLock.asReadView { childBuffer ->
                            val childPage = SlottedPage(indexConfig, childNodePageId, childBuffer)
                            val childNode = Node.from(indexConfig, childPage)
                            childNode.isLeaf
                        }
                        queue.addLast(
                            QueueItem(childNodePageId, level + 1, childIsLeaf, i, childPageLock),
                        )
                    }
                }
            }
            lockManager.closeAndRemoveLock(currentLock)
            prevLevel = level
        }
        lockManager.close()
        logger.info { "\n\n$viewBuilder\n\n" }
    }

    /** Print a single node. */
    private fun printNode(viewBuilder: StringBuilder, node: Node, idx: Int, format: (ByteArray) -> String) {
        val keys = node.keyView
        viewBuilder.append("   [${node.hashCode()}][$idx] ")

        for (i in keys.indices) {
            val key = keys[i]
            viewBuilder.append(format(key))
            viewBuilder.append(" ")
        }
    }
}

/**
 * A split gave up because the leaf's right neighbour is latched by someone else (#84) - typically a backward
 * [Cursor] that holds it while waiting for the leaf being split. Thrown before anything is changed; on its way out
 * `checkOverflowAndSplitFirst` releases every lock, so by the time [BTree.insert] catches it the operation can simply
 * start over. Never leaves [BTree].
 *
 * @property pageId The busy page: the catcher waits for it to be free before starting over (#88).
 */
private class SiblingBusyException(val pageId: Long) : RuntimeException("sibling leaf is busy; retry the operation") {
    // Thrown and caught on every contended split; the stack trace would never be looked at.
    override fun fillInStackTrace(): Throwable = this
}
