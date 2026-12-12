-- Account numbers the customer has saved to pay again, with a name they chose. Only for picking in the portal:
-- a payment to a saved payee is checked like any other.
CREATE TABLE payee (
    id          UUID         PRIMARY KEY,
    owner_id    UUID         NOT NULL,
    name        VARCHAR(70)  NOT NULL CHECK (length(btrim(name)) > 0),
    iban        VARCHAR(34)  NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (owner_id, iban)
);

COMMENT ON COLUMN payee.owner_id IS 'Keycloak subject (sub) of the customer';
