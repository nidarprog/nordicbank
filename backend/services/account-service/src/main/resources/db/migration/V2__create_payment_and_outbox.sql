-- A balance can never go below zero, whatever the code does.
ALTER TABLE account ADD CONSTRAINT account_balance_not_negative CHECK (balance_minor >= 0);

CREATE TABLE payment (
    id               UUID PRIMARY KEY,
    owner_id         UUID         NOT NULL,
    idempotency_key  VARCHAR(64)  NOT NULL,
    request_hash     CHAR(64)     NOT NULL,
    from_account_id  UUID         NOT NULL REFERENCES account (id),
    to_account_id    UUID         NOT NULL REFERENCES account (id),
    amount_minor     BIGINT       NOT NULL CHECK (amount_minor > 0),
    currency         CHAR(3)      NOT NULL,
    message          VARCHAR(140),
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT payment_idempotency_key_unique UNIQUE (owner_id, idempotency_key),
    CONSTRAINT payment_not_to_same_account CHECK (from_account_id <> to_account_id)
);

CREATE INDEX payment_from_account_idx ON payment (from_account_id);
CREATE INDEX payment_to_account_idx ON payment (to_account_id);

COMMENT ON COLUMN payment.owner_id IS 'Keycloak subject (sub) of the customer that made the payment';
COMMENT ON COLUMN payment.request_hash IS 'SHA-256 of the request, so a reused Idempotency-Key with a different body is refused';

-- Events are written here in the same transaction as the change they describe,
-- and a background job sends them to Kafka.
CREATE TABLE outbox (
    id            BIGSERIAL PRIMARY KEY,
    event_id      UUID         NOT NULL UNIQUE,
    topic         VARCHAR(200) NOT NULL,
    event_key     VARCHAR(200) NOT NULL,
    event_type    VARCHAR(100) NOT NULL,
    payload       JSONB        NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at  TIMESTAMPTZ
);

CREATE INDEX outbox_unpublished_idx ON outbox (id) WHERE published_at IS NULL;
