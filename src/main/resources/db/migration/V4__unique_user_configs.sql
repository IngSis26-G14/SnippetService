ALTER TABLE format_config
    ADD CONSTRAINT uq_format_config_user
        UNIQUE (user_id);

ALTER TABLE lint_config
    ADD CONSTRAINT uq_lint_config_user
        UNIQUE (user_id);