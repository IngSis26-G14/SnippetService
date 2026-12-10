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
