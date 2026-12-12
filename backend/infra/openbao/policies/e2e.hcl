# The test users, Grafana's admin password for the check that it gets nobody in, and a short-lived database
# user that can see who is connected.
path "secret/data/test-users" {
  capabilities = ["read"]
}
path "secret/data/grafana/admin" {
  capabilities = ["read"]
}
path "database/creds/e2e" {
  capabilities = ["read"]
}
