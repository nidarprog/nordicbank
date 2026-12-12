CREATE TABLE account (
    id            UUID PRIMARY KEY,
    owner_id      UUID        NOT NULL,
    iban          VARCHAR(34) NOT NULL UNIQUE,
    name          VARCHAR(100) NOT NULL,
    currency      CHAR(3)     NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    balance_minor BIGINT      NOT NULL DEFAULT 0,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX account_owner_idx ON account (owner_id);

COMMENT ON COLUMN account.owner_id IS 'Keycloak subject (sub) of the customer that owns the account';
COMMENT ON COLUMN account.balance_minor IS 'Cached balance in minor units; the ledger becomes the source of truth';
