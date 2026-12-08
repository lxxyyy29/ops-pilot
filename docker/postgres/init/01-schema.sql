-- ============================================================
-- OpsPilot PostgreSQL 16 + pgvector 知识库初始化脚本
-- ============================================================

CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS ops_knowledge_doc (
    id           BIGSERIAL PRIMARY KEY,
    doc_title    VARCHAR(255) NOT NULL,
    fault_domain VARCHAR(16)  NOT NULL DEFAULT 'UNKNOWN',
    source_hash  VARCHAR(64)  NOT NULL UNIQUE,
    status       VARCHAR(16)  NOT NULL DEFAULT 'PARSING',
    chunk_count  INT          NOT NULL DEFAULT 0,
    error_msg    TEXT         NULL,
    create_time  TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    update_time  TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS ops_knowledge_chunk (
    id                BIGSERIAL PRIMARY KEY,
    doc_id            BIGINT      NOT NULL REFERENCES ops_knowledge_doc(id) ON DELETE CASCADE,
    fault_domain      VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN',
    heading_path      VARCHAR(255) NULL,
    chunk_index       INT         NOT NULL,
    content           TEXT        NOT NULL,
    content_segmented TEXT        NOT NULL,
    tsv               TSVECTOR    GENERATED ALWAYS AS (to_tsvector('simple', content_segmented)) STORED,
    embedding         VECTOR(1024) NULL,
    create_time       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_chunk_doc_id ON ops_knowledge_chunk (doc_id);
CREATE INDEX IF NOT EXISTS idx_chunk_domain ON ops_knowledge_chunk (fault_domain);
CREATE INDEX IF NOT EXISTS idx_chunk_tsv_gin ON ops_knowledge_chunk USING GIN (tsv);
CREATE INDEX IF NOT EXISTS idx_chunk_embedding_hnsw ON ops_knowledge_chunk USING hnsw (embedding vector_cosine_ops);
