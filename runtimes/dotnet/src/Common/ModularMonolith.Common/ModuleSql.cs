using System.Text.RegularExpressions;

namespace ModularMonolith.Common;

/// <summary>
/// SQL shared by every module's outbox and inbox. Only the schema differs, and it comes from the module's
/// own DbContext mapping, validated as a plain lower-case identifier before it is put into the statement.
/// </summary>
internal static partial class ModuleSql
{
    public static string ClaimOutboxBatch(string schema, int batchSize) =>
        $$"""
        SELECT * FROM {{Schema(schema)}}.outbox_messages
        WHERE processed_on_utc IS NULL
          AND attempt_count < @MaxAttempts
          AND (next_attempt_on_utc IS NULL OR next_attempt_on_utc <= now())
        ORDER BY occurred_on_utc
        LIMIT {{batchSize}}
        FOR UPDATE SKIP LOCKED
        """;

    public static string InsertOutboxMessage(string schema) =>
        $"""
        INSERT INTO {Schema(schema)}.outbox_messages (id, type, content, trace_parent, occurred_on_utc)
        VALUES (@Id, @Type, CAST(@Content AS jsonb), @TraceParent, @OccurredOnUtc)
        """;

    /// <summary>The handlers that already ran for messages an earlier attempt left unfinished.</summary>
    public static string OutboxConsumersOf(string schema) =>
        $"""
        SELECT outbox_message_id, name
        FROM {Schema(schema)}.outbox_message_consumers
        WHERE outbox_message_id = ANY(@MessageIds)
        """;

    /// <summary>
    /// Records the handlers that ran for a claimed batch and marks its dispatched messages processed. Both
    /// statements go out in one round trip, whatever the size of the batch.
    /// </summary>
    public static string CompleteOutboxBatch(string schema) =>
        $"""
        INSERT INTO {Schema(schema)}.outbox_message_consumers (outbox_message_id, name)
        SELECT unnest(@HandledMessageIds), unnest(@HandlerNames)
        ON CONFLICT DO NOTHING;

        UPDATE {Schema(schema)}.outbox_messages
        SET processed_on_utc = @ProcessedOnUtc, error = NULL, next_attempt_on_utc = NULL
        WHERE id = ANY(@ProcessedIds)
        """;

    /// <summary>
    /// Keeps every worker from claiming messages that are still being handled, or makes them due with zero seconds.
    /// Skips a message that a batch or its own outcome is writing at this moment: both set what comes next.
    /// </summary>
    public static string LeaseOutbox(string schema) =>
        $"""
        UPDATE {Schema(schema)}.outbox_messages
        SET next_attempt_on_utc = clock_timestamp() + make_interval(secs => @LeaseSeconds)
        WHERE id IN (
            SELECT id FROM {Schema(schema)}.outbox_messages
            WHERE id = ANY(@Ids) AND processed_on_utc IS NULL
            FOR UPDATE SKIP LOCKED)
        """;

    public static string MarkOutboxFailed(string schema) =>
        $"""
        UPDATE {Schema(schema)}.outbox_messages
        SET attempt_count = @AttemptCount, error = @Error, next_attempt_on_utc = @NextAttemptOnUtc
        WHERE id = @Id
        """;

    /// <summary>Unprocessed messages whose last dispatch failed: parked ones first, then newest first.</summary>
    public static string ListFailedOutbox(string schema, int limit) =>
        $"""
        SELECT id, type, occurred_on_utc, attempt_count, next_attempt_on_utc, error
        FROM {Schema(schema)}.outbox_messages
        WHERE processed_on_utc IS NULL AND attempt_count > 0
        ORDER BY (attempt_count >= @MaxAttempts) DESC, occurred_on_utc DESC, id DESC
        LIMIT {limit}
        """;

    /// <summary>
    /// Makes a failed message due now. The attempt count stays above zero, so the handlers that already ran are
    /// still skipped.
    /// </summary>
    public static string RetryOutboxMessage(string schema) =>
        $"""
        UPDATE {Schema(schema)}.outbox_messages
        SET attempt_count = LEAST(1, @MaxAttempts - 1), next_attempt_on_utc = NULL
        WHERE id = @Id AND processed_on_utc IS NULL AND attempt_count > 0
        """;

