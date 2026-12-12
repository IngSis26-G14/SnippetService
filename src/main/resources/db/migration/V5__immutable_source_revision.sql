ALTER TABLE snippet ADD COLUMN source_revision UUID;

-- Each pre-existing snippet has one legacy asset. Keep its code_url unchanged.
UPDATE snippet SET source_revision = id;

ALTER TABLE snippet ALTER COLUMN source_revision SET NOT NULL;
