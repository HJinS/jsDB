package database

import exception.TableException
import index.serializer.KeySerializer
import index.serializer.ValueSerializer
import schema.IndexHandle
import schema.Row
import util.EntityType

/**
 * One record of a secondary index's BTree, already in bytes: [key] is what the tree sorts by, [value] is what it
 * stores next to it. Arrays compare by reference, so compare entries with `contentEquals` on each field.
 */
class IndexEntry(val key: ByteArray, val value: ByteArray)

/**
 * #135: the one place that knows what a secondary index's entries look like - which bytes the key is, what goes into
 * the value, how to get the primary key back out, and when two rows' keys clash on a unique index. It never touches a
 * BTree: [DataBase.createIndex] uses it to build (and check) the backfill before the index's BTree exists. Reads and
 * writes against a live tree go through [SecondaryIndex].
 *
 * Today (before #125) the layout is the same for unique and non-unique indexes:
 * - key = [keySerializer] over the row's [keyColumnNames] values, in index order
 * - value = [valueSerializer] over the row's primary key values ([primary]'s key columns)
 *
 * #125 changes only what [entryOf] and [primaryKeyBytesOf] build for a non-unique index (see
 * `docs/database/index-entry.md`, "#125가 바꿀 곳"); callers stay the same.
 *
 * @param indexName Used only for [uniqueViolation]'s error.
 * @param keyColumnNames The index's key columns, in index order (`IndexHandle.columnNames`).
 * @param primary The table's primary index: its key columns say which values form the primary key, and its
 *   key serializer turns them into the bytes the primary tree is searched with.
 */
class SecondaryIndexLayout(
    val indexName: String,
    val isUnique: Boolean,
    val keyColumnNames: List<String>,
    @Suppress("UnusedPrivateProperty") // #135 stub: used once entryOf is implemented
    private val keySerializer: KeySerializer<List<Any?>>,
    @Suppress("UnusedPrivateProperty") // #135 stub
    private val valueSerializer: ValueSerializer<List<Any?>>,
    @Suppress("UnusedPrivateProperty") // #135 stub
    private val primary: IndexHandle,
) {
    /**
     * The entry [row] puts into this index. Same bytes `Table.insertRow`, `Table.updateRow` and the `createIndex`
     * backfill build today by hand. A NULL key column is encoded like any other value (the key serializer's NULL
     * byte), so two rows with NULL there get byte-equal keys.
     */
    @Suppress("UnusedParameter") // #135 stub
    fun entryOf(row: Row): IndexEntry = TODO("#135: serialize the key columns of row, and the primary key as value")

    /**
     * The primary-tree key bytes [entry] points at, ready for `primary.btree.search` - what `Table.extractData` does
     * for a secondary hit today (decode the value, re-serialize it with the primary key serializer).
     *
     * Returns bytes, not values, on purpose: #125's non-unique key carries those bytes itself, and decoding a key back
     * to values is lossy for collated strings (see `schema.IndexColumn.collation`).
     */
    @Suppress("UnusedParameter") // #135 stub
    fun primaryKeyBytesOf(entry: IndexEntry): ByteArray =
        TODO("#135: decode the primary key from entry.value, then serialize it with primary's key serializer")

    /**
     * [entryOf] for every row in [rows], in the same order, after checking - if [isUnique] - that no two of them share
     * a key. This is `DataBase.createIndex`'s backfill rule, which differs from [SecondaryIndex.checkUnique]'s: a row
     * with NULL in **any** key column is left out of the check (NULL != NULL), while INSERT/UPDATE treat NULLs as equal.
     * Kept as it is for #135 (no behavior change); see "오너가 정할 것" in the design doc.
     *
     * @throws TableException ([util.ErrorCode.UNIQUE_VIOLATION]) from [uniqueViolation], with a reason saying the
     *   existing rows already clash, before anything is written.
     */
    @Suppress("UnusedParameter") // #135 stub
    fun entriesForBackfill(rows: List<Row>): List<IndexEntry> =
        TODO("#135: build every entry, then reject byte-equal keys among rows whose key columns are all non-null")

    /** The `23505` error for this index, the same one INSERT, UPDATE and the backfill throw today. */
    @Suppress("UnusedParameter") // #135 stub
    fun uniqueViolation(reason: String? = null): TableException =
        TODO("#135: uniqueViolation(EntityType.INDEX, indexName, table name, keyColumnNames, reason)")

    companion object {
        /** The layout of an already-built secondary index ([handle] must not be the primary index). */
        @Suppress("UnusedParameter") // #135 stub
        fun of(handle: IndexHandle, primary: IndexHandle): SecondaryIndexLayout =
            TODO("#135: take name, uniqueness, columns and serializers from handle")
    }
}

/**
 * The one `23505` [TableException] every unique check throws, primary key included: [entityType] is
 * [EntityType.PRIMARY_INDEX] for `Table.insertRow`'s primary-key check and [EntityType.INDEX] for a secondary index.
 * [reason] is only set by the `createIndex` backfill today.
 */
@Suppress("UnusedParameter") // #135 stub
fun uniqueViolation(
    entityType: EntityType,
    indexName: String,
    tableName: String,
    columnNames: List<String>,
    reason: String? = null,
): TableException = TODO("#135: TableException(UNIQUE_VIOLATION, SQLErrorDetail(...))")
