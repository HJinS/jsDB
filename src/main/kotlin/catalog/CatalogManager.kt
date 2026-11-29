package catalog

import catalog.data.ColumnRaw
import catalog.data.IndexRaw
import catalog.data.TableRaw
import config.IndexConfig
import exception.CatalogException
import index.btree.BTree
import index.btree.ScanDirection
import index.serializer.BinaryRowSerializer
import index.serializer.MultiColumnKeySerializer
import schema.ColumnRow
import schema.ColumnType
import schema.IndexColumn
import schema.IndexRow
import schema.MetaPageData
import schema.TableRow
import storageEngine.StorageManager
import util.EntityType
import util.ErrorCode
import util.SQLErrorDetail
import util.requireOrThrow
import java.util.Arrays

/**
 * System catalog: table/index/column metadata, each stored as rows in its own [BTree]
 * ([tableCatalog], [indexCatalog], [columnCatalog]), seeded from the root page ids in
 * [metaPageData] and persisted back via the `on*RootChanged` callbacks whenever a catalog tree's
 * root changes (split, etc.) — see [storageEngine.MetaPageManager].
 *
 * Like every [BTree], the catalog trees are byte-only; this class owns the serializers for its own
 * fixed catalog schemas ([CatalogBoot]) and does all encode/decode itself, independent of `Table`'s
 * serializers for user data.
 *
 * @constructor Wraps the (possibly newly-bootstrapped) catalog trees rooted at [metaPageData]'s
 *   root page ids.
 */
