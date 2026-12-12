#!/bin/sh
# Makes a local CA and every certificate the stack uses, once:
#   servers   Kafka, Redis, Postgres, Keycloak, Jaeger, Prometheus, Mailpit, OpenBao and the two web containers,
#             for TLS. Postgres and Keycloak also log in to OpenBao with theirs.
#   services  one per service and tool. It is the service's HTTPS certificate and also how it logs in to Kafka,
#             Redis and OpenBao (mTLS); the name in it is the user their ACLs and roles know. The Java services
#             also get it as server.p12 for Ktor, with a random password in store-password next to it, which
#             protects nothing the volume doesn't: Java just won't open a store with a key without one. The CA is
#             in truststore.p12 for their HTTP clients, with no password, since there is nothing secret in it.
# Every container only gets the volume with its own key, mounted at /out/<name> here. Most of them run as the
# same uid (999), so file permissions alone wouldn't keep one service from reading another's key.
# The CA's key is deleted when it has signed them all, so nothing else can be signed with it later.
# If a file is missing, for example after a new client was added, everything is made again with a new CA.
# The certificates last CERT_DAYS (30). When one has less than RENEW_DAYS (7) left, or RENEW_CERTS is set,
# everything is made again with a new CA on the next start. Nothing trusts the old CA after that, so that is
# also how a certificate is taken back: there is no revocation list, a new CA replaces them all.
# EXTRA_SERVER_NAMES adds names to the server certificates. The Testcontainers tests use it for the address
# they reach the containers on.
set -eu

# client <name> <uid that reads the key>
# Grafana is a client of Prometheus, and serves its UI with the same certificate.
# The Playwright container only uses the CA, to trust the portal and Keycloak like a browser on the host would.
CLIENTS="account-service:999 ledger-service:999 customer-portal:999 support-portal:999 dlt-replay:999 e2e:999 kafka-ui:100 grafana:472 playwright:1001 openbao-init:0"

CERT_DAYS=${CERT_DAYS:-30}
RENEW_DAYS=${RENEW_DAYS:-7}

# The certificates there are, by the file each one is in.
certificates() {
    echo /out/kafka/kafka.pem /out/redis/redis.crt /out/postgres/postgres.crt /out/keycloak/keycloak.crt \
        /out/jaeger/jaeger.crt /out/prometheus/prometheus.crt /out/mailpit/mailpit.crt /out/openbao/openbao.crt /out/web/web.crt \
        /out/support-web/support-web.crt
    for client in $CLIENTS; do
        echo "/out/${client%%:*}/client.crt"
    done
}

done_already() {
    for client in $CLIENTS; do
        [ -f "/out/${client%%:*}/truststore.p12" ] || return 1
        # Stores made before the password moved into a file are made again.
        [ -f "/out/${client%%:*}/store-password" ] || return 1
    done
    for file in $(certificates); do
        [ -f "$file" ] || return 1
        if ! openssl x509 -checkend $((RENEW_DAYS * 86400)) -noout -in "$file" > /dev/null; then
            echo "$file runs out within $RENEW_DAYS days"
            return 2
        fi
    done
}

# Services that are running keep the certificates they started with. Making a new CA under them would leave
# them unable to talk to anything started after, so that waits until the stack is down. Kafka is only in DNS
# while its container runs.
stack_running() {
    getent hosts kafka > /dev/null
}

if [ -n "${RENEW_CERTS:-}" ]; then
    if stack_running; then
        echo "RENEW_CERTS is set, but the stack is running. Run docker compose down first." >&2
        exit 1
    fi
    echo "RENEW_CERTS is set, making a new CA"
else
    status=0
    done_already || status=$?
    if [ "$status" -eq 0 ]; then
        echo "certificates already made"
        exit 0
    fi
    if [ "$status" -eq 2 ] && stack_running; then
        echo "the certificates will be made again on the next start after docker compose down"
        exit 0
    fi
fi

work=$(mktemp -d)
cd "$work"

key() {
    openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$1"
}

# cert <name> <serverAuth|clientAuth> [subjectAltName]
cert() {
    key "$1.key"
    openssl req -new -key "$1.key" -out "$1.csr" -subj "/CN=$1"
    {
        echo "extendedKeyUsage=$2"
        echo "basicConstraints=CA:FALSE"
        if [ -n "${3:-}" ]; then echo "subjectAltName=$3"; fi
    } > "$1.ext"
    openssl x509 -req -in "$1.csr" -CA ca.crt -CAkey ca.key -days "$CERT_DAYS" -out "$1.crt" -extfile "$1.ext"
}

random_password() {
    openssl rand -hex 16
}

# install <dir> <file> <uid> <mode>
install_file() {
    mkdir -p "/out/$1"
    rm -f "/out/$1/$2"
    cat > "/out/$1/$2"
    chown "$3" "/out/$1/$2"
    chmod "$4" "/out/$1/$2"
}

key ca.key
openssl req -x509 -new -key ca.key -out ca.crt -days "$CERT_DAYS" -subj "/CN=NordicBank local CA"

# localhost because the host reaches the servers on their published ports.
extra=""
for name in ${EXTRA_SERVER_NAMES:-}; do extra="$extra,$name"; done
cert kafka serverAuth "DNS:kafka,DNS:localhost$extra"
# Redis also uses its own certificate as a client in its health check. Postgres logs in to OpenBao with its own.
cert redis serverAuth,clientAuth "DNS:redis,DNS:localhost$extra"
cert postgres serverAuth,clientAuth "DNS:postgres,DNS:localhost$extra"

