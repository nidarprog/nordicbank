#!/bin/sh
# Starts the service with its keystore's password, which certs-init leaves in a file next to the keystore.
set -eu
if [ -n "${TLS_STORE_PASSWORD_FILE:-}" ]; then
    TLS_STORE_PASSWORD=$(cat "$TLS_STORE_PASSWORD_FILE")
    export TLS_STORE_PASSWORD
fi
exec /app/bin/service "$@"
