CREATE TABLE language (
                          id UUID PRIMARY KEY,
                          name VARCHAR(255) NOT NULL
);

CREATE TABLE tag (
                     id UUID PRIMARY KEY,
                     name VARCHAR(255) NOT NULL
);

CREATE TABLE snippet (
                         id UUID PRIMARY KEY,
                         name VARCHAR(255) NOT NULL,
                         code_url VARCHAR(255) NOT NULL,
                         language_id UUID NOT NULL,
                         description VARCHAR(255),
                         version VARCHAR(255) NOT NULL,
                         created_at TIMESTAMP(6) NOT NULL,
                         updated_at TIMESTAMP(6) NOT NULL,

                         CONSTRAINT fk_snippet_language
                             FOREIGN KEY (language_id)
                                 REFERENCES language(id)
);

CREATE TABLE test (
                      id UUID PRIMARY KEY,
                      snippet_id UUID NOT NULL,
                      name VARCHAR(255) NOT NULL,

                      CONSTRAINT fk_test_snippet
                          FOREIGN KEY (snippet_id)
                              REFERENCES snippet(id)
);

CREATE TABLE test_input (
                            test_id UUID NOT NULL,
                            input_value VARCHAR(255),

                            CONSTRAINT fk_test_input
                                FOREIGN KEY (test_id)
                                    REFERENCES test(id)
                                    ON DELETE CASCADE
);

CREATE TABLE test_output (
                             test_id UUID NOT NULL,
                             output_value VARCHAR(255),

                             CONSTRAINT fk_test_output
                                 FOREIGN KEY (test_id)
                                     REFERENCES test(id)
                                     ON DELETE CASCADE
);

CREATE TABLE log (
                     id UUID PRIMARY KEY,
                     tag_id UUID NOT NULL,
                     snippet_id UUID,
                     test_id UUID,
                     date TIMESTAMP(6) NOT NULL,

                     CONSTRAINT fk_log_tag
                         FOREIGN KEY (tag_id)
                             REFERENCES tag(id),

                     CONSTRAINT fk_log_snippet
                         FOREIGN KEY (snippet_id)
                             REFERENCES snippet(id),

                     CONSTRAINT fk_log_test
                         FOREIGN KEY (test_id)
                             REFERENCES test(id)
);

CREATE TABLE data (
                      id UUID PRIMARY KEY,
                      log_id UUID NOT NULL,
                      name VARCHAR(255) NOT NULL,
                      data TEXT NOT NULL,

                      CONSTRAINT fk_data_log
                          FOREIGN KEY (log_id)
                              REFERENCES log(id)
                              ON DELETE CASCADE
);

CREATE TABLE format_config (
                               id UUID PRIMARY KEY,
                               user_id VARCHAR(255) NOT NULL,
                               config TEXT NOT NULL
);

CREATE TABLE lint_config (
                             id UUID PRIMARY KEY,
                             user_id VARCHAR(255) NOT NULL,
                             config TEXT NOT NULL
);

CREATE INDEX idx_snippet_language
    ON snippet(language_id);

CREATE INDEX idx_test_snippet
    ON test(snippet_id);

CREATE INDEX idx_log_snippet
    ON log(snippet_id);

CREATE INDEX idx_log_test
    ON log(test_id);

CREATE INDEX idx_data_log
    ON data(log_id);

CREATE INDEX idx_format_config_user
    ON format_config(user_id);

CREATE INDEX idx_lint_config_user
    ON lint_config(user_id);

ALTER TABLE test_input
    ADD COLUMN position INTEGER NOT NULL;

ALTER TABLE test_input
    ADD PRIMARY KEY (test_id, position);

ALTER TABLE test_output
    ADD COLUMN position INTEGER NOT NULL;

ALTER TABLE test_output
    ADD PRIMARY KEY (test_id, position);