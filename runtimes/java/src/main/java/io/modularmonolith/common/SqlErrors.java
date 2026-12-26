package io.modularmonolith.common;

import java.sql.SQLException;

public final class SqlErrors {
    private SqlErrors() {
    }

    /** True when {@code error} is PostgreSQL's unique violation (23505) of the index {@code indexName}. */
    public static boolean isUniqueViolation(Throwable error, String indexName) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && "23505".equals(sql.getSQLState())
                    && String.valueOf(sql.getMessage()).contains(indexName)) {
                return true;
            }
        }
        return false;
    }
}
