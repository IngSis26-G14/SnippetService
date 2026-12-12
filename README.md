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
Formatting and linting lock the matching revision before saving results. User rule changes
still need configuration revisions to invalidate results computed with obsolete settings.

Deletion removes metadata before asking Auth-service to remove permissions. Creation registers
ownership after metadata commits. Failures between services still require reconciliation.
Historical, deleted, and failed-upload assets are retained for in-flight readers and ambiguous
commits. Until reconciliation exists, reclaim assets only during offline maintenance with
writers and readers drained, after checking current database pointers and backup retention.
