-- One row per paid LLM call, or per batch submission. The backend and the pipeline add up today's cost_usd before each
-- call to keep the daily limit. A row starts as 'reserved' with the highest possible cost and is corrected afterwards.

CREATE TABLE llm_usage (
    llm_usage_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    purpose VARCHAR(120) NOT NULL,
    provider VARCHAR(60) NOT NULL,
    model VARCHAR(160) NOT NULL,
    status VARCHAR(20) NOT NULL,
    call_count INTEGER NOT NULL DEFAULT 1,
    input_tokens BIGINT NOT NULL DEFAULT 0,
    output_tokens BIGINT NOT NULL DEFAULT 0,
    -- TRUE when the provider reported no usage and the tokens are our own upper estimate.
    estimated BOOLEAN NOT NULL DEFAULT TRUE,
    cost_usd NUMERIC(14, 8) NOT NULL DEFAULT 0,
    http_status INTEGER,
    block_reason VARCHAR(60),
    llm_job_id UUID REFERENCES llm_job (job_id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    settled_at TIMESTAMPTZ,
    CONSTRAINT llm_usage_status_check CHECK (status IN ('reserved', 'succeeded', 'failed', 'blocked'))
);

CREATE INDEX idx_llm_usage_created_at ON llm_usage (created_at);
CREATE INDEX idx_llm_usage_llm_job_id ON llm_usage (llm_job_id) WHERE llm_job_id IS NOT NULL;
