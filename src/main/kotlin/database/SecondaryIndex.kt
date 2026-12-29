package database

import index.btree.BTree
import schema.IndexHandle
import schema.Row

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
class SecondaryIndex(
    val layout: SecondaryIndexLayout,
    @Suppress("UnusedPrivateProperty") // #135 stub: used once the functions below are implemented
    private val btree: BTree,
) {
    /** Adds [row]'s entry (`Table.insertRow`'s write phase). No check: run [checkUnique] first. */
    @Suppress("UnusedParameter") // #135 stub
    fun insert(row: Row): Unit = TODO("#135: btree.insert with layout.entryOf(row)")

    /** Removes [row]'s entry by its key (`Table.deleteRow`). [row] must be the row as stored. */
    @Suppress("UnusedParameter") // #135 stub
    fun delete(row: Row): Unit = TODO("#135: btree.delete with layout.entryOf(row).key")

    /**
     * Moves the entry from [before] to [after] (`Table.updateRow`'s write phase):
     * - same key bytes: `btree.update(key, key, newValue)` in place - kept for #135, `TableTest` pins it (#124 may
     *   later skip it)
     * - different key bytes: `btree.delete(oldKey)`, then `btree.insert(newKey, newValue)`
     *
     * No check: run [checkUnique] first.
     */
    @Suppress("UnusedParameter") // #135 stub
    fun replace(before: Row, after: Row): Unit =
        TODO("#135: update in place when the key is unchanged, else delete + insert")

    /**
     * Rejects [changes] if any of them would give this (unique) index a key it already holds, or two of them the same
     * new key. Does nothing when the index isn't unique. Reads the tree, writes nothing. Rules, exactly as
     * `Table.insertRow` and `Table.checkUniqueness` apply them today:
     * - a change whose key bytes don't change (`before` != null) is skipped - the key still belongs to its own row
     * - otherwise the new key must not be in the tree, nor claimed by an earlier change in [changes]
     * - the tree is looked at as it is now, so a swap or shift of keys inside one batch is rejected too
     * - NULL key columns are encoded like any value, so a NULL clashes with a stored NULL
     *
     * @throws exception.TableException ([util.ErrorCode.UNIQUE_VIOLATION]) from [SecondaryIndexLayout.uniqueViolation].
     */
    @Suppress("UnusedParameter") // #135 stub
    fun checkUnique(changes: List<RowChange>): Unit =
        TODO("#135: skip unchanged keys, then require each new key to be new to claimedKeys and absent from btree")

    companion object {
        /** The secondary index [handle] of a table whose primary index is [primary]. */
        @Suppress("UnusedParameter") // #135 stub
        fun of(handle: IndexHandle, primary: IndexHandle): SecondaryIndex =
            TODO("#135: SecondaryIndex(SecondaryIndexLayout.of(handle, primary), handle.btree)")
    }
}
