# A database user of its own, made by OpenBao for an hour at a time.
path "database/creds/account-service" {
  capabilities = ["read"]
}

# Encrypts and decrypts customers' personal data with a key only OpenBao has. Can't read or change the key.
path "transit/encrypt/account-pii" {
  capabilities = ["update"]
}
path "transit/decrypt/account-pii" {
  capabilities = ["update"]
}
