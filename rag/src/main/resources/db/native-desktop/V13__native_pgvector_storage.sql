-- Native Windows uses a separate PostgreSQL cluster. Milvus records are never reinterpreted as pgvector data.
DO $native$
BEGIN
    IF EXISTS (SELECT 1 FROM desktop_index_connection)
        OR EXISTS (SELECT 1 FROM document_chunks)
        OR EXISTS (SELECT 1 FROM document_vector_cleanup)
        OR EXISTS (SELECT 1 FROM ocr_pdf_imports)
        OR EXISTS (SELECT 1 FROM document_tasks)
        OR EXISTS (SELECT 1 FROM chat_conversations) THEN
        RAISE EXCEPTION 'Native Windows requires a new dedicated Roch database; the existing database was preserved';
    END IF;
END
$native$;

CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public;

CREATE TABLE roch_document_vectors (
    id uuid PRIMARY KEY,
    content text NOT NULL,
    metadata jsonb NOT NULL,
    embedding vector NOT NULL
);

CREATE INDEX roch_document_vectors_document_idx
    ON roch_document_vectors ((metadata ->> 'doc_md5'));
