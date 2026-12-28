package helper

/** How many rows each catalog tree holds right now: a failed DDL call must leave all three as they were (#126). */
data class CatalogRowCounts(val tables: Int, val columns: Int, val indexes: Int)
