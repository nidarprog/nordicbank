-- Who did what, and what came of it. Each row has the hash of the row before it, so changing or removing a row
-- breaks the chain from there on. A copy of every row also goes to Kafka through the outbox.
CREATE TABLE audit_event (
    id           BIGINT       PRIMARY KEY,
    occurred_at  TIMESTAMPTZ  NOT NULL,
    actor_id     UUID         NOT NULL,
    client_id    VARCHAR(100) NOT NULL,
    action       VARCHAR(50)  NOT NULL,
    outcome      VARCHAR(50)  NOT NULL,
    details      JSONB        NOT NULL,
    request_id   VARCHAR(64),
    prev_hash    CHAR(64)     NOT NULL,
    hash         CHAR(64)     NOT NULL UNIQUE
);

CREATE SEQUENCE audit_event_id_seq OWNED BY audit_event.id;

CREATE INDEX audit_event_actor_idx ON audit_event (actor_id, id DESC);

COMMENT ON COLUMN audit_event.actor_id IS 'Keycloak subject (sub) of whoever made the request';
COMMENT ON COLUMN audit_event.client_id IS 'The client the request came through (azp), like customer-portal or a fintech';
COMMENT ON COLUMN audit_event.hash IS 'SHA-256 of the row''s fields and prev_hash, see AuditChain';

CREATE FUNCTION reject_audit_change() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    RAISE EXCEPTION 'audit_event is append-only';
END;
$$;

CREATE TRIGGER audit_event_append_only
    BEFORE UPDATE OR DELETE ON audit_event
    FOR EACH ROW EXECUTE FUNCTION reject_audit_change();

CREATE TRIGGER audit_event_no_truncate
    BEFORE TRUNCATE ON audit_event
    FOR EACH STATEMENT EXECUTE FUNCTION reject_audit_change();
