# snippet-service

Source: https://github.com/IngSisG10/snippet-service (commit `47ff75be892069ea5905e2cca21974cf356f555d`).

Included: Models, DTOs, repositories, events, exceptions, mapping utilities, logging service.

## Configure manually

1. PostgreSQL URL, credentials and migrations/schema.
2. Seed language PrintScript and tags validation, lint, format, test_execution, snippet_execution.
3. Auth issuer/audience/claims, service API key and CORS origins.
4. Asset, auth and PrintScript HTTP clients and their URLs.
5. Redis connection, streams, producers and consumers.
6. Restore integration-dependent snippet/test/rules/user/formatting/lint configuration services and controllers after wiring their dependencies.

No Docker, credentials, authentication configuration, deployment workflows or monitoring agents were copied.

Organization repository: https://github.com/IngSis26-G14/SnippetService

## Source revisions

V5 assigns each existing snippet its own ID as its initial source revision and preserves its
`code_url`. New sources use a fresh `revision-<uuid>.ps` object for each upload. Stop older
service instances and drain in-flight work before applying V5. Older binaries assume mutable
UUID keys. Run all instances on the revision-aware version before accepting writes again.

An update commits the new pointer, revision, and invalidation of format/lint results in one
PostgreSQL transaction. Competing edits based on the same revision return 409 for the loser.
Formatting and linting lock the matching source and configuration revisions before saving results.

Deletion removes metadata before asking Auth-service to remove permissions. Creation registers
ownership after metadata commits. V7 reconciles failures between these services.
Historical, deleted, and failed-upload assets are retained for in-flight readers and ambiguous
commits. Reclaim assets only during offline maintenance with
writers and readers drained, after checking current database pointers and backup retention.

## Ownership lifecycle (V7)

Deploy AuthService V7A before SnippetService V7B. Stop older SnippetService instances before
applying migration V7; they must not continue writing snippets without lifecycle rows.

Flyway V7 places existing snippets in UNRESOLVED without inventing an owner. The scheduled
worker resolves them through Auth-service's internal owner endpoint. They become readable
only after that lookup succeeds. New snippets commit metadata and PENDING_REGISTRATION in
one local transaction. Successful remote registration activates the snippet. If registration
has an uncertain outcome, POST /snippets returns HTTP 202 with
`{"id":"<uuid>","status":"PENDING_REGISTRATION"}`. The owner can query
GET /snippets/{id}/status using a human access token. Once ACTIVE, normal POST /snippets
returns the existing HTTP 201 body `{"id":"<uuid>"}`.
The frontend must distinguish 201 from 202 and poll the owner-only status endpoint for
pending creations. Existing snippets are temporarily unavailable until trusted owner
reconciliation succeeds.

Deletion checks both the human OWNER permission and the immutable local owner. It commits
metadata cleanup and PENDING_DELETION together, then retries remote unregistration. Owner
DELETE retries return 204 even after Auth-service permissions are gone. Deleted assets remain
available for the existing offline retention process. Normal reads require ACTIVE state.
Requests already in flight may finish a remote read after deletion, while local write
transactions recheck ACTIVE under a row lock before committing.

The worker polls a bounded batch, retries failed operations with capped exponential delay,
and records the exception class without secrets. Concurrent workers may repeat remote
requests. Auth-service makes those requests idempotent, and local state transitions are
conditional. Persistent 403/409 ownership conflicts stay pending with a 24-hour retry delay and require
operator investigation. Set OWNERSHIP_RECONCILIATION_ENABLED=false to pause scheduling.
An entirely new POST /snippets request may create a second snippet if the first response
was lost because public creation idempotency keys are outside this milestone.

## Analysis outbox (V8)

Deploy this version only after V7B and apply Flyway V8 before starting the relay. The
`analysis_outbox` table stores a stable event UUID, type, snippet and user identity, source
revision, applicable configuration revision, creation time, publication state, attempts,
claim token and lease, next retry time, published time, and a safe failure class. It has no
cascading snippet foreign key, so deletion cannot remove unpublished events.

