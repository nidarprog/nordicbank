-- One row per run of the reconciliation job, and one per account that didn't match.
CREATE TABLE reconciliation_run (
    id          BIGSERIAL    PRIMARY KEY,
    checked_at  TIMESTAMPTZ  NOT NULL,
    accounts    INTEGER      NOT NULL,
    mismatches  INTEGER      NOT NULL
);

CREATE TABLE reconciliation_mismatch (
    run_id                 BIGINT       NOT NULL REFERENCES reconciliation_run (id),
    account_id             UUID         NOT NULL,
    iban                   VARCHAR(34),
    account_service_minor  BIGINT,
    ledger_minor           BIGINT,
    PRIMARY KEY (run_id, account_id)
);

COMMENT ON COLUMN reconciliation_mismatch.account_service_minor IS 'Null when account-service has no such account';
COMMENT ON COLUMN reconciliation_mismatch.ledger_minor IS 'Null when the ledger has no such account';
