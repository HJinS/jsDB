package database

import index.btree.BTree
import schema.IndexHandle
import schema.Row
import util.requireOrThrow
import java.nio.ByteBuffer

/**
 * One row's change as a unique check sees it: [before] is null for an INSERT, the row as stored for an UPDATE.
 * [after] is the row about to be written.
 */
data class RowChange(val before: Row?, val after: Row)

/**
 * #135: one secondary index of a table as `Table` writes to it - [layout] (what the entries look like) plus the
 * [btree] they live in. Every write and unique check `Table` does on a secondary index goes through here, so the
 * entry layout never leaks into `Table` again.
 *
 * Nothing here takes a lock or checks NOT NULL / the primary key; `Table` still does that, in the same order as today
 * (see `docs/database/index-entry.md`, "누가 누구를 부르나").
 */
class SecondaryIndex(val layout: SecondaryIndexLayout, private val btree: BTree) {
    /** Adds [row]'s entry (`Table.insertRow`'s write phase). No check: run [checkUnique] first. */
    fun insert(row: Row) {
        val entry = layout.entryOf(row)
        btree.insert(entry.key, entry.value)
    }

    /** Removes [row]'s entry by its key (`Table.deleteRow`). [row] must be the row as stored. */
    fun delete(row: Row) {
        val entry = layout.entryOf(row)
        btree.delete(entry.key)
    }

    /**
     * Moves the entry from [before] to [after] (`Table.updateRow`'s write phase):
     * - same key bytes: `btree.update(key, key, newValue)` in place - kept for #135, `TableTest` pins it (#124 may
     *   later skip it)
     * - different key bytes: `btree.delete(oldKey)`, then `btree.insert(newKey, newValue)`
     *
     * No check: run [checkUnique] first.
     */
    fun replace(before: Row, after: Row) {
        val beforeEntry = layout.entryOf(before)
        val afterEntry = layout.entryOf(after)
        if (beforeEntry.key.contentEquals(afterEntry.key)) {
            btree.update(beforeEntry.key, beforeEntry.key, afterEntry.value)
        } else {
            btree.delete(beforeEntry.key)
            btree.insert(afterEntry.key, afterEntry.value)
        }
    }

    /**
     * Rejects [changes] if any of them would give this (unique) index a key it already holds, or two of them the same
     * new key. Does nothing when the index isn't unique. Reads the tree, writes nothing. Rules (the same ones
     * `Table.insertRow` and the old `Table.checkUniqueness` applied before #135):
     * - a change whose key bytes don't change (`before` != null) is skipped - the key still belongs to its own row
     * - otherwise the new key must not be in the tree, nor claimed by an earlier change in [changes]
     * - the tree is looked at as it is now, so a swap or shift of keys inside one batch is rejected too
     * - NULL key columns are encoded like any value, so a NULL clashes with a stored NULL
     *
     * @throws exception.TableException ([util.ErrorCode.UNIQUE_VIOLATION]) from [SecondaryIndexLayout.uniqueViolation].
     */
    fun checkUnique(changes: List<RowChange>) {
        if (!layout.isUnique) return
        val claimedKeys = HashSet<ByteBuffer>()
        for ((before, after) in changes) {
            val afterEntry = layout.entryOf(after)
            if (before != null && layout.entryOf(before).key.contentEquals(afterEntry.key)) continue
            requireOrThrow(
                claimedKeys.add(ByteBuffer.wrap(afterEntry.key)) &&
                    btree.search(afterEntry.key) == null,
            ) {
                layout.uniqueViolation()
            }
        }
    }

    companion object {
        /** The secondary index [handle] of a table whose primary index is [primary]. */
        fun of(handle: IndexHandle, primary: IndexHandle): SecondaryIndex =
            SecondaryIndex(SecondaryIndexLayout.of(handle, primary), handle.btree)
    }
}
