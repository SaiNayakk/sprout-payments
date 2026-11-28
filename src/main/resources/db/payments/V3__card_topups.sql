-- Card top-ups via cardrail (Railpay): checkout sessions, signed webhooks, refunds and chargeback disputes.

CREATE TABLE card_topups (
    id                 uuid PRIMARY KEY,
    user_id            uuid NOT NULL,
    idempotency_key    text NOT NULL,
    amount_paise       bigint NOT NULL CHECK (amount_paise > 0),
    usd_cents          bigint CHECK (usd_cents > 0),
    conversion_rate    text,
    status             text NOT NULL CHECK (status IN ('PENDING', 'COMPLETED', 'DECLINED', 'REVERSED', 'FAILED', 'REFUNDED', 'DISPUTED')),
    checkout_url       text,
    railpay_session_id text UNIQUE,
    railpay_payment_id text UNIQUE,
    refunded_paise     bigint NOT NULL DEFAULT 0 CHECK (refunded_paise >= 0),
    dispute_status     text CHECK (dispute_status IN ('OPEN', 'WON', 'LOST')),
    failure_reason     text,
    created_at         timestamptz NOT NULL,
    updated_at         timestamptz NOT NULL,
    UNIQUE (user_id, idempotency_key)
);
CREATE INDEX card_topups_by_user ON card_topups (user_id, created_at DESC);

CREATE TABLE railpay_events (
    event_id    text PRIMARY KEY,
    event_type  text NOT NULL,
    received_at timestamptz NOT NULL
);

CREATE TABLE card_refunds (
    railpay_refund_id text PRIMARY KEY,
    topup_id          uuid NOT NULL REFERENCES card_topups (id),
    amount_paise      bigint NOT NULL CHECK (amount_paise > 0),
    applied_at        timestamptz NOT NULL
);

CREATE TABLE card_disputes (
    railpay_dispute_id text PRIMARY KEY,
    topup_id           uuid NOT NULL REFERENCES card_topups (id),
    amount_paise       bigint NOT NULL CHECK (amount_paise > 0),
    held_cash_paise    bigint NOT NULL DEFAULT 0 CHECK (held_cash_paise >= 0),
    status             text NOT NULL CHECK (status IN ('OPEN', 'WON', 'LOST')),
    created_at         timestamptz NOT NULL,
    updated_at         timestamptz NOT NULL
);
