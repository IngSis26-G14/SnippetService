CREATE TABLE engine_revalidation (
    snippet_id UUID NOT NULL REFERENCES snippet(id) ON DELETE CASCADE,
    source_revision UUID NOT NULL,
    engine_version VARCHAR(100) NOT NULL,
    state VARCHAR(16) NOT NULL CHECK (state IN ('PENDING', 'VALID', 'INVALID')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at TIMESTAMPTZ,
    log_id UUID REFERENCES log(id) ON DELETE CASCADE,
    last_error VARCHAR(255),
    PRIMARY KEY (snippet_id, source_revision, engine_version),
    CHECK ((state = 'PENDING' AND completed_at IS NULL AND log_id IS NULL)
        OR (state IN ('VALID', 'INVALID') AND completed_at IS NOT NULL AND log_id IS NOT NULL))
);
