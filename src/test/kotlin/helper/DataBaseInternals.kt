package helper

import catalog.CatalogManager
import database.DataBase
import index.btree.BTree
import schema.RowSchema
import storageEngine.MetaPageManager
import util.MetaPageOffset

/** [DataBase]'s private `catalogManager`, read by reflection, so a test can look at catalog rows directly. */
fun DataBase.catalogForTest(): CatalogManager = privateField(DataBase::class.java, this, "catalogManager")

/** Counts every row of the table, column and index catalogs (each a full traverse - fine for test-sized catalogs). */
fun DataBase.catalogRowCountsForTest(): CatalogRowCounts {
    val catalog = catalogForTest()
    fun count(field: String) = privateField<BTree>(CatalogManager::class.java, catalog, field).traverse().size
    return CatalogRowCounts(
        tables = count("tableCatalog"),
        columns = count("columnCatalog"),
        indexes = count("indexCatalog"),
    )
}

/**
 * Writes a half-made table straight into the catalog, the way `createTable` left one before #126: a table row with
 * `primaryIndexName = null`, plus one column row per entry of [columns] (empty = the nullable-PK case, which failed
 * before any column row was written). No index row, no BTree. Goes around [DataBase]'s own lock, so call it only
 * while nothing else uses [this].
 *
 * @return The table id the half-made row got.
 */
fun DataBase.registerHalfTableForTest(tableName: String, columns: RowSchema = RowSchema(emptyList())): Long {
    val metaPageManager = privateField<MetaPageManager>(DataBase::class.java, this, "metaPageManager")
    val catalog = catalogForTest()
    val tableId = metaPageManager.getNextId(MetaPageOffset.NEXT_TABLE_ID)
    catalog.registerNewTable(tableId, tableName, null)
    columns.rowColumns.forEachIndexed { ordinal, column ->
        catalog.registerNewColumn(tableId, ordinal, column.name, column.type.name, column.nullable)
    }
    return tableId
}

private inline fun <reified T> privateField(owner: Class<*>, target: Any, name: String): T {
    val field = owner.getDeclaredField(name).apply { isAccessible = true }
    return field.get(target) as T
}
