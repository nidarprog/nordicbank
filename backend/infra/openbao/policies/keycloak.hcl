path "secret/data/keycloak/*" {
  capabilities = ["read"]
}
# Grafana's and the BankID client's secrets, and the test users, go into the realm when it is imported.
path "secret/data/grafana/oauth" {
  capabilities = ["read"]
}
path "secret/data/bankid" {
  capabilities = ["read"]
}
path "secret/data/test-users" {
  capabilities = ["read"]
}