    /// <summary>
    /// Claims a delivery for one subscription and, only when the claim is new, records the message: one round trip
    /// for both. Returns 1 when this transaction owns the delivery and 0 for a duplicate.
    /// </summary>
    public static string ClaimInboxMessage(string schema) =>
        $$"""
        WITH claim AS (
            INSERT INTO {{Schema(schema)}}.inbox_message_consumers (inbox_message_id, name)
            VALUES (@Id, @Name)
            ON CONFLICT DO NOTHING
            RETURNING inbox_message_id
        ), record AS (
            INSERT INTO {{Schema(schema)}}.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc)
            SELECT inbox_message_id, @Type, CAST(@Content AS jsonb), @OccurredOnUtc, now() FROM claim
            ON CONFLICT (id) DO NOTHING
        )
        SELECT COUNT(*)::int FROM claim
        """;

    /// <summary>
    /// <see cref="ClaimInboxMessage"/> for several deliveries of one subscription, returning the ids of those this
    /// transaction owns. The claims are inserted in id order, so two overlapping groups wait for each other instead
    /// of deadlocking.
    /// </summary>
    public static string ClaimInboxMessages(string schema) =>
        $$"""
        WITH delivery AS (
            SELECT unnest(@Ids) AS id, unnest(@Contents) AS content, unnest(@OccurredOnUtc) AS occurred_on_utc
        ), claim AS (
            INSERT INTO {{Schema(schema)}}.inbox_message_consumers (inbox_message_id, name)
            SELECT id, @Name FROM delivery ORDER BY id
            ON CONFLICT DO NOTHING
            RETURNING inbox_message_id
        ), record AS (
            INSERT INTO {{Schema(schema)}}.inbox_messages (id, type, content, occurred_on_utc, processed_on_utc)
            SELECT id, @Type, CAST(content AS jsonb), occurred_on_utc, now()
            FROM delivery WHERE id IN (SELECT inbox_message_id FROM claim) ORDER BY id
            ON CONFLICT (id) DO NOTHING
        )
        SELECT inbox_message_id FROM claim
        """;

    /// <summary>Deletes up to <paramref name="batchSize"/> expired processed outbox rows and their consumers; returns the count.</summary>
    public static string PurgeOutbox(string schema, int batchSize) =>
        $$"""
        WITH expired AS (
            DELETE FROM {{Schema(schema)}}.outbox_messages
            WHERE id IN (
                SELECT id FROM {{Schema(schema)}}.outbox_messages
                WHERE processed_on_utc < now() - make_interval(days => @retention_days)
                ORDER BY processed_on_utc
                LIMIT {{batchSize}})
            RETURNING id
        ), consumers AS (
            DELETE FROM {{Schema(schema)}}.outbox_message_consumers
            WHERE outbox_message_id IN (SELECT id FROM expired)
        )
        SELECT COUNT(*)::int FROM expired
        """;

    /// <summary>Deletes up to <paramref name="batchSize"/> expired inbox records and their consumers; returns the count.</summary>
    public static string PurgeInbox(string schema, int batchSize) =>
        $$"""
        WITH expired AS (
            DELETE FROM {{Schema(schema)}}.inbox_messages
            WHERE id IN (
                SELECT id FROM {{Schema(schema)}}.inbox_messages
                WHERE processed_on_utc < now() - make_interval(days => @retention_days)
                ORDER BY processed_on_utc
                LIMIT {{batchSize}})
            RETURNING id
        ), consumers AS (
            DELETE FROM {{Schema(schema)}}.inbox_message_consumers
            WHERE inbox_message_id IN (SELECT id FROM expired)
        )
        SELECT COUNT(*)::int FROM expired
        """;

    private static string Schema(string schema) =>
        SchemaName().IsMatch(schema)
            ? schema
            : throw new InvalidOperationException($"'{schema}' is not a valid module schema name.");

    [GeneratedRegex("^[a-z][a-z0-9_]*$")]
    private static partial Regex SchemaName();
}
