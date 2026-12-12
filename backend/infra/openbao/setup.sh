#!/bin/sh
# Sets OpenBao up, and unseals it on every start. Runs in the OpenBao image, in one of three ways:
#   setup.sh setup     before Postgres: initialise the first time, unseal, make the secrets that are missing,
#                      and set up the cert login and the policies. Postgres and Keycloak get their passwords here.
#   setup.sh database  once Postgres is up: let OpenBao make the services' database users.
#   setup.sh token     a token for a person, for the UI or the CLI, valid for eight hours.
#
# There is one unseal key, on a volume only this container sees. That stands in for the cloud KMS that would
# unseal OpenBao by itself in production. No root token is kept: the first one only lets this container log in
# with its own client certificate from then on, and is revoked at once.
set -eu

export BAO_ADDR=https://openbao:8200
export BAO_CACERT=/certs/ca.crt
export BAO_CLIENT_CERT=/certs/client.crt
export BAO_CLIENT_KEY=/certs/client.key
KEY_FILE=/unseal/key
# The services' database users last this long. OpenBao drops them after, and the services get new ones before.
DB_CREDENTIAL_TTL=${DB_CREDENTIAL_TTL:-1h}

# Letters and digits only, so they need no quoting anywhere they end up.
random() {
    tr -dc 'A-Za-z0-9' < /dev/urandom | head -c 32
}

# The value of "key" in the JSON bao prints, one key per line.
json_field() {
    sed -n "s/^ *\"$1\": *\"\([^\"]*\)\".*/\1/p" | head -n 1
}

wait_for_openbao() {
    for _ in $(seq 1 60); do
        # 0 is unsealed, 2 is sealed. Both mean it answers.
        status=0
        bao status > /dev/null 2>&1 || status=$?
        if [ "$status" -ne 1 ]; then
            return 0
        fi
        sleep 1
    done
    echo "OpenBao didn't answer" >&2
    exit 1
}

initialise_and_unseal() {
    if bao status -format=json 2>/dev/null | grep -q '"initialized": false'; then
        echo "initialising OpenBao"
        init=$(bao operator init -key-shares=1 -key-threshold=1 -format=json)
        echo "$init" | sed -n '/"unseal_keys_b64"/{n;s/[ ",]//g;p;}' > "$KEY_FILE"
        chmod 400 "$KEY_FILE"
        # The first root token only sets up the cert login below, and is revoked right after.
        first_root=$(echo "$init" | json_field root_token)
    fi
    if bao status -format=json | grep -q '"sealed": true'; then
        bao operator unseal "$(cat "$KEY_FILE")" > /dev/null
        echo "unsealed OpenBao"
    fi
    # Raft picks this node as leader a moment after the unseal. Until then it can't take writes.
    tries=0
    until bao status -format=json | grep -q '"is_self": true'; do
        tries=$((tries + 1))
        if [ "$tries" -gt 60 ]; then
            echo "OpenBao didn't become active" >&2
            exit 1
        fi
        sleep 1
    done
    if [ -n "${first_root:-}" ]; then
        export BAO_TOKEN="$first_root"
        bao policy write admin /policies/admin.hcl > /dev/null
        bao auth enable cert > /dev/null
        bao write auth/cert/certs/openbao-init certificate=@/certs/ca.crt allowed_common_names=openbao-init \
            token_policies=admin token_ttl=15m token_max_ttl=15m > /dev/null
        bao token revoke -self > /dev/null
        unset BAO_TOKEN
    fi
}

# secret <path> <field>...: makes the secret with a random value per field, unless it is there already. Fields
# added to the list later are added to the secret, the ones it has keep their values.
secret() {
    path=$1
    shift
    if bao kv get -mount=secret "$path" > /dev/null 2>&1; then
        for field in "$@"; do
            if ! bao kv get -mount=secret -field="$field" "$path" > /dev/null 2>&1; then
                bao kv patch -mount=secret "$path" "$field=$(random)" > /dev/null
                echo "added $field to secret/$path"
            fi
        done
        return 0
    fi
    pairs=""
    for field in "$@"; do
        pairs="$pairs $field=$(random)"
    done
    # shellcheck disable=SC2086 # one argument per field
    bao kv put -mount=secret "$path" $pairs > /dev/null
    echo "made secret/$path"
}

