-- V14 (imports): the jar the user chose for the expenses of a statement. The importer used to guess it from keywords.
-- NULL only for imports created before this migration; one of those that is still waiting for its file has no jar to
-- take its expenses from, so they are skipped with a reason.
ALTER TABLE statement_imports ADD COLUMN jar_id UUID;