# Kafka wants its key and certificate in one PEM file, and the CA to check the clients' certificates. Runs as 1000.
cat kafka.key kafka.crt | install_file kafka kafka.pem 1000 400
install_file kafka ca.crt 0 444 < ca.crt

# Redis runs as 999. It needs the CA for the clients' certificates and for its health check.
install_file redis redis.key 999 400 < redis.key
install_file redis redis.crt 0 444 < redis.crt
install_file redis ca.crt 0 444 < ca.crt

# Postgres runs as 999 and won't start if others can read its key. Its entrypoint starts as root and reads the
# key to log in to OpenBao before it hands over to 999.
install_file postgres postgres.key 999 400 < postgres.key
install_file postgres postgres.crt 0 444 < postgres.crt
install_file postgres ca.crt 0 444 < ca.crt

# Keycloak serves HTTPS and runs as 1000. It needs the CA for Postgres and for the services' JWKS URLs, and logs
# in to OpenBao with its certificate.
cert keycloak serverAuth,clientAuth "DNS:keycloak,DNS:localhost$extra"
install_file keycloak keycloak.key 1000 400 < keycloak.key
install_file keycloak keycloak.crt 0 444 < keycloak.crt
install_file keycloak ca.crt 0 444 < ca.crt

# Jaeger runs as 10001. It needs the CA for the services' client certificates.
cert jaeger serverAuth "DNS:jaeger,DNS:localhost$extra"
install_file jaeger jaeger.key 10001 400 < jaeger.key
install_file jaeger jaeger.crt 0 444 < jaeger.crt
install_file jaeger ca.crt 0 444 < ca.crt

# Prometheus runs as 65534 (nobody). It needs the CA for the clients' certificates.
cert prometheus serverAuth "DNS:prometheus,DNS:localhost$extra"
install_file prometheus prometheus.key 65534 400 < prometheus.key
install_file prometheus prometheus.crt 0 444 < prometheus.crt
install_file prometheus ca.crt 0 444 < ca.crt

# Mailpit catches the alert mails, over STARTTLS and with its UI on HTTPS. Runs as 65534 (nobody).
cert mailpit serverAuth "DNS:mailpit,DNS:localhost$extra"
install_file mailpit mailpit.key 65534 400 < mailpit.key
install_file mailpit mailpit.crt 0 444 < mailpit.crt
install_file mailpit ca.crt 0 444 < ca.crt

# OpenBao, the secrets manager, runs as 100. The CA lets it check the clients' certificates when they log in.
cert openbao serverAuth "DNS:openbao,DNS:localhost$extra"
install_file openbao openbao.key 100 400 < openbao.key
install_file openbao openbao.crt 0 444 < openbao.crt
install_file openbao ca.crt 0 444 < ca.crt

# The web container serves the page and passes the API calls on to the portal backend. nginx runs as 101, and
# checks the backend's certificate with the CA.
cert web serverAuth "DNS:web,DNS:localhost$extra"
install_file web web.key 101 400 < web.key
install_file web web.crt 0 444 < web.crt
install_file web ca.crt 0 444 < ca.crt

# The same for the support app's page, in front of support-portal.
cert support-web serverAuth "DNS:support-web,DNS:localhost$extra"
install_file support-web support-web.key 101 400 < support-web.key
install_file support-web support-web.crt 0 444 < support-web.crt
install_file support-web ca.crt 0 444 < ca.crt

# No encryption and no MAC, so Java reads it without a password. It only holds the CA's certificate.
keytool -J-Dkeystore.pkcs12.certProtectionAlgorithm=NONE -J-Dkeystore.pkcs12.macAlgorithm=NONE \
    -importcert -noprompt -alias nordicbank-ca -file ca.crt -keystore truststore.p12 -storetype PKCS12 \
    -storepass unused

# Every service gets the CA, its own key and certificate in one PEM file (Kafka's and Redis's clients and
# Kafka UI read that) and in two (for OpenTelemetry and Grafana), the same as server.p12 for Ktor, and
# truststore.p12. truststore.p12 is written last, since it is what says a service is done.
for client in $CLIENTS; do
    name=${client%%:*}
    uid=${client##*:}
    cert "$name" serverAuth,clientAuth "DNS:$name,DNS:localhost$extra"
    install_file "$name" ca.crt 0 444 < ca.crt
    cat "$name.key" "$name.crt" | install_file "$name" client.pem "$uid" 400
    # The same key and certificate in two files, for the OpenTelemetry exporter.
    install_file "$name" client.key "$uid" 400 < "$name.key"
    install_file "$name" client.crt 0 444 < "$name.crt"
    random_password > "$name.password"
    openssl pkcs12 -export -in "$name.crt" -inkey "$name.key" -certfile ca.crt -name server \
        -passout "file:$name.password" -out "$name.p12"
    install_file "$name" server.p12 "$uid" 400 < "$name.p12"
    install_file "$name" store-password "$uid" 400 < "$name.password"
    install_file "$name" truststore.p12 0 444 < truststore.p12
done

cd /
rm -rf "$work"
echo "certificates made"