setup() {
    bao secrets list | grep -q '^secret/' || bao secrets enable -path=secret kv-v2 > /dev/null
    # A new kv-v2 mount takes a moment before it takes writes.
    while bao kv list -mount=secret 2>&1 | grep -q Upgrading; do
        sleep 1
    done

    secret postgres superuser
    secret keycloak/db password
    secret keycloak/admin password
    secret grafana/admin password
    secret grafana/oauth secret
    secret bankid client-secret
    secret test-users kari ola drift-admin bankid stotte tilsyn stotte-otp tilsyn-otp
    # Postgres makes OpenBao's own database user with this. It goes once OpenBao has changed it.
    if ! bao read database/config/postgres > /dev/null 2>&1; then
        secret openbao/bootstrap password
    fi

    for file in /policies/*.hcl; do
        bao policy write "$(basename "$file" .hcl)" "$file" > /dev/null
    done

    # Personal data in account-service's database is encrypted with this key. It never leaves OpenBao. Derived,
    # so each customer's data gets its own key, and convergent, so the same value gives the same ciphertext and a
    # unique column still works. Can't be exported or deleted by mistake.
    bao secrets list | grep -q '^transit/' || bao secrets enable transit > /dev/null
    if ! bao read transit/keys/account-pii > /dev/null 2>&1; then
        bao write transit/keys/account-pii type=aes256-gcm96 derived=true convergent_encryption=true \
            exportable=false allow_plaintext_backup=false > /dev/null
        echo "made transit key account-pii"
    fi
    bao write transit/keys/account-pii/config deletion_allowed=false auto_rotate_period=0 > /dev/null

    # Every container that reads secrets logs in with its own client certificate. The name in the certificate
    # has to be the role's, and the role only gets the policy of the same name.
    bao auth list | grep -q '^cert/' || bao auth enable cert > /dev/null
    for name in account-service ledger-service postgres keycloak grafana e2e playwright; do
        bao write "auth/cert/certs/$name" certificate=@/certs/ca.crt allowed_common_names="$name" \
            token_policies="$name" token_ttl=1h token_max_ttl=2h > /dev/null
    done
    echo "OpenBao is set up"
}

database() {
    bao secrets list | grep -q '^database/' || bao secrets enable database > /dev/null
    if ! bao read database/config/postgres > /dev/null 2>&1; then
        bao write database/config/postgres \
            plugin_name=postgresql-database-plugin \
            connection_url='postgresql://{{username}}:{{password}}@postgres:5432/postgres?sslmode=verify-full&sslrootcert=/certs/ca.crt' \
            username=openbao \
            password="$(bao kv get -mount=secret -field=password openbao/bootstrap)" \
            password_authentication=scram-sha-256 \
            allowed_roles='account-service,ledger-service,e2e' > /dev/null
        # Only OpenBao knows its password after this.
        bao write -force database/rotate-root/postgres > /dev/null
        bao kv metadata delete -mount=secret openbao/bootstrap > /dev/null
        echo "OpenBao manages the database users"
    fi

    # The services log in as a user of their own that is a member of the role owning their database, and switch
    # to that role, so the tables don't belong to a user that goes away. When the user goes, so do its
    # connections.
    for service in account-service ledger-service; do
        owner=$(echo "$service" | tr - _)
        bao write "database/roles/$service" db_name=postgres default_ttl="$DB_CREDENTIAL_TTL" max_ttl=24h \
            creation_statements="CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' IN ROLE $owner;" \
            revocation_statements="SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = '{{name}}'; DROP ROLE IF EXISTS \"{{name}}\";" \
            > /dev/null
    done
    # e2e may see who is connected, nothing else, for a few minutes.
    bao write database/roles/e2e db_name=postgres default_ttl=5m max_ttl=10m \
        creation_statements="CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' IN ROLE pg_read_all_stats;" \
        revocation_statements="SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = '{{name}}'; DROP ROLE IF EXISTS \"{{name}}\";" \
        > /dev/null
    echo "database roles written"
}

token() {
    # Orphan, so it outlives the root token this run revokes.
    bao token create -orphan -policy=admin -ttl=8h -field=token
}

# The other containers get bao and the script that logs them in from a volume, so their images stay as they are.
if [ -d /tools ]; then
    cmp -s /usr/bin/bao /tools/bao || cp /usr/bin/bao /tools/bao
    cp /with-secrets.sh /tools/with-secrets.sh
    chmod 555 /tools/bao /tools/with-secrets.sh
fi

wait_for_openbao
initialise_and_unseal
BAO_TOKEN=$(bao login -method=cert -no-store -token-only name=openbao-init)
export BAO_TOKEN
case "${1:-setup}" in
    setup) setup ;;
    database) database ;;
    token) token ;;
    *) echo "usage: setup.sh setup|database|token" >&2; exit 2 ;;
esac
bao token revoke -self > /dev/null
