-- ============================================================================
-- ISO 20022 Payment Clearing & Settlement Engine - Initial Ledger Schema
-- Target RDBMS: PostgreSQL 16+
-- Guarantees:
--   1. Exact NUMERIC(19, 4) decimal precision (zero floating-point drift)
--   2. Optimistic locking via explicit version counters
--   3. Strict idempotency via unique UETR and (message_id, end_to_end_id) keys
--   4. Database-enforced append-only audit trail on ledger_entries
--   5. Transactional Outbox for atomic pacs.002 status report publication
-- ============================================================================

CREATE EXTENSION IF NOT EXISTS "pgcrypto";

-- ----------------------------------------------------------------------------
-- 1. PARTICIPANT ACCOUNTS (Current Balance Projection with Optimistic Locking)
-- ----------------------------------------------------------------------------
CREATE TABLE participant_accounts (
    account_id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    iban                VARCHAR(34) NOT NULL,
    bic                 VARCHAR(11) NOT NULL,
    currency            CHAR(3) NOT NULL,
    available_balance   NUMERIC(19, 4) NOT NULL DEFAULT 0.0000,
    reserved_balance    NUMERIC(19, 4) NOT NULL DEFAULT 0.0000,
    status              VARCHAR(16) NOT NULL,
    version             BIGINT NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT uq_participant_accounts_iban UNIQUE (iban),
    CONSTRAINT chk_participant_account_status CHECK (status IN ('ACTIVE', 'CLOSED', 'FROZEN')),
    CONSTRAINT chk_non_negative_available CHECK (available_balance >= 0),
    CONSTRAINT chk_non_negative_reserved  CHECK (reserved_balance >= 0)
);

CREATE INDEX idx_participant_accounts_bic_ccy ON participant_accounts (bic, currency);

COMMENT ON TABLE participant_accounts IS 'Participant bank settlement accounts with optimistic locking version control.';
COMMENT ON COLUMN participant_accounts.version IS 'Monotonically incremented optimistic lock counter preventing lost updates.';

-- ----------------------------------------------------------------------------
-- 2. PAYMENT INSTRUCTIONS (Idempotent Lifecycle State Store)
-- ----------------------------------------------------------------------------
CREATE TABLE payment_instructions (
    payment_id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    message_id          VARCHAR(35) NOT NULL,
    end_to_end_id       VARCHAR(35) NOT NULL,
    uetr                UUID NOT NULL,
    debtor_iban         VARCHAR(34) NOT NULL,
    creditor_iban       VARCHAR(34) NOT NULL,
    principal_amount    NUMERIC(19, 4) NOT NULL,
    fee_amount          NUMERIC(19, 4) NOT NULL DEFAULT 0.0000,
    currency            CHAR(3) NOT NULL,
    current_state       VARCHAR(24) NOT NULL,
    iso_reason_code     VARCHAR(4) NULL,
    raw_pacs008_xml     XML NOT NULL,
    version             BIGINT NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    -- Dual idempotency constraints against duplicate Kafka deliveries
    CONSTRAINT uq_payment_uetr UNIQUE (uetr),
    CONSTRAINT uq_payment_msg_e2e UNIQUE (message_id, end_to_end_id),

    -- Domain & State Machine integrity constraints
    CONSTRAINT chk_positive_principal CHECK (principal_amount > 0),
    CONSTRAINT chk_non_negative_fee CHECK (fee_amount >= 0),
    CONSTRAINT chk_payment_lifecycle_state CHECK (
        current_state IN (
            'INITIATED',
            'AML_CHECKED',
            'FUNDS_RESERVED',
            'CLEARED',
            'SETTLED',
            'REJECTED'
        )
    ),
    CONSTRAINT chk_iso_reason_code CHECK (
        iso_reason_code IS NULL OR iso_reason_code IN ('AC04', 'AM04', 'RR04', 'FF01')
    )
);

CREATE INDEX idx_payment_instructions_state_created ON payment_instructions (current_state, created_at);

COMMENT ON TABLE payment_instructions IS 'Idempotent state store for inbound ISO 20022 pacs.008 payment instructions.';
COMMENT ON COLUMN payment_instructions.uetr IS 'ISO 20022 Unique End-to-End Transaction Reference (UUIDv4) used for global deduplication.';

-- ----------------------------------------------------------------------------
-- 3. APPEND-ONLY DOUBLE-ENTRY LEDGER (Immutable Regulatory Audit Trail)
-- ----------------------------------------------------------------------------
CREATE TABLE ledger_entries (
    entry_id             BIGSERIAL PRIMARY KEY,
    transaction_group_id UUID NOT NULL,
    payment_id           UUID NOT NULL REFERENCES payment_instructions(payment_id),
    account_id           UUID NOT NULL REFERENCES participant_accounts(account_id),
    entry_type           VARCHAR(10) NOT NULL,
    amount               NUMERIC(19, 4) NOT NULL,
    currency             CHAR(3) NOT NULL,
    balance_after        NUMERIC(19, 4) NOT NULL,
    recorded_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_ledger_entry_type CHECK (entry_type IN ('DEBIT', 'CREDIT', 'RESERVE', 'RELEASE')),
    CONSTRAINT chk_positive_ledger_amount CHECK (amount > 0)
);

CREATE INDEX idx_ledger_entries_payment_id ON ledger_entries (payment_id);
CREATE INDEX idx_ledger_entries_account_recorded ON ledger_entries (account_id, recorded_at DESC);

COMMENT ON TABLE ledger_entries IS 'Immutable append-only double-entry financial ledger; UPDATE and DELETE are blocked by trigger.';

-- ----------------------------------------------------------------------------
-- 4. IMMUTABILITY TRIGGER (Blocks UPDATE and DELETE on ledger_entries)
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION enforce_append_only_ledger()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'CRITICAL AUDIT VIOLATION: ledger_entries is strictly append-only. % operations are prohibited.', TG_OP;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_immutable_ledger
BEFORE UPDATE OR DELETE ON ledger_entries
FOR EACH ROW
EXECUTE FUNCTION enforce_append_only_ledger();

-- ----------------------------------------------------------------------------
-- 5. TRANSACTIONAL OUTBOX (Atomic pacs.002 Status Report Event Queue)
-- ----------------------------------------------------------------------------
CREATE TABLE outbox_events (
    event_id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    aggregate_id        UUID NOT NULL,
    topic               VARCHAR(128) NOT NULL,
    partition_key       VARCHAR(64) NOT NULL,
    headers_json        JSONB NOT NULL,
    payload_xml         TEXT NOT NULL,
    published           BOOLEAN NOT NULL DEFAULT FALSE,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Partial index optimizing FOR UPDATE SKIP LOCKED polling for unpublished events
CREATE INDEX idx_outbox_events_unpublished ON outbox_events (created_at ASC) WHERE published = FALSE;

COMMENT ON TABLE outbox_events IS 'Transactional Outbox table guaranteeing atomic commit of DB state and outbound pacs.002 Kafka events.';
