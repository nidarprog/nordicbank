-- Account names and payees' names and account numbers are stored encrypted with OpenBao's transit engine
-- (vault:v1:...). Ciphertext is longer than the text, so the columns get room for it. The limits on what a customer
-- may type are checked in the service.
ALTER TABLE account ALTER COLUMN name TYPE TEXT;
ALTER TABLE payee ALTER COLUMN name TYPE TEXT;
ALTER TABLE payee ALTER COLUMN iban TYPE TEXT;

COMMENT ON COLUMN account.name IS 'Encrypted with the transit key account-pii, derived for owner_id';
COMMENT ON COLUMN payee.name IS 'Encrypted with the transit key account-pii, derived for owner_id';
COMMENT ON COLUMN payee.iban IS 'Encrypted the same way. The same number for the same owner gives the same ciphertext';
