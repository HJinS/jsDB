package database

import exception.TableException
import index.serializer.KeySerializer
import index.serializer.ValueSerializer
import schema.IndexHandle
import schema.Row
import util.EntityType
import util.ErrorCode
import util.SQLErrorDetail
import util.requireOrThrow
import java.util.Arrays

/**
 * One record of a secondary index's BTree, already in bytes: [key] is what the tree sorts by, [value] is what it
 * stores next to it. [equals]/[hashCode] compare the bytes' contents (a plain data class would compare the arrays by
 * reference); don't change either array after building an entry, or its hash changes with it.
 */
data class IndexEntry(val key: ByteArray, val value: ByteArray) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is IndexEntry && key.contentEquals(other.key) && value.contentEquals(other.value))

    override fun hashCode(): Int = 31 * key.contentHashCode() + value.contentHashCode()

    override fun toString(): String = "IndexEntry(key=${key.toHexString()}, value=${value.toHexString()})"
}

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
    private val keySerializer: KeySerializer<List<Any?>>,
    private val valueSerializer: ValueSerializer<List<Any?>>,
    private val primary: IndexHandle,
) {
    /**
     * The entry [row] puts into this index. Same bytes `Table.insertRow`, `Table.updateRow` and the `createIndex`
     * backfill build today by hand. A NULL key column is encoded like any other value (the key serializer's NULL
     * byte), so two rows with NULL there get byte-equal keys.
     */
    fun entryOf(row: Row): IndexEntry = IndexEntry(
        key = keySerializer.serialize(keyValuesOf(row)),
        value = valueSerializer.serialize(primaryKeyValuesOf(row)),
    )

    /**
     * The primary-tree key bytes [entry] points at, ready for `primary.btree.search` - what `Table.extractData` does
     * for a secondary hit today (decode the value, re-serialize it with the primary key serializer).
     *
     * Returns bytes, not values, on purpose: #125's non-unique key carries those bytes itself, and decoding a key back
     * to values is lossy for collated strings (see `schema.IndexColumn.collation`).
     */
    fun primaryKeyBytesOf(entry: IndexEntry): ByteArray {
        val primaryKey = valueSerializer.deserialize(entry.value).first
        return primary.keySerializer.serialize(primaryKey)
    }

    /**
     * [entryOf] for every row in [rows], in the same order, after checking - if [isUnique] - that no two of them share
     * a key. This is `DataBase.createIndex`'s backfill rule, which differs from [SecondaryIndex.checkUnique]'s: a row
     * with NULL in **any** key column is left out of the check (NULL != NULL), while INSERT/UPDATE treat NULLs as equal.
     * Kept as it is for #135 (no behavior change); #141 makes the backfill treat NULLs as equal too.
     *
     * @throws TableException ([util.ErrorCode.UNIQUE_VIOLATION]) from [uniqueViolation], with a reason saying the
     *   existing rows already clash, before anything is written.
     */
    fun entriesForBackfill(rows: List<Row>): List<IndexEntry> {
        val entriesWithNullFlag = rows.map { row ->
            val entry = entryOf(row)
            val hasNullKey = keyValuesOf(row).any { it == null }
            entry to hasNullKey
        }
        if (isUnique) {
            // NULL is never considered equal to another NULL for uniqueness (standard SQL
            // semantics: NULL != NULL) - only compare entries where every key column is
            // non-null, so rows that are merely both-NULL don't falsely collide.
            val sortedKeys = entriesWithNullFlag
                .filter { (_, hasNullKey) -> !hasNullKey }
                .map { (entry, _) -> entry.key }
                .sortedWith(Arrays::compareUnsigned)
            for (i in 1 until sortedKeys.size) {
                requireOrThrow(!(sortedKeys[i - 1] contentEquals sortedKeys[i])) {
                    uniqueViolation("Existing rows already violate uniqueness on this column set.")
                }
            }
        }
        return entriesWithNullFlag.map { (entry, _) -> entry }
    }

    /** The `23505` error for this index, the same one INSERT, UPDATE and the backfill throw today. */
    fun uniqueViolation(reason: String? = null): TableException =
        uniqueViolation(EntityType.INDEX, indexName, primary.metadata.tableName, keyColumnNames, reason)

    private fun keyValuesOf(row: Row): List<Any?> = keyColumnNames.map { row[it] }

    private fun primaryKeyValuesOf(row: Row): List<Any?> = primary.extractKey(row)

    companion object {
        /** The layout of an already-built secondary index ([handle] must not be the primary index). */
        fun of(handle: IndexHandle, primary: IndexHandle): SecondaryIndexLayout = SecondaryIndexLayout(
            handle.metadata.indexName,
            handle.metadata.isUnique,
            handle.columnNames,
            handle.keySerializer,
            handle.valueSerializer,
            primary,
        )
    }
}

/**
 * The one `23505` [TableException] every unique check throws, primary key included: [entityType] is
 * [EntityType.PRIMARY_INDEX] for `Table.insertRow`'s primary-key check and [EntityType.INDEX] for a secondary index.
 * [reason] is only set by the `createIndex` backfill today.
 */
fun uniqueViolation(
    entityType: EntityType,
    indexName: String,
    tableName: String,
    columnNames: List<String>,
    reason: String? = null,
): TableException = TableException(
    ErrorCode.UNIQUE_VIOLATION,
    SQLErrorDetail(
        entityType = entityType,
        entityName = indexName,
        tableName = tableName,
        columnNames = columnNames,
        reason = reason,
    ),
)
