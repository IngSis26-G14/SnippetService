CREATE TABLE analysis_event_processing (
                                           event_id UUID PRIMARY KEY,

                                           event_type VARCHAR(32) NOT NULL CHECK (
                                               event_type IN ('FORMAT', 'LINT', 'TEST_EXECUTION')
                                               ),

                                           snippet_id UUID NOT NULL,

                                           payload_hash VARCHAR(64) NOT NULL,

                                           state VARCHAR(16) NOT NULL DEFAULT 'PENDING'
                                               CHECK (
                                                   state IN (
                                                             'PENDING',
                                                             'PROCESSING',
                                                             'COMPLETED',
                                                             'SKIPPED'
                                                       )
                                                   ),

                                           claim_token UUID,

                                           claim_expires_at TIMESTAMPTZ,

                                           attempts INTEGER NOT NULL DEFAULT 0
                                               CHECK (attempts >= 0),

                                           effective_owner_id VARCHAR(255),

                                           effective_source_revision UUID,

                                           effective_config_revision UUID,

                                           created_at TIMESTAMPTZ NOT NULL DEFAULT now(),

                                           updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),

                                           completed_at TIMESTAMPTZ,

                                           last_error VARCHAR(255),

                                           CONSTRAINT analysis_processing_claim CHECK (
                                               (
                                                   state = 'PROCESSING'
                                                       AND claim_token IS NOT NULL
                                                       AND claim_expires_at IS NOT NULL
                                                   )
                                                   OR
                                               (
                                                   state <> 'PROCESSING'
                                                       AND claim_token IS NULL
                                                       AND claim_expires_at IS NULL
                                                   )
                                               ),

                                           CONSTRAINT analysis_processing_completion CHECK (
                                               (
                                                   state IN ('COMPLETED', 'SKIPPED')
                                                       AND completed_at IS NOT NULL
                                                   )
                                                   OR
                                               (
                                                   state IN ('PENDING', 'PROCESSING')
                                                       AND completed_at IS NULL
                                                   )
                                               ),

                                           CONSTRAINT analysis_processing_effective_revision CHECK (
                                               (
                                                   effective_owner_id IS NULL
                                                       AND effective_source_revision IS NULL
                                                       AND effective_config_revision IS NULL
                                                   )
                                                   OR
                                               (
                                                   effective_owner_id IS NOT NULL
                                                       AND effective_source_revision IS NOT NULL
                                                       AND (
                                                       (
                                                           event_type IN ('FORMAT', 'LINT')
                                                               AND effective_config_revision IS NOT NULL
                                                           )
                                                           OR
                                                       (
                                                           event_type = 'TEST_EXECUTION'
                                                               AND effective_config_revision IS NULL
                                                           )
                                                       )
                                                   )
                                               )
);

CREATE INDEX idx_analysis_processing_expired
    ON analysis_event_processing (claim_expires_at)
    WHERE state = 'PROCESSING';