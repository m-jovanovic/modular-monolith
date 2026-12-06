package io.modularmonolith.common.infrastructure;

public record ModuleMessagingSql(
        String insertOutboxSql,
        String selectPendingOutboxSql,
        String checkOutboxConsumerSql,
        String insertOutboxConsumerSql,
        String markOutboxProcessedSql,
        String insertInboxConsumerIfAbsentSql,
        String insertInboxMessageIfAbsentSql) {
}
