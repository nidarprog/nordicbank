#!/bin/sh
# Starts the whole stack and prints where everything is. Arguments go on to docker compose up, for example:
#   sh dev.sh
#   sh dev.sh --no-build
#   sh dev.sh --logs        then follows the logs of all of it. Ctrl+C stops following, the stack keeps running.
set -e
cd "$(dirname "$0")"

# Builds what changed, unless told --no-build. --logs is ours, the rest goes to compose.
build=--build
follow=""
for arg in "$@"; do
    shift
    case "$arg" in
        --logs) follow=yes; continue ;;
        --no-build) build="" ;;
    esac
    set -- "$@" "$arg"
done

# shellcheck disable=SC2086 # $build is one word or none
if ! docker compose up -d --wait $build "$@"; then
    echo
    echo "Not everything came up. See what is wrong with: docker compose ps -a, and docker compose logs <name>"
    echo "A slow first start can run past the wait. Running the same command again usually gets the rest up."
    exit 1
fi

link() {
    printf '  %-21s %-31s %s\n' "$1" "$2" "$3"
}

echo
echo "NordicBank is up:"
echo
link "Customer portal" "https://localhost:3000" "kari.nordmann or ola.nordmann, or BankID"
link "Keycloak admin" "https://localhost:8443/admin/" "admin, password in OpenBao: secret/keycloak/admin"
link "Grafana" "https://localhost:3001" "drift.admin, through Keycloak"
link "OpenBao UI" "https://localhost:8200/ui" "token: docker compose run --rm openbao-init token"
link "Mailpit" "https://localhost:8025" "Grafana's alert mails"
link "Kafka UI" "https://localhost:8090" ""
link "Jaeger" "https://localhost:16686" "traces"
link "account-service API" "https://localhost:8081" "DPoP-bound token"
link "ledger-service API" "https://localhost:8082" "DPoP-bound token"
link "Postgres" "localhost:5432" "TLS only"
link "Kafka" "localhost:29092" "TLS with a client certificate"
link "Redis" "localhost:6379" "TLS with a client certificate"
echo
echo "  The test users' passwords are in OpenBao, under secret/test-users."
echo "  Run all the tests:  docker compose --profile test run --rm --build tests"
echo "  Stop:               docker compose down      (add -v to start over with new data and passwords)"
echo "  Logs:               docker compose logs -f   (or one of them: docker compose logs -f account-service)"
echo

if [ -n "$follow" ]; then
    docker compose logs -f --tail 20
fi
