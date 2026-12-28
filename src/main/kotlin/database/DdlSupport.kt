package database

import catalog.CatalogManager
import exception.CatalogException
import exception.DatabaseException
import index.btree.BTree
import schema.ColumnType
import schema.RowColumn
import schema.RowSchema
import schema.TableRow
import util.EntityType
import util.ErrorCode
import util.SQLErrorDetail
import util.requireOrThrow

/*
 * Checks and schema helpers for DataBase's DDL. Each check only reads, so a DDL can run all of them before its first
 * catalog or meta write (#126).
 */

/** [tableName]'s catalog row, or [ErrorCode.UNDEFINED_TABLE]. */
internal fun CatalogManager.requireTable(tableName: String): TableRow = resolveTable(tableName)
    ?: throw CatalogException(
        ErrorCode.UNDEFINED_TABLE,
        SQLErrorDetail(entityType = EntityType.TABLE, entityName = tableName),
    )

/** The table's primary index name, or [ErrorCode.UNDEFINED_OBJECT] for a table left half-made. */
internal fun TableRow.requirePrimaryIndexName(): String = primaryIndexName
    ?: throw DatabaseException(
        ErrorCode.UNDEFINED_OBJECT,
        SQLErrorDetail(entityType = EntityType.PRIMARY_INDEX, tableName = tableName),
    )

/** The [ColumnType] named [type] (its enum name, e.g. `INT`), or [ErrorCode.UNDEFINED_OBJECT]. */
internal fun parseColumnType(type: String, columnName: String, tableName: String): ColumnType = try {
    ColumnType.valueOf(type)
} catch (e: IllegalArgumentException) {
    throw DatabaseException(
        ErrorCode.UNDEFINED_OBJECT,
        SQLErrorDetail(
            reason = "type '$type' does not exist; expected a ColumnType name such as 'INT'",
            entityType = EntityType.COLUMN,
            entityName = columnName,
            tableName = tableName,
        ),
        e,
    )
}

/** Refuses a non-null [defaultValue] that isn't a value of [columnType] ([ErrorCode.DATATYPE_MISMATCH]). */
internal fun requireDefaultFits(defaultValue: Any?, columnType: ColumnType, columnName: String, tableName: String) {
    requireOrThrow(defaultValue == null || columnType.accepts(defaultValue)) {
        DatabaseException(
            ErrorCode.DATATYPE_MISMATCH,
            SQLErrorDetail(
                reason = "default ${defaultValue!!::class.simpleName} doesn't fit a $columnType column",
                entityType = EntityType.COLUMN,
                entityName = columnName,
                tableName = tableName,
            ),
        )
    }
}

/**
 * Refuses, before anything is written, if any record would be too large once its value is replaced by
 * [reencode] of it ([BTree.requireRecordFits]). Reads every record; keys stay as they are.
 */
internal fun BTree.requireRecordsFit(reencode: (ByteArray) -> ByteArray) {
    traverse().forEach { (key, valueBytes) -> requireRecordFits(key, reencode(valueBytes)) }
}

/** This schema with a column ([name], [type], [nullable]) added at the end. */
internal fun RowSchema.withColumnAppended(name: String, type: ColumnType, nullable: Boolean): RowSchema =
    RowSchema(rowColumns + RowColumn(name, type, nullable, null))

/** This schema without its [ordinal]'th column. */
internal fun RowSchema.withColumnRemoved(ordinal: Int): RowSchema =
    RowSchema(rowColumns.filterIndexed { index, _ -> index != ordinal })
