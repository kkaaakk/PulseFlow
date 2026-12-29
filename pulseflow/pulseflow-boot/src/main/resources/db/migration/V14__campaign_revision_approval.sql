-- Existing drafts become distinct roots; no historic campaign is implicitly approved.
-- Both new unique keys start with provably distinct values (primary keys / NULL).
ALTER TABLE campaign_ai_draft
    ADD COLUMN root_id BIGINT NULL,
    ADD COLUMN revision INT NOT NULL DEFAULT 1,
    ADD COLUMN preview_at DATETIME NULL;

UPDATE campaign_ai_draft SET root_id = id;

ALTER TABLE campaign_ai_draft
    ADD UNIQUE KEY uk_draft_revision (root_id, revision);

ALTER TABLE campaign
    MODIFY COLUMN status ENUM('DRAFT','ACTIVE','PAUSED','CLOSED','CANCELLED') DEFAULT 'DRAFT',
    ADD COLUMN source_draft_id BIGINT NULL,
    ADD COLUMN business_version INT NULL,
    ADD COLUMN approval_status ENUM('PENDING','APPROVED','REJECTED') NULL,
    ADD COLUMN approved_version INT NULL,
    ADD COLUMN reviewed_by BIGINT NULL,
    ADD COLUMN reviewed_at DATETIME NULL,
    ADD COLUMN review_reason VARCHAR(256) NULL,
    ADD UNIQUE KEY uk_campaign_source_draft (source_draft_id);
