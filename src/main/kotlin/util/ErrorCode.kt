package util

/**
 * Every distinct failure this engine reports. The constant itself is what tells two failures apart
 * (what code and tests branch on); [sqlState] is the standard SQLSTATE it maps to, kept so the
 * eventual client protocol can hand a standard code back - several constants may share one
 * SQLSTATE (e.g. the three ORDER BY errors are all `42P10`).
 *
 * SQLSTATE classes in use:
 * - 02 (No Data): no row to select/update/delete.
 * - 0A (Feature Not Supported): valid request this engine doesn't implement yet.
 * - 22 (Data Exception): a value outside what the clause accepts (e.g. a negative LIMIT/OFFSET).
 * - 23 (Integrity Constraint Violation): NOT NULL, UNIQUE, etc. violated.
 * - 2B (Dependent Privilege Descriptors Still Exist): can't drop an object directly because
 *   something else still depends on it.
 * - 42 (Syntax Error or Access Rule Violation): duplicate definition, reference to a nonexistent
 *   object, invalid definition.
 * - 54 (Program Limit Exceeded): a statement too complex to process (e.g. nested too deeply), or a record too big
 *   to store.
 * - XX (Internal Error): a broken invariant in any layer (a state the code assumes can't happen), a
 *   storage-engine- or index-internal failure, or corrupted stored data - not a SQL-semantic condition a caller's
 *   query can trigger through normal use.
 */
enum class ErrorCode(val sqlState: String) {
    // --- common: any layer ---
    /**
     * A state the code assumes can't happen (a bug), in any layer. Also the SQLSTATE the SQL boundary
     * (`sql.executor.sqlStateOf`) reports for an exception that carries no [ErrorCode].
     */
    UNEXPECTED("XX000"),

    // --- database.Table ---
    ROW_NOT_FOUND("02000"),
    PRIMARY_KEY_UPDATE_NOT_SUPPORTED("0A000"),
    NEGATIVE_LIMIT("2201W"),
    NEGATIVE_OFFSET("2201X"),
    UNIQUE_VIOLATION("23505"),
    UNDEFINED_INDEX("42704"),
    TOO_MANY_ORDER_COLUMNS("42P10"),
    ORDER_COLUMN_MISMATCH("42P10"),
    UNSUPPORTED_SORT_DIRECTION("42P10"),
    CORRUPTED_INDEX("XX000"),

    // --- database.DataBase (DDL) ---
    NOT_NULL_VIOLATION("23502"),

    /** Dropping this object directly isn't allowed because something else still depends on it - e.g. a table's primary index can only be removed via DROP TABLE (issue #49). */
    DEPENDENT_OBJECTS_STILL_EXIST("2BP01"),
    DUPLICATE_TABLE("42P07"),
    DUPLICATE_COLUMN("42701"),
    DUPLICATE_OBJECT("42710"),
    UNDEFINED_COLUMN("42703"),
    UNDEFINED_OBJECT("42704"),

    // --- catalog.CatalogManager ---

    /** A catalog row doesn't match its schema - under normal operation this can't happen; it means the stored data itself is corrupted. */
    CORRUPTED_ROW("XX000"),

    /** The table/index definition is itself structurally invalid (e.g. no key columns at all, no columns at all). */
    INVALID_DEFINITION("42P16"),
    UNDEFINED_TABLE("42P01"),

    // --- sql.lexer / sql.parser: malformed SQL text ---
    UNTERMINATED_STRING("42601"),
    UNTERMINATED_QUOTED_IDENTIFIER("42601"),
    UNTERMINATED_COMMENT("42601"),
    EMPTY_QUOTED_IDENTIFIER("42601"),
    UNEXPECTED_CHARACTER("42601"),
    INVALID_NUMBER("42601"),
    NUMBER_OUT_OF_RANGE("22003"),
    UNEXPECTED_TOKEN("42601"),
    CHAINED_COMPARISON("42601"),

    /** INSERT: a VALUES row doesn't have one value per target column (Postgres: 42601). */
    INSERT_VALUE_COUNT_MISMATCH("42601"),
    NESTING_TOO_DEEP("54001"),

    // --- sql.expr: binding a parsed expression against a table's schema ---

    /** An operand has the wrong kind of type (e.g. comparing a number to a string, or a value where a condition belongs). */
    DATATYPE_MISMATCH("42804"),

    /** The expression is valid SQL but this engine doesn't evaluate it yet (LIKE, arithmetic, concatenation, unary minus). */
    FEATURE_NOT_SUPPORTED("0A000"),

    // --- index.btree: limits a caller can run into ---

    /** A record bigger than a third of a page: a split couldn't promise room for it (#96). */
    RECORD_TOO_LARGE("54000"),

    // --- index.btree / index.serializer: structural or logic invariant violations ---
    INVALID_TRACE_STACK("XX000"),
    EMPTY_TREE("XX000"),

    /** A node asked where to split with too few records to make two halves - none at all, or a single leaf record. */
    TOO_FEW_RECORDS_TO_SPLIT("XX000"),
    INVALID_NODE_TYPE("XX000"),
    INVALID_SAFE_CHECK("XX000"),
    INVALID_BYTES("XX000"),
    POSITION_OUT_OF_BOUNDS("XX000"),
    VAR_INT_TOO_LONG("XX000"),
    INVALID_UUID_LENGTH("XX000"),
    INVALID_TRACE_OBJECT("XX000"),
    LEAF_NODE_NOT_FOUND("XX000"),

    // --- storageEngine: disk/memory-level invariant violations ---
    INVALID_READ_OFFSET("XX000"),
    FILE_CORRUPTED("XX000"),
    INVALID_PAGE_ID("XX000"),
    INVALID_PAGE_TYPE("XX000"),
    LRU_EVICT("XX000"),
    PAGE_NOT_FOUND_IN_CACHE("XX000"),
    PAGE_IN_USE("XX000"),
    SLOT_OUT_OF_BOUND("XX000"),
    SLOT_SHIFT("XX000"),
    PAGE_FULL("XX000"),
    INVALID_META_ARGUMENT("XX000"),
}
