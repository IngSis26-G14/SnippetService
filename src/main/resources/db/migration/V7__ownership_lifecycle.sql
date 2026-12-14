CREATE TABLE snippet_ownership_lifecycle (
    snippet_id UUID PRIMARY KEY,
    owner_id VARCHAR(255),
    state VARCHAR(32) NOT NULL CHECK (state IN
        ('UNRESOLVED','PENDING_REGISTRATION','ACTIVE','PENDING_DELETION','DELETED')),
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_error VARCHAR(255),
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ownership_identity CHECK (
        (state = 'UNRESOLVED' AND owner_id IS NULL) OR
        (state <> 'UNRESOLVED' AND owner_id IS NOT NULL)
    )
);
INSERT INTO snippet_ownership_lifecycle (snippet_id, state)
SELECT id, 'UNRESOLVED' FROM snippet;
CREATE INDEX idx_ownership_pending ON snippet_ownership_lifecycle (next_attempt_at, snippet_id)
WHERE state IN ('UNRESOLVED','PENDING_REGISTRATION','PENDING_DELETION');
