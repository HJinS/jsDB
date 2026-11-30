package database

import index.btree.BTree
import java.util.concurrent.ConcurrentHashMap

/**
 * What a [DataBase] keeps in memory about its tables and indexes so that every [Table] handed out for the same table
 * agrees on them (#90). The catalog on disk stays the source of truth for what exists; an entry missing here only
 * means nothing has asked for it yet in this run - after a reopen everything starts empty.
 *
 * - One [BTree] per index, keyed by index id (never reused, unlike names): the tree holds the root page id, so two
 *   BTree objects for one index would each follow their own root.
 * - A schema version per table, keyed by table id: DDL bumps it, DROP TABLE removes it. A [Table] compares it with the
 *   version of the schema it holds before every operation.
 *
 * Lookups run under the database's read lock, so several threads can create the same entry at once - hence
 * [ConcurrentHashMap] and its atomic `computeIfAbsent`. Every other change happens under the write lock.
 */
class SchemaRegistry {
    private val btreesByIndexId = ConcurrentHashMap<Long, BTree>()
    private val versionsByTableId = ConcurrentHashMap<Long, Long>()

    /** The shared tree for [indexId], built by [create] the first time anyone asks for it. */
    fun btree(indexId: Long, create: () -> BTree): BTree = btreesByIndexId.computeIfAbsent(indexId) { create() }

    /** Registers the tree `createIndex` just built, so the next lookup gets this one instead of building another. */
    fun registerBTree(indexId: Long, btree: BTree) {
        btreesByIndexId[indexId] = btree
    }

    fun forgetIndex(indexId: Long) {
        btreesByIndexId.remove(indexId)
    }

    /** The table's current schema version, or null once it's been dropped. */
    fun version(tableId: Long): Long? = versionsByTableId[tableId]

    /** The table's current schema version, starting it at 0 if this run hasn't seen the table yet. */
    fun versionOrStart(tableId: Long): Long = versionsByTableId.computeIfAbsent(tableId) { 0L }

    /** Called by every DDL that changes the table's indexes or columns. */
    fun bumpVersion(tableId: Long) {
        versionsByTableId.merge(tableId, 1L, Long::plus)
    }

    /** DROP TABLE: from now on [version] says the table is gone. */
    fun forgetTable(tableId: Long) {
        versionsByTableId.remove(tableId)
    }
}
