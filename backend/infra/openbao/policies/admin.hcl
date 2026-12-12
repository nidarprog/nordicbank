# openbao-init, and people with a token from "docker compose run --rm openbao-init token": everything.
path "*" {
  capabilities = ["create", "read", "update", "patch", "delete", "list", "sudo"]
}
