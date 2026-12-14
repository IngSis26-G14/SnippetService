ALTER TABLE format_config
    ADD COLUMN revision UUID;

UPDATE format_config
SET revision = id;

ALTER TABLE format_config
    ALTER COLUMN revision SET NOT NULL;


ALTER TABLE lint_config
    ADD COLUMN revision UUID;

UPDATE lint_config
SET revision = id;

ALTER TABLE lint_config
    ALTER COLUMN revision SET NOT NULL;


ALTER TABLE log
    ADD COLUMN source_revision UUID,
    ADD COLUMN config_revision UUID,
    ADD COLUMN config_owner_id VARCHAR(255);
