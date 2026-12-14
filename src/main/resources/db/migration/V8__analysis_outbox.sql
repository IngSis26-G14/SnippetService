CREATE TABLE analysis_outbox (
    event_id UUID PRIMARY KEY,
    event_type VARCHAR(32) NOT NULL CHECK (event_type IN ('FORMAT', 'LINT', 'TEST_EXECUTION')),
    snippet_id UUID NOT NULL,
    user_id VARCHAR(255) NOT NULL CHECK (length(trim(user_id)) > 0),
    source_revision UUID NOT NULL,
    config_revision UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING', 'CLAIMED', 'PUBLISHED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    claim_token UUID,
    claim_expires_at TIMESTAMPTZ,
    published_at TIMESTAMPTZ,
    last_error VARCHAR(255),
    CONSTRAINT analysis_outbox_revision CHECK (
        (event_type IN ('FORMAT', 'LINT') AND config_revision IS NOT NULL) OR
        (event_type = 'TEST_EXECUTION' AND config_revision IS NULL)
    ),
    CONSTRAINT analysis_outbox_claim CHECK (
        (state = 'CLAIMED' AND claim_token IS NOT NULL AND claim_expires_at IS NOT NULL) OR
        (state <> 'CLAIMED' AND claim_token IS NULL AND claim_expires_at IS NULL)
    ),
    CONSTRAINT analysis_outbox_published CHECK (
        (state = 'PUBLISHED' AND published_at IS NOT NULL) OR
        (state <> 'PUBLISHED' AND published_at IS NULL)
    )
);

CREATE INDEX idx_analysis_outbox_pending ON analysis_outbox (next_attempt_at, created_at, event_id)
    WHERE state = 'PENDING';
CREATE INDEX idx_analysis_outbox_expired ON analysis_outbox (claim_expires_at, created_at, event_id)
    WHERE state = 'CLAIMED';