`AnalysisOutboxRepository.enqueue` requires an existing PostgreSQL transaction. A future
business mutation can insert its event in the same transaction; rollback removes both.
Enqueue does not contact Redis. No automatic snippet or configuration event producers are
connected in V8, so deploying the relay alone creates no automatic analysis jobs.

The relay attempts at most one configured batch per invocation. It claims one event using
`FOR UPDATE SKIP LOCKED`, commits the claim, then publishes it to the existing Redis Stream
before claiming the next event. It marks a row PUBLISHED only after Redis
returns a record ID. Failed publication returns a row to PENDING with capped exponential
backoff. An expired claim is eligible again; a claim token prevents an old worker from
finalizing a newer claim. Claims and publication use separate short database transactions.

Publication is **at least once**. A crash after Redis accepts a message and before the
PUBLISHED update can produce a duplicate message with the same logical event UUID and
payload. Redis accepting a message does not establish consumer success or immunity from
Redis data loss. The consumer still accepts legacy messages without revision fields; new
outbox events include `sourceRevision` and, for FORMAT/LINT, `configRevision`.
Consumer idempotency, revision validation and pending-message recovery are needed before
connecting automatic business-event producers. Outbox rows are retained; pruning is not
implemented.

Relay settings: `OUTBOX_RELAY_ENABLED` (default `true`), `OUTBOX_BATCH_SIZE` (default 25,
clamped to 1..100), `OUTBOX_INTERVAL_MS` (default 5000), and `OUTBOX_CLAIM_LEASE_MS`
(default 30000; valid range 10000..3600000). The lease must exceed the Redis command
timeout plus the expected local publication-finalization time with a safety margin. With
the default 5-second Redis timeout, use at least 10 seconds; increase the lease if the
Redis timeout is raised. Disable the relay while staging the migration if needed.
Redis Stream and group settings remain `app.redis.streams.analysis` and
`app.redis.groups.analysis`.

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

## Automatic Analysis Event Producers (V11)

### Automatic event triggers

- Snippet activation: FORMAT and LINT.
- Legacy ownership resolution: FORMAT and LINT.
- Source replacement: FORMAT, LINT and TEST_EXECUTION.
- Formatting configuration change: FORMAT for owned active snippets.
- Linting configuration change: LINT for owned active snippets.

Unchanged configuration requests and snippet deletion
do not generate analysis events.

### Transactional guarantees

Business modifications and outbox events are committed
within the same PostgreSQL transaction.

If outbox insertion fails, the corresponding business
modification is rolled back.

Events identify the trusted snippet owner and the
applicable source and configuration revisions.

### Concurrency

Source replacement and ownership activation acquire
configuration locks before modifying lifecycle and
snippet state.

The lock order is:

FORMAT configuration -> LINT configuration ->
ownership lifecycle -> snippet -> outbox insertion.

Configuration changes use their corresponding
configuration lock.

This prevents concurrent source and configuration changes
from losing the final revision combination.

### Configuration

ANALYSIS_PRODUCERS_ENABLED=false

Automatic producers are disabled by default.
Enable them consistently across application replicas
after verifying the Redis consumer group, outbox relay
and downstream service connectivity.

Existing active snippets are not automatically backfilled
when the feature flag is enabled.

### Verification

Ten additional integration tests cover transactional
event production, rollback, ownership filtering,
concurrent modifications and the complete asynchronous
pipeline using PostgreSQL and Redis.

External microservice clients are mocked.

### Additional corrections

- Enforce the maximum attempt budget during claim acquisition.
- Restore previous documentation.

## V12E interactive execution gateway

The public plain JSON WebSocket endpoint is `/ws/snippets/execution`. It is disabled by
default (`INTERACTIVE_GATEWAY_ENABLED=false`). The browser sends a first message
`{"type":"START","accessToken":"<Auth0 token>","snippetId":"<UUID>"}`; the token is
verified with the configured JWT decoder and must identify a human user. SnippetService
checks ACTIVE ownership and AuthService READ permission, then loads the immutable asset
referenced by the captured snippet metadata. A later edit does not alter that execution.
The Auth0 token never reaches PrintScriptService.

