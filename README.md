## Redis Pending-Message Recovery and Dead-Letter Handling (V10)

### Pending-message recovery

The analysis consumer uses Redis XAUTOCLAIM to recover abandoned messages from the consumer group's Pending Entries List (PEL).

Recovery operates on bounded pages and preserves the continuation cursor returned by Redis.

Each polling cycle processes a recovery page and subsequently reads newly published messages.

Recovered messages pass through the existing V9 durable processing mechanism. Redis message ownership does not replace PostgreSQL processing claims.

### Processing attempt limits

Processing attempts are counted durably in PostgreSQL.

Duplicate deliveries and competing workers encountering a valid active claim do not consume additional processing attempts.

Once the configured attempt budget is exhausted, an eligible processing record transitions to the terminal FAILED state.

A valid active worker cannot be prematurely marked as failed.

### Dead-letter handling

The following messages are transferred to the dead-letter stream:

- Events with exhausted processing attempts.
- Malformed messages detected during recovery.
- Invalid or contradictory event payloads detected during recovery.

Dead-letter entries preserve the original stream, consumer group, record ID, payload and failure category.

Publication and acknowledgment are executed within one Redis Lua script. The script checks that the original record remains pending before publishing its dead-letter entry.

If publication fails, the original message remains pending. Repeating a successfully completed transfer does not create another dead-letter entry for the same acknowledged Redis record.

### Configuration

- `ANALYSIS_MAX_ATTEMPTS`: default 5.
- `ANALYSIS_RECOVERY_MIN_IDLE_MS`: default 60000.
- `ANALYSIS_RECOVERY_BATCH_SIZE`: default 10.
- `ANALYSIS_DEAD_LETTER_STREAM`: default snippet-analysis-dead-letter.

The processing lease remains independently configurable through `ANALYSIS_PROCESSING_LEASE_MS`.

### Operational limitations

Recovery requires Redis 6.2 or later. Redis 7 additionally reports deleted pending entries.

Deleted pending entries are reported through application logs. Their original payloads cannot be recovered from Redis.

The dead-letter implementation assumes the current standalone Redis deployment. Redis Cluster would require compatible stream key hash slots.

Redis durability remains dependent on its persistence configuration.

Dead-letter replay, automatic history pruning and operational alerting are not implemented in V10.

Automatic business-event producers remain disconnected until V11.

### Verification

Eight additional integration tests use disposable PostgreSQL and Redis containers to verify abandoned-message recovery, cursor traversal, retry exhaustion, active worker protection, malformed-message handling, dead-letter publication failures and deleted pending entries.

The complete V10 regression suite passes 67 tests with zero failures, errors or skipped tests.