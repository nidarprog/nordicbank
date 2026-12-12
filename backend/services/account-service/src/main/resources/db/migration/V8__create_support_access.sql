-- Customer support asks to see one customer's accounts, and the customer says yes or no in the bank's own app.
-- A yes lasts a short while. Every step is also in audit_event; this table is what the rules are checked against.
CREATE TABLE support_access (
    id            UUID         PRIMARY KEY,
    customer_id   UUID         NOT NULL,
    staff_id      UUID         NOT NULL,
    staff_name    VARCHAR(100) NOT NULL,
    reason        VARCHAR(200) NOT NULL CHECK (length(btrim(reason)) >= 10),
    case_ref      VARCHAR(40)  NOT NULL CHECK (case_ref ~ '^[A-Za-z0-9-]{3,40}$'),
    status        VARCHAR(20)  NOT NULL CHECK (status IN ('requested', 'granted', 'denied', 'ended')),
    requested_at  TIMESTAMPTZ  NOT NULL,
    answer_by     TIMESTAMPTZ  NOT NULL,
    decided_at    TIMESTAMPTZ,
    expires_at    TIMESTAMPTZ,
    ended_at      TIMESTAMPTZ,
    CHECK (customer_id <> staff_id),
    CHECK (status <> 'granted' OR expires_at IS NOT NULL)
);

CREATE INDEX support_access_customer_idx ON support_access (customer_id, requested_at DESC);
CREATE INDEX support_access_staff_idx ON support_access (staff_id, requested_at DESC);

COMMENT ON COLUMN support_access.customer_id IS 'Keycloak subject (sub) of the customer whose accounts it is about';
COMMENT ON COLUMN support_access.staff_id IS 'Keycloak subject (sub) of the person in customer support';
COMMENT ON COLUMN support_access.answer_by IS 'A request nobody answered by then is gone';
COMMENT ON COLUMN support_access.expires_at IS 'Set when the customer says yes. After it, support sees nothing again';

-- The customer's activity shows what support did with their accounts. Those entries have the customer in details.
CREATE INDEX audit_event_customer_idx ON audit_event ((details ->> 'customer'), id DESC);
