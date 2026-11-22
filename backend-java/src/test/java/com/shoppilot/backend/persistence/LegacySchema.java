package com.shoppilot.backend.persistence;

/** 历史集成夹具仍精确核验原表；独立 V003 回执结构由 P02 集成用例核验。 */
final class LegacySchema {
    static final String RECEIPT_TABLE = "agent_tool_receipt";
    private static final String ORIGINAL = " AND TABLE_NAME <> '" + RECEIPT_TABLE + "'";
    private static final String TABLES = " FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()"
            + " AND TABLE_TYPE='BASE TABLE'" + ORIGINAL;
    static final String BASE_TABLES = "SELECT TABLE_NAME" + TABLES;
    static final String TABLE_COUNT = "SELECT COUNT(*)" + TABLES;
    static final String COLUMN_COUNT = "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()" + ORIGINAL;
    static final String CONSTRAINT_COUNT = "SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS"
            + " WHERE CONSTRAINT_SCHEMA=DATABASE() AND CONSTRAINT_TYPE=?" + ORIGINAL;

    private LegacySchema() { }
}
