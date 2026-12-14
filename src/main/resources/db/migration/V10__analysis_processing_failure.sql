ALTER TABLE analysis_event_processing
    DROP CONSTRAINT analysis_event_processing_state_check;

ALTER TABLE analysis_event_processing
    ADD CONSTRAINT analysis_event_processing_state_check
        CHECK (
            state IN (
                      'PENDING',
                      'PROCESSING',
                      'COMPLETED',
                      'SKIPPED',
                      'FAILED'
                )
            );

ALTER TABLE analysis_event_processing
    DROP CONSTRAINT analysis_processing_completion;

ALTER TABLE analysis_event_processing
    ADD CONSTRAINT analysis_processing_completion
        CHECK (
            (
                state IN ('COMPLETED', 'SKIPPED', 'FAILED')
                    AND completed_at IS NOT NULL
                )
                OR
            (
                state IN ('PENDING', 'PROCESSING')
                    AND completed_at IS NULL
                )
            );