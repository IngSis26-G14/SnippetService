## Durable Analysis Consumer Processing (V9)

### Overview

Analysis events are processed using durable PostgreSQL processing records keyed by their logical event UUID.

Redis Streams provides at-least-once message delivery. Multiple Redis records may therefore represent the same logical event.

The consumer uses PostgreSQL to provide effectively-once committed results, rather than exactly-once external computation.

### Processing lifecycle

Each analysis event transitions through the following states:

- `PENDING`: available for processing.
- `PROCESSING`: acquired by a worker with a bounded processing lease.
- `COMPLETED`: results have been successfully committed.
- `SKIPPED`: the event is permanently obsolete or its snippet is unavailable.

`COMPLETED` and `SKIPPED` are terminal states.

Processing records survive snippet deletion so duplicate deliveries remain identifiable.

A deterministic SHA-256 payload fingerprint detects contradictory payloads sharing the same logical event UUID.

### Processing claims

Workers acquire processing claims through short PostgreSQL transactions.

Each claim contains a unique token and expiration timestamp. Expired claims can be acquired by another worker.

Claim renewal is conditional on the existing claim remaining valid. An expired or replaced worker cannot renew its claim or commit results.

Background test execution renews the processing lease between external requests.

### Source and configuration revisions

FORMAT and LINT events identify the expected source and configuration revisions.

TEST_EXECUTION events identify the expected source revision and do not carry a configuration revision.

Ownership is resolved from the durable snippet ownership lifecycle. The event's userId is never used to select the configuration owner.

Obsolete revisions are rejected before external computation when detected.

Revisions are checked again during final result persistence, preventing results from being committed against changed source code or configuration.

Legacy events without revision identities pin their effective revisions on the first successful snapshot assignment. Subsequent attempts preserve those identities.

### Atomic result persistence

External calls to AssetService and PrintScriptService occur outside PostgreSQL transactions.

The final persistence transaction verifies:

1. The current processing claim.
2. Event and operation identity.
3. Previously pinned revision identities.
4. Configuration revision, where applicable.
5. Active ownership lifecycle and trusted owner.
6. Source revision.
7. Test definitions, where applicable.

Analysis results and event completion commit within the same local transaction.

If persistence fails, neither the results nor the completion record may remain committed.

### Background test execution

Background test batches are computed in memory before persistence.

All test results and the event completion record are committed atomically.

A failed test assertion is a valid execution result and is not treated as an infrastructure failure.

If an external operation fails, no partial batch is persisted.

The complete test set is verified before persistence. If a test is added, modified or deleted during computation, the batch is rejected and can be retried against the current test definitions, provided the source revision remains valid.

An empty test batch still completes its logical event.

Manual test execution also validates the source revision used during computation before persisting results.

### Redis acknowledgment policy

Redis messages are acknowledged only after a durable terminal processing outcome:

- `COMPLETED`: acknowledge.
- `ALREADY_TERMINAL`: acknowledge.
- `SKIPPED`: acknowledge.
- `BUSY`: leave pending.
- `RETRYABLE`: leave pending.
- `INVALID_PAYLOAD`: leave pending.

If a worker commits results but stops before acknowledging Redis, subsequent delivery recognizes the durable terminal state and does not duplicate committed results.

### Configuration

`ANALYSIS_PROCESSING_LEASE_MS`

Default: `60000`

Supported range: 60000–3600000 milliseconds.

The processing lease must accommodate external HTTP timeouts and local database finalization, with an adequate safety margin.

### Transaction boundaries

The event orchestrator must execute outside an active transaction or transaction synchronization scope.

Individual repository operations and final persistence operations establish their own short transactions.

Final persistence follows the lock order:

Processing record → configuration, when applicable → ownership lifecycle → snippet → test definitions and result persistence.

### Remaining limitations

- External computation may be repeated following worker crashes or expired claims.
- Automatic Redis pending-entry recovery and dead-letter handling are implemented in V10, not V9.
- Automatic business-event producers remain disconnected until V11.
- Processing history is retained; automatic pruning is not implemented.
- Historical test execution logs do not yet expose independent source or test-definition revision metadata.

### Verification

Integration tests use disposable PostgreSQL and Redis containers, with external microservice clients mocked.

Coverage includes concurrent claims, duplicate deliveries, expired workers, legacy events, revision changes during computation, transactional rollback, background batch persistence and Redis acknowledgment behavior.

Live external microservice integration remains a separate verification step.