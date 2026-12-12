-- Double-entry ledger. Every journal entry has at least two postings that sum to zero, so money is
-- only ever moved, never created or lost. A positive amount is money into the account.

CREATE TABLE ledger_account (
    id        UUID PRIMARY KEY,
    kind      VARCHAR(20)  NOT NULL CHECK (kind IN ('CUSTOMER', 'INTERNAL')),
    name      VARCHAR(100) NOT NULL,
    iban      VARCHAR(34) UNIQUE,
    owner_id  UUID,
    currency  CHAR(3)      NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT customer_account_has_iban_and_owner
        CHECK ((kind = 'CUSTOMER') = (iban IS NOT NULL AND owner_id IS NOT NULL))
);

CREATE INDEX ledger_account_owner_idx ON ledger_account (owner_id);

COMMENT ON COLUMN ledger_account.id IS 'Same id as the account in account-service; internal accounts have their own';

CREATE TABLE journal_entry (
    id           UUID PRIMARY KEY,
    event_id     UUID         NOT NULL UNIQUE,
    description  VARCHAR(200) NOT NULL,
    occurred_at  TIMESTAMPTZ  NOT NULL,
    recorded_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);

COMMENT ON COLUMN journal_entry.event_id IS 'Id of the event that caused the entry. Unique, so a redelivered event is booked once';

CREATE TABLE posting (
    id            BIGSERIAL PRIMARY KEY,
    entry_id      UUID    NOT NULL REFERENCES journal_entry (id),
    account_id    UUID    NOT NULL REFERENCES ledger_account (id),
    amount_minor  BIGINT  NOT NULL CHECK (amount_minor <> 0),
    currency      CHAR(3) NOT NULL
);

CREATE INDEX posting_entry_idx ON posting (entry_id);
CREATE INDEX posting_account_idx ON posting (account_id);

-- Checked at commit, when all postings of the entry are in.
CREATE FUNCTION check_entry_balanced() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF (SELECT count(*) FROM posting WHERE entry_id = NEW.entry_id) < 2 THEN
        RAISE EXCEPTION 'journal entry % has fewer than two postings', NEW.entry_id;
    END IF;
    IF EXISTS (
        SELECT 1 FROM posting WHERE entry_id = NEW.entry_id GROUP BY currency HAVING sum(amount_minor) <> 0
    ) THEN
        RAISE EXCEPTION 'journal entry % does not balance', NEW.entry_id;
    END IF;
    IF EXISTS (
        SELECT 1 FROM posting p JOIN ledger_account a ON a.id = p.account_id
        WHERE p.entry_id = NEW.entry_id AND p.currency <> a.currency
    ) THEN
        RAISE EXCEPTION 'journal entry % posts in the wrong currency', NEW.entry_id;
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER posting_entry_balanced
    AFTER INSERT ON posting
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_entry_balanced();

-- Append-only. A mistake is corrected with a new entry that reverses it, never by changing history.
CREATE FUNCTION reject_change() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME;
END;
$$;

CREATE TRIGGER journal_entry_append_only
    BEFORE UPDATE OR DELETE ON journal_entry
    FOR EACH ROW EXECUTE FUNCTION reject_change();

CREATE TRIGGER posting_append_only
    BEFORE UPDATE OR DELETE ON posting
    FOR EACH ROW EXECUTE FUNCTION reject_change();

CREATE TRIGGER journal_entry_no_truncate
    BEFORE TRUNCATE ON journal_entry
    FOR EACH STATEMENT EXECUTE FUNCTION reject_change();

CREATE TRIGGER posting_no_truncate
    BEFORE TRUNCATE ON posting
    FOR EACH STATEMENT EXECUTE FUNCTION reject_change();

-- Where money comes from when an account is opened with a balance.
INSERT INTO ledger_account (id, kind, name, currency)
VALUES ('00000000-0000-0000-0000-0000000000a1', 'INTERNAL', 'Opening balances', 'NOK');
