package database

import schema.IndexHandle
import schema.RowSchema

data class TableSnapshot(
    val version: Long,
    val rowSchema: RowSchema,
    val primaryIndex: IndexHandle,
    val secondaryIndexes: Map<String, IndexHandle>,
)
