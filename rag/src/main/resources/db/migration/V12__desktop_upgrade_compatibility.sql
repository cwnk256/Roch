-- The original desktop installer used versions 8 and 9 for these desktop fields.
-- Their history stays intact. Apply the OCR schema from the main lineage here.
DO $upgrade$
BEGIN
    IF to_regclass('ocr_pdf_imports') IS NULL OR to_regclass('ocr_index_publication') IS NULL THEN
        IF to_regclass('desktop_index_connection') IS NULL THEN
            RAISE EXCEPTION 'Roch OCR migration history does not match the schema';
        END IF;

        CREATE TABLE ocr_pdf_imports (
            job_id UUID PRIMARY KEY,
            document_id VARCHAR(32) NOT NULL UNIQUE,
            file_name TEXT NOT NULL,
            source_pdf BYTEA,
            status VARCHAR(12) NOT NULL CHECK (status IN ('QUEUED', 'RUNNING', 'INDEXING', 'SUCCEEDED', 'FAILED')),
            current_page INTEGER NOT NULL DEFAULT 0,
            total_pages INTEGER NOT NULL DEFAULT 0,
            failed_page INTEGER,
            message TEXT NOT NULL,
            result_chunk_count INTEGER,
            result_duplicated BOOLEAN,
            queued_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
        );
        CREATE INDEX idx_ocr_pdf_imports_queue ON ocr_pdf_imports (queued_at, job_id) WHERE status = 'QUEUED';
        CREATE INDEX idx_ocr_pdf_imports_running ON ocr_pdf_imports (status) WHERE status IN ('RUNNING', 'INDEXING');

        CREATE TABLE ocr_index_publication (
            document_id VARCHAR(32) PRIMARY KEY,
            active_generation UUID,
            source_published BOOLEAN NOT NULL
        );
    END IF;
END
$upgrade$;

CREATE TABLE IF NOT EXISTS desktop_index_connection (
    singleton_id smallint PRIMARY KEY CHECK (singleton_id = 1),
    collection_name varchar(128) NOT NULL
);

ALTER TABLE document_tasks ADD COLUMN IF NOT EXISTS generation_snapshot_json TEXT;
