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
