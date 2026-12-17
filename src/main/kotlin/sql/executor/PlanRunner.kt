package sql.executor

import database.Table
import schema.ColumnOrder
import schema.Row
import sql.expr.Predicate
import sql.expr.compareSqlValues
import sql.planner.Filter
import sql.planner.FullScan
import sql.planner.IndexScan
import sql.planner.Limit
import sql.planner.Plan
import sql.planner.Sort
import util.checkNotNullOrThrow
import util.requireOrThrow

/**
 * Runs a [Plan] for one [table] and gives back its rows (#56). One branch per plan node - `IndexScan`, `FullScan`,
 * `Filter`, `Sort`, `Limit` - following the rules in `docs/sql/executor.md` 3.1.
 *
 * How it runs is D1: **C** (each node collects a `List`, a recursive `when`) is the shape of [run] below; **B** would
 * make [run] return a `Sequence<Row>`; **A** (Volcano) would replace this function with one Operator class per node.
 *
 * Pushdown is a later step: when no `Sort` sits between them and the scan, `Filter` and `Limit` can go into
 * `selectByRange` / `fullScan`'s `filter`, `limit`, `offset` arguments (D2) instead of running on the list above.
 */
class PlanRunner(private val table: Table) {
    /** The rows [plan] produces: in ORDER BY order when it has a `Sort` or an ordered scan, otherwise no promise. */
    fun run(plan: Plan): List<Row> = when (plan) {
        is Limit -> {
            val target = ScanTarget.of(plan.child, table)
            if (target != null) {
                scanRows(target, plan.limit, plan.offset)
            } else {
                run(plan.child).drop(plan.offset ?: 0).let { if (plan.limit != null) it.take(plan.limit) else it }
            }
        }

        is Filter -> {
            val child = plan.child
            val target = ScanTarget.of(plan, table)
            if (target != null) {
                scanRows(target, null, null)
            } else {
                run(child).filter { plan.predicate.test(it).isTrue }
            }
        }

        is Sort -> run(plan.child).sortedWith(comparator(plan.orderBy))

        is IndexScan, is FullScan -> scanRows(ScanTarget.of(plan, table)!!, null, null)
    }

    /** `Sort`'s order: [orderBy] columns in turn, NULL first in ASC and last in DESC (rules 3.1, `Plan.Sort`). */
    private fun comparator(orderBy: List<ColumnOrder>): Comparator<Row> = orderBy
        .map { order -> columnComparator(order) }
        .reduceOrNull { first, next -> first.then(next) }
        ?: Comparator { _, _ -> 0 }

    private fun columnComparator(order: ColumnOrder): Comparator<Row> {
        val compRow = Comparator<Row> { x, y ->
            val a = x[order.name]
            val b = y[order.name]
            when {
                a == null && b == null -> 0
                a == null -> -1
                b == null -> 1
                else -> compareSqlValues(a, b)
            }
        }
        return if (order.descending) compRow.reversed() else compRow
    }

    private fun scanRows(target: ScanTarget, limit: Int?, offset: Int?): List<Row> = when (target.isIndexScan) {
        true -> table.selectByRange(
            target.indexName,
            target.lower,
            target.upper,
            target.orderBy,
            target.filter,
            limit,
            offset,
        )

        false -> table.fullScan(target.orderBy, target.filter, limit, offset)
    }
}
