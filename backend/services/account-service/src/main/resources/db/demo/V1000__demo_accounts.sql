-- Test data. owner_id matches the users in infra/keycloak/nordicbank-realm.json.
INSERT INTO account (id, owner_id, iban, name, currency, balance_minor) VALUES
    ('7b0f4c1e-1c2a-4d7e-9a51-0c6f1a2b3c01', '3f9a7c2e-5b1d-4e8a-9c6f-2d4b8e1a7c01', 'NO0300000000011', 'Brukskonto',  'NOK', 2450075),
    ('7b0f4c1e-1c2a-4d7e-9a51-0c6f1a2b3c02', '3f9a7c2e-5b1d-4e8a-9c6f-2d4b8e1a7c01', 'NO0300000000022', 'Sparekonto',  'NOK', 15000000),
    ('7b0f4c1e-1c2a-4d7e-9a51-0c6f1a2b3c03', '3f9a7c2e-5b1d-4e8a-9c6f-2d4b8e1a7c02', 'NO0300000000033', 'Brukskonto',  'NOK', 812050);
