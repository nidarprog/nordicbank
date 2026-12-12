-- The customer's own limit for payments without a new login. No row means the bank's limit applies.
CREATE TABLE payment_limit (
    owner_id     UUID         PRIMARY KEY,
    limit_minor  BIGINT       NOT NULL CHECK (limit_minor >= 0),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);

COMMENT ON COLUMN payment_limit.owner_id IS 'Keycloak subject (sub) of the customer';
