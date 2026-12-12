# Postgres needs these when it makes an empty database: its own superuser, Keycloak's user, and the user
# OpenBao manages the database users with. OpenBao changes that last password as soon as it has logged in.
path "secret/data/postgres" {
  capabilities = ["read"]
}
path "secret/data/keycloak/db" {
  capabilities = ["read"]
}
path "secret/data/openbao/bootstrap" {
  capabilities = ["read"]
}
