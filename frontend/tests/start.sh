#!/bin/sh
# Lets Chromium trust the local CA the way a browser on the host would after installing it, and forwards the
# addresses the portal and Keycloak use in their redirects to the containers. Then runs the tests.
set -eu

db="sql:$HOME/.pki/nssdb"
# A new database every start. "docker compose run tests" starts the same container again, and certutil -N on
# a database that is already there asks for its password and never stops asking.
rm -rf "$HOME/.pki/nssdb"
mkdir -p "$HOME/.pki/nssdb"
certutil -d "$db" -N --empty-password
certutil -d "$db" -A -t "C,," -n "NordicBank local CA" -i /certs/ca.crt

socat TCP-LISTEN:3000,fork,reuseaddr,bind=127.0.0.1 TCP:web:8443 &
socat TCP-LISTEN:8443,fork,reuseaddr,bind=127.0.0.1 TCP:keycloak:8443 &

exec npx playwright test "$@"
