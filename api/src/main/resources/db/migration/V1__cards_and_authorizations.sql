CREATE TABLE cards (
    id                 UUID PRIMARY KEY,
    holder             TEXT        NOT NULL,
    credit_limit_cents BIGINT      NOT NULL CHECK (credit_limit_cents > 0),
    available_cents    BIGINT      NOT NULL CHECK (available_cents >= 0),
    status             TEXT        NOT NULL CHECK (status IN ('ACTIVE', 'FROZEN')),
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (available_cents <= credit_limit_cents)
);

CREATE TABLE authorizations (
    id              UUID PRIMARY KEY,
    card_id         UUID        NOT NULL REFERENCES cards (id),
    idempotency_key TEXT        NOT NULL UNIQUE,
    amount_cents    BIGINT      NOT NULL CHECK (amount_cents > 0),
    merchant        TEXT        NOT NULL,
    mcc             TEXT        NOT NULL,
    status          TEXT        NOT NULL CHECK (status IN ('APPROVED', 'DECLINED')),
    decline_reason  TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    reversed_at     TIMESTAMPTZ,
    CHECK ((status = 'DECLINED') = (decline_reason IS NOT NULL)),
    CHECK (reversed_at IS NULL OR status = 'APPROVED')
);

CREATE INDEX authorizations_card_time ON authorizations (card_id, created_at DESC);