SnippetService connects to `/internal/printscript/execution` at the configured trusted
PrintScriptService host, using `X-API-Key` during the handshake. It sends START with the
stored version and source. The browser may then send `INPUT` with the current request ID
and a string value (including an empty string), or `CANCEL`. The gateway forwards ordered
`OUTPUT`, `INPUT_REQUIRED`, `COMPLETED`, `FAILED`, `CANCELLED`, and `TIMED_OUT` events.
Only an explicit `COMPLETED` event means success. An unexpected downstream close produces
a sanitized `FAILED` event if the browser is still connected. Gateway authentication,
authorization, capacity and transport failures use `{"type":"FAILED","text":"<safe reason>"}`;
timeouts use `TIMED_OUT`. At most one terminal event is sent per browser connection.

Limits: `INTERACTIVE_GATEWAY_MAX_CONNECTIONS` (16),
`INTERACTIVE_GATEWAY_MAX_CONNECTIONS_PER_USER` (2),
`INTERACTIVE_GATEWAY_MAX_UNAUTHENTICATED` (4),
`INTERACTIVE_GATEWAY_START_TIMEOUT_MS` (10000),
`INTERACTIVE_GATEWAY_CONNECT_TIMEOUT_MS` (5000), and
`INTERACTIVE_GATEWAY_MAX_DURATION_MS` (300000). The gateway also stops execution by JWT
expiration. Browser messages are limited to 16 KiB, downstream frames to 1 MiB, and
network writes have a five-second transport deadline. Worker pools and queues are bounded.
Disconnects, terminal events, deadlines and application shutdown cancel or close both
sides and clean up capacity. Immediate permission-revocation propagation is not supported;
authorization occurs at execution start.

Allow the configured browser origins and WebSocket Upgrade through the reverse proxy. Use
HTTPS/WSS and trusted internal networking in production. Enabling the gateway also requires
enabling PrintScriptService's internal WebSocket feature. Sessions are per connection and
cannot be reattached after a disconnect. Batch execution and asynchronous analysis remain
unchanged. Integration tests use a random-port server, signed JWTs, real WebSocket clients,
an in-process WebSocket upstream and disposable PostgreSQL; AuthService and AssetService
are mocked.

### V12E lifecycle hardening

Admission, initialization registration, deadlines and connection cleanup share a short-lived
state lock. Network operations run outside that lock. A connection retains capacity while
initialization, browser commands, upstream callbacks or its dedicated close task are active.
The bounded close executor cancels or aborts the upstream and serializes browser terminal
writes and closure; the deadline scheduler does not perform socket I/O. The START timer is
cancelled on successful initialization. JWT expiration is also checked before authorization,
asset retrieval and upstream START. Normal output cannot follow a selected terminal event.

The internal HTTP client's handshake cancellation is best-effort; a late socket is aborted
by the completion/onOpen path. Transport write and close deadlines depend on the configured
Tomcat implementation. Limits are per replica, not distributed. Live Auth0 and production
reverse-proxy/TLS behavior remain to be verified. The gateway stays disabled by default.

## Complete snippet updates and compliance ordering (US 2, 4, 5)

`PUT /snippets/{id}` accepts optional `content`, `name`, `description`,
`languageName`, and `version` fields. At least one must be provided; omitted/null
fields retain their value and a blank description clears it. The existing
WRITE permission and ACTIVE lifecycle checks apply. Only PrintScript 1.0/1.1
are supported. Content, language or version changes are validated against the
target version and produce an immutable source revision. Metadata, source
pointer, invalidation of obsolete analysis results and automatic outbox events
commit in one database transaction. Display-only edits preserve the revision
and do not enqueue analysis. Failed database writes can leave unreferenced
immutable assets; the previous committed source remains available.

`GET /snippets?sortBy=compliance&direction=asc` orders valid, pending, invalid;
`desc` reverses those ranks. Unknown statuses always follow known statuses.
Ties use creation time descending and then UUID ascending. Scope, name,
language and compliance filters apply before pagination. Status is computed
from the current source and owner's lint configuration revision and reused
for filtering, ranking and response. The compliance path loads the authorized
matching metadata and performs per-snippet status reads and in-memory sorting;
it is not optimized for very large collections and concurrent analysis updates
can change the ordering between requests. No asset contents are loaded.

