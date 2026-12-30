-- One build takes a registered documentation site from collection to synthetic query memory. Paid steps start only after
-- an administrator approved the exact plan stored here.

CREATE TABLE domain_build (
    build_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    domain_id UUID NOT NULL REFERENCES tech_doc_domain (domain_id) ON DELETE CASCADE,
    request_key VARCHAR(120) NOT NULL,
    status VARCHAR(30) NOT NULL DEFAULT 'registered',
    -- The step a retry continues with.
    failed_step VARCHAR(30),
    error_code VARCHAR(80),
    error_message TEXT,
    generation_batch_id UUID REFERENCES synthetic_query_generation_batch (batch_id) ON DELETE SET NULL,
    gating_batch_id UUID REFERENCES quality_gating_batch (gating_batch_id) ON DELETE SET NULL,
    created_by VARCHAR(120) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    finished_at TIMESTAMPTZ,
    CONSTRAINT domain_build_request_key UNIQUE (domain_id, request_key),
    CONSTRAINT domain_build_status_check CHECK (status IN (
        'registered', 'collecting', 'waiting_approval', 'generating', 'gating', 'building_memory',
        'ready', 'failed', 'cancelled', 'expired'
    ))
);

CREATE UNIQUE INDEX uq_domain_build_active ON domain_build (domain_id)
    WHERE status NOT IN ('ready', 'failed', 'cancelled', 'expired');
CREATE INDEX idx_domain_build_domain ON domain_build (domain_id, created_at DESC);

CREATE TABLE domain_build_step (
    build_id UUID NOT NULL REFERENCES domain_build (build_id) ON DELETE CASCADE,
    step_name VARCHAR(30) NOT NULL,
    status VARCHAR(20) NOT NULL,
    pipeline_run_id UUID REFERENCES corpus_runs (run_id) ON DELETE SET NULL,
    llm_job_id UUID REFERENCES llm_job (job_id) ON DELETE SET NULL,
    result_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    error_message TEXT,
    started_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    finished_at TIMESTAMPTZ,
    PRIMARY KEY (build_id, step_name),
    CONSTRAINT domain_build_step_name_check CHECK (step_name IN ('collecting', 'generating', 'gating', 'building_memory')),
    CONSTRAINT domain_build_step_status_check CHECK (status IN ('running', 'completed', 'skipped', 'failed', 'cancelled'))
);

CREATE TABLE domain_build_approval (
    approval_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    build_id UUID NOT NULL REFERENCES domain_build (build_id) ON DELETE CASCADE,
    status VARCHAR(20) NOT NULL DEFAULT 'pending',
    plan_json JSONB NOT NULL,
    plan_hash CHAR(64) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    decided_by VARCHAR(120),
    decided_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT domain_build_approval_status_check CHECK (status IN (
        'pending', 'approved', 'replaced', 'expired', 'cancelled'
    ))
);

CREATE UNIQUE INDEX uq_domain_build_approval_pending ON domain_build_approval (build_id) WHERE status = 'pending';
CREATE INDEX idx_domain_build_approval_build ON domain_build_approval (build_id, created_at DESC);
