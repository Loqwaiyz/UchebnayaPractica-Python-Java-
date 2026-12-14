\set ON_ERROR_STOP on
BEGIN;
CREATE SCHEMA practice_stage5;
SET LOCAL search_path TO practice_stage5;
\ir schema.sql
COMMIT;
