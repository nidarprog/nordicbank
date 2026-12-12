-- Test data. Same account ids, owners and balances as account-service's demo accounts, booked as one
-- opening entry against the internal "Opening balances" account.
INSERT INTO ledger_account (id, kind, name, iban, owner_id, currency) VALUES
    ('7b0f4c1e-1c2a-4d7e-9a51-0c6f1a2b3c01', 'CUSTOMER', 'Customer account', 'NO0300000000011', '3f9a7c2e-5b1d-4e8a-9c6f-2d4b8e1a7c01', 'NOK'),
    ('7b0f4c1e-1c2a-4d7e-9a51-0c6f1a2b3c02', 'CUSTOMER', 'Customer account', 'NO0300000000022', '3f9a7c2e-5b1d-4e8a-9c6f-2d4b8e1a7c01', 'NOK'),
    ('7b0f4c1e-1c2a-4d7e-9a51-0c6f1a2b3c03', 'CUSTOMER', 'Customer account', 'NO0300000000033', '3f9a7c2e-5b1d-4e8a-9c6f-2d4b8e1a7c02', 'NOK');

INSERT INTO journal_entry (id, event_id, description, occurred_at) VALUES
    ('a0000000-0000-0000-0000-000000000001', 'a0000000-0000-0000-0000-000000000001', 'Opening balances', '2026-01-01T00:00:00Z');

INSERT INTO posting (entry_id, account_id, amount_minor, currency) VALUES
    ('a0000000-0000-0000-0000-000000000001', '7b0f4c1e-1c2a-4d7e-9a51-0c6f1a2b3c01', 2450075, 'NOK'),
    ('a0000000-0000-0000-0000-000000000001', '7b0f4c1e-1c2a-4d7e-9a51-0c6f1a2b3c02', 15000000, 'NOK'),
    ('a0000000-0000-0000-0000-000000000001', '7b0f4c1e-1c2a-4d7e-9a51-0c6f1a2b3c03', 812050, 'NOK'),
    ('a0000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-0000000000a1', -18262125, 'NOK');