class CatalogManager(
    metaPageData: MetaPageData,
    private val storageManager: StorageManager,
    private val indexConfig: IndexConfig,
    onTableCatalogRootChanged: (Long) -> Unit,
    onIndexCatalogRootChanged: (Long) -> Unit,
    onColumnCatalogRootChanged: (Long) -> Unit,
) {
    private val tableCatalogKeySerializer = MultiColumnKeySerializer(CatalogBoot.TABLE_CATALOG_KEY)
    private val tableCatalogValueSerializer = BinaryRowSerializer(CatalogBoot.TABLE_CATALOG_ROW)

    private val indexCatalogKeySerializer = MultiColumnKeySerializer(CatalogBoot.INDEX_CATALOG_KEY)
    private val indexCatalogValueSerializer = BinaryRowSerializer(CatalogBoot.INDEX_CATALOG_ROW)

    private val columnCatalogKeySerializer =
        MultiColumnKeySerializer(CatalogBoot.COLUMN_CATALOG_KEY)
    private val columnCatalogValueSerializer = BinaryRowSerializer(CatalogBoot.COLUMN_CATALOG_ROW)

    private var tableCatalog =
        BTree(
            name = CatalogBoot.TABLE_CATALOG_INDEX_NAME,
            targetTable = CatalogBoot.TABLE_CATALOG_NAME,
            storageManager = storageManager,
            indexConfig = indexConfig,
            rootPageId = metaPageData.tableCatalogRootPageId,
            onRootChanged = onTableCatalogRootChanged,
        )
    private var indexCatalog =
        BTree(
            name = CatalogBoot.INDEX_CATALOG_INDEX_NAME,
            targetTable = CatalogBoot.INDEX_CATALOG_NAME,
            storageManager = storageManager,
            indexConfig = indexConfig,
            rootPageId = metaPageData.indexCatalogRootPageId,
            onRootChanged = onIndexCatalogRootChanged,
        )
    private var columnCatalog =
        BTree(
            name = CatalogBoot.COLUMN_CATALOG_INDEX_NAME,
            targetTable = CatalogBoot.COLUMN_CATALOG_NAME,
            storageManager = storageManager,
            indexConfig = indexConfig,
            rootPageId = metaPageData.columnCatalogRootPageId,
            onRootChanged = onColumnCatalogRootChanged,
        )

    /** Looks up an index by name, or null if it isn't registered. */
    fun resolveIndex(name: String): IndexRow? {
        val serialized = indexCatalogKeySerializer.serialize(listOf(name))
        val data = indexCatalog.search(serialized) ?: return null
        val deserialized = indexCatalogValueSerializer.deserialize(data).first
        return IndexRaw(deserialized).toRow()
    }

    /** Looks up one column by (table, ordinal), or null if it isn't registered. */
    fun resolveColumn(tableId: Long, ordinal: Int): ColumnRow? {
        val serialized = columnCatalogKeySerializer.serialize(listOf(tableId, ordinal))
        val data = columnCatalog.search(serialized) ?: return null
        val deserialized = columnCatalogValueSerializer.deserialize(data).first
        return ColumnRaw(deserialized).toRow()
    }

    /** Looks up a table by name, or null if it isn't registered. */
    fun resolveTable(name: String): TableRow? {
        val serialized = tableCatalogKeySerializer.serialize(listOf(name))
        val data = tableCatalog.search(serialized) ?: return null
        val deserialized = tableCatalogValueSerializer.deserialize(data).first
        return TableRaw(deserialized).toRow()
    }

    /**
     * Registers a new column row; does not validate uniqueness — callers (`DataBase`) check first.
     */
    fun registerNewColumn(tableId: Long, ordinal: Int, name: String, type: String, nullable: Boolean): ColumnRow {
        val columnType =
            try {
                ColumnType.valueOf(type)
            } catch (e: IllegalArgumentException) {
                throw CatalogException(
                    ErrorCode.CORRUPTED_ROW,
                    SQLErrorDetail(
                        entityType = EntityType.CATALOG_ROW,
                        entityName = CatalogBoot.COLUMN_CATALOG_NAME,
                    ),
                    e,
                )
            }
        val keySerialized = columnCatalogKeySerializer.serialize(listOf(tableId, ordinal))
        val valueSerialized =
            columnCatalogValueSerializer.serialize(listOf(tableId, ordinal, name, type, nullable))
        columnCatalog.insert(keySerialized, valueSerialized)
        return ColumnRow(tableId, ordinal, name, columnType, nullable)
    }

    /**
     * Registers a new table row; does not validate uniqueness — callers (`DataBase`) check first.
     */
    fun registerNewTable(tableId: Long, tableName: String, primaryIndexName: String?): TableRow {
        val keySerialized = tableCatalogKeySerializer.serialize(listOf(tableName))
        val valueSerialized =
            tableCatalogValueSerializer.serialize(listOf(tableId, tableName, primaryIndexName))
        tableCatalog.insert(keySerialized, valueSerialized)
        return TableRow(tableId, tableName, primaryIndexName)
    }

    /**
     * Registers a new index row; does not validate uniqueness or create the index's own BTree
     * (callers — `DataBase.createIndex` — check first and construct the [BTree] separately).
     */
    fun registerNewIndex(
        indexId: Long,
        indexName: String,
        tableName: String,
        rootPageId: Long?,
        isPrimary: Boolean,
        isUnique: Boolean,
        keyColumns: List<IndexColumn>,
    ): IndexRow {
        val keySerialized = indexCatalogKeySerializer.serialize(listOf(indexName))
        val valueSerialized =
            indexCatalogValueSerializer.serialize(
                listOf(
                    indexId,
                    indexName,
                    tableName,
                    rootPageId,
                    isPrimary,
                    isUnique,
                    keyColumns.encodeKeyColumns(),
                ),
            )
        indexCatalog.insert(keySerialized, valueSerialized)
        return IndexRow(indexId, indexName, tableName, rootPageId, isPrimary, isUnique, keyColumns)
    }

    /**
     * Sets `tableName`'s primary index name in the table catalog. Tables are registered with a null
     * primary index name (`DataBase.createTable` needs the table row to exist first, to create the
     * primary index against it), so this back-fills it once that index is created.
     */
    fun updatePrimaryIndexName(tableName: String, primaryIndexName: String) {
        val searchkey = tableCatalogKeySerializer.serialize(listOf(tableName))
        val value =
            tableCatalog.search(searchkey)
                ?: throw CatalogException(
                    ErrorCode.UNDEFINED_TABLE,
                    SQLErrorDetail(
                        entityType = EntityType.TABLE,
                        entityName = tableName,
                    ),
                )
        val valueDeserialized = tableCatalogValueSerializer.deserialize(value).first
        val tableRow = TableRaw(valueDeserialized).toRow()
        val newTableRow = tableRow.copy(primaryIndexName = primaryIndexName)
        val newKeySerialized = tableCatalogKeySerializer.serialize(listOf(tableName))
        val newValueSerialized = tableCatalogValueSerializer.serialize(newTableRow.toList())
        tableCatalog.update(newKeySerialized, newKeySerialized, newValueSerialized)
    }

    /**
     * Persists `indexName`'s current BTree root page id into the index catalog. This is the
     * `onRootChanged` callback [BTree] invokes on every root change (split, root shrink) for a
     * catalog-registered index — see `DataBase.createIndex`/`loadIndex`.
     */
    fun updateIndexRootPageId(indexName: String, rootPageId: Long) {
        val keySerialized = indexCatalogKeySerializer.serialize(listOf(indexName))

        val value = indexCatalog.search(keySerialized)
        requireOrThrow(value != null) {
            CatalogException(
                ErrorCode.UNDEFINED_OBJECT,
                SQLErrorDetail(
                    entityType = EntityType.INDEX,
                    entityName = indexName,
                ),
            )
        }

        val searchedValue = indexCatalogValueSerializer.deserialize(value).first
        val indexRow = IndexRaw(searchedValue).toRow()
        val newRow = indexRow.copy(rootPageId = rootPageId)
        val rowList = newRow.toList()
        val newKeySerialized = indexCatalogKeySerializer.serialize(listOf(indexName))
        val newValueSerialized = indexCatalogValueSerializer.serialize(rowList)

        indexCatalog.update(newKeySerialized, newKeySerialized, newValueSerialized)
    }

    /**
     * All columns registered for [tableId], ordered by ordinal (the column catalog's key is
     * `(tableId, ordinal)`, so a forward scan naturally comes out in ordinal order).
     *
     * Implemented as a prefix scan rather than [getIndexes]'s full [BTree.traverse]: `seek` is
     * `(tableId)` (a prefix, so it sorts at-or-below every `(tableId, *)` row) and `stop` is
     * `(tableId)`'s successor via `serializeUpper` (the first key that's definitely past every
     * `(tableId, *)` row) — see `docs/index/range-scan-design.md` for why this pattern needs no
     * predecessor and works regardless of which ordinals actually exist.
     */
    fun getColumns(tableId: Long): List<ColumnRow> {
        val seek = columnCatalogKeySerializer.serialize(listOf(tableId))
        val stop = columnCatalogKeySerializer.serializeUpper(listOf(tableId))
        val cursor =
            columnCatalog.search(seek, ScanDirection.FORWARD, boundGiven = true)
                ?: return emptyList()
        val result = mutableListOf<ColumnRow>()
        cursor.use {
            while (true) {
                val entry = it.step() ?: break
                val (key, value) = entry
                if (stop != null) {
                    val compareResult = Arrays.compareUnsigned(key, stop)
                    if (compareResult >= 0) break
                }
                result += ColumnRaw(columnCatalogValueSerializer.deserialize(value).first).toRow()
            }
        }
        return result
    }

    /**
     * All indexes registered against [tableName].
     *
     * Unlike [getColumns], this still does a full [BTree.traverse] of the whole index catalog: the
     * index catalog's key is `(indexName)` and `tableName` only exists as a *value* field, so
     * there's no key prefix to scan by. Narrowing this would need a secondary catalog structure
     * keyed by table name (and a meta page format change) — deferred until it's actually a
     * bottleneck.
     */
    fun getIndexes(tableName: String): List<IndexRow> = indexCatalog
        .traverse()
        .filter {
            val deserialized = indexCatalogValueSerializer.deserialize(it.second).first
            val row = IndexRaw(deserialized).toRow()
            row.tableName == tableName
        }
        .map {
            val deserialized = indexCatalogValueSerializer.deserialize(it.second).first
            IndexRaw(deserialized).toRow()
        }

    /**
     * Removes [tableId]'s column at [ordinal], then shifts every later column (`ordinal > ordinal`)
     * down by one so ordinals stay dense (`0..N-1`) - callers (`DataBase.addColumn`) rely on
     * `getColumns(tableId).size` being the next free ordinal, which a gap would break.
     *
     * Shifts ascending (lowest ordinal first) so each destination slot is already vacated by the
     * previous step (or by this column's own removal, for the first one) before it's reused.
     */
    fun removeColumn(tableId: Long, ordinal: Int) {
        val key = columnCatalogKeySerializer.serialize(listOf(tableId, ordinal))
        columnCatalog.delete(key)
        getColumns(tableId)
            .filter { it.ordinal > ordinal }
            .sortedBy { it.ordinal }
            .forEach { column ->
                val oldKey = columnCatalogKeySerializer.serialize(listOf(tableId, column.ordinal))
                val newKey = columnCatalogKeySerializer.serialize(listOf(tableId, column.ordinal - 1))
                val newValue =
                    columnCatalogValueSerializer.serialize(
                        listOf(tableId, column.ordinal - 1, column.name, column.type.name, column.nullable),
                    )
                columnCatalog.update(oldKey, newKey, newValue)
            }
    }

    fun dropIndex(name: String) {
        val serialized = indexCatalogKeySerializer.serialize(listOf(name))
        indexCatalog.delete(serialized)
    }

    fun dropColumns(tableId: Long) {
        val seek = columnCatalogKeySerializer.serialize(listOf(tableId))
        val stop = columnCatalogKeySerializer.serializeUpper(listOf(tableId))
        val cursor = columnCatalog.search(seek, ScanDirection.FORWARD, boundGiven = true) ?: return
        val result = mutableListOf<ColumnRow>()
        cursor.use {
            while (true) {
                val entry = it.step() ?: break
                val (key, value) = entry
                if (stop != null) {
                    val compareResult = Arrays.compareUnsigned(key, stop)
                    if (compareResult >= 0) break
                }
                result += ColumnRaw(columnCatalogValueSerializer.deserialize(value).first).toRow()
            }
        }

        result.forEach { columnRow ->
            val tableId = columnRow.tableId
            val ordinal = columnRow.ordinal
            val key = columnCatalogKeySerializer.serialize(listOf(tableId, ordinal))
            columnCatalog.delete(key)
        }
    }

    fun dropTable(tableName: String) {
        val keySerialized = tableCatalogKeySerializer.serialize(listOf(tableName))
        tableCatalog.delete(keySerialized)
    }
}
