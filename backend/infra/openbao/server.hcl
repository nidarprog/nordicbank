# OpenBao, the stack's secrets manager. Integrated storage (Raft) on a volume, HTTPS with a certificate from
# the local CA, and the web UI on https://localhost:8200/ui.
ui = true

# mlock needs IPC_LOCK, and swap isn't a concern in a container with no swap.
disable_mlock = true

storage "raft" {
  path    = "/openbao/file"
  node_id = "openbao-1"
}

listener "tcp" {
  address         = "0.0.0.0:8200"
  cluster_address = "0.0.0.0:8201"
  tls_cert_file   = "/certs/openbao.crt"
  tls_key_file    = "/certs/openbao.key"
  tls_min_version = "tls12"
  # Clients may show a certificate from the local CA. The cert auth method logs them in by it.
  tls_client_ca_file = "/certs/ca.crt"
}

api_addr     = "https://openbao:8200"
cluster_addr = "https://openbao:8201"

# Every request and answer goes to the container's output, with the secrets in them hashed.
audit "file" "stdout" {
  options {
    file_path = "stdout"
  }
}
