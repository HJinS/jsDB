package sql.executor

import database.Table
import schema.Bound
import schema.ColumnOrder
import schema.Row
import sql.planner.Filter
import sql.planner.FullScan
import sql.planner.IndexScan
import sql.planner.Plan

internal data class ScanTarget(
    val indexName: String,
    val lower: Bound<List<Any?>>,
    val upper: Bound<List<Any?>>,
    val orderBy: List<ColumnOrder>,
    val filter: ((Row) -> Boolean)?,
    val isIndexScan: Boolean,
) {
    companion object {
        fun of(plan: Plan, table: Table): ScanTarget? {
            val (scan, predicate) = when (plan) {
                is Filter -> plan.child to plan.predicate
                else -> plan to null
            }
            val filter = predicate?.let { p -> { row: Row -> p.test(row).isTrue } }
            return when (scan) {
                is IndexScan -> ScanTarget(scan.indexName, scan.lower, scan.upper, scan.orderBy, filter, true)

                is FullScan -> {
                    val bound = Bound<List<Any?>>(null, isInclusive = true)
                    val primary = table.indexes.first { it.isPrimary }.indexName
                    ScanTarget(primary, bound, bound, scan.orderBy, filter, false)
                }

                else -> null
            }
        }
    }
}
