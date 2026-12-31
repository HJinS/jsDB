package database

import schema.IndexHandle
import schema.RowSchema

data class TableSnapshot(
    val version: Long,
    val rowSchema: RowSchema,
    val primaryIndex: IndexHandle,
    val secondaryIndexes: Map<String, IndexHandle>,
) {
    /** One [SecondaryIndex] per entry of [secondaryIndexes], same keys and order; built once per snapshot. */
    val secondaries: Map<String, SecondaryIndex> by lazy {
        secondaryIndexes.mapValues { (_, handle) -> SecondaryIndex.of(handle, primaryIndex) }
    }
}
