#!/bin/sh
# Logs in to OpenBao with this container's own client certificate, puts the secrets it is given in the
# environment, and runs the command. The token is revoked before the command starts.
#   with-secrets.sh VAR=path#field [?VAR=path#field] ... -- command [args]
# A leading ? means the secret may be missing; the variable is then left out.
# BAO_ROLE, BAO_CLIENT_CERT and BAO_CLIENT_KEY say who logs in. bao itself is on the bao-tools volume.
set -eu

bao=/opt/bao/bao
export BAO_ADDR=${BAO_ADDR:-https://openbao:8200}
export BAO_CACERT=${BAO_CACERT:-/certs/ca.crt}
: "${BAO_ROLE:?}" "${BAO_CLIENT_CERT:?}" "${BAO_CLIENT_KEY:?}"
export BAO_CLIENT_CERT BAO_CLIENT_KEY

token=""
tries=0
while [ $tries -lt 30 ]; do
    token=$($bao login -method=cert -no-store -token-only name="$BAO_ROLE" 2>/dev/null) && break
    tries=$((tries + 1))
    sleep 2
done
if [ -z "$token" ]; then
    echo "could not log in to OpenBao as $BAO_ROLE" >&2
    exit 1
fi
export BAO_TOKEN="$token"

while [ $# -gt 0 ] && [ "$1" != "--" ]; do
    spec=$1
    optional=false
    case "$spec" in
        \?*) optional=true; spec=${spec#?} ;;
    esac
    name=${spec%%=*}
    reference=${spec#*=}
    if value=$($bao kv get -mount=secret -field="${reference#*#}" "${reference%%#*}" 2>/dev/null); then
        export "$name=$value"
    elif [ "$optional" = false ]; then
        echo "no secret ${reference} for $BAO_ROLE" >&2
        exit 1
    fi
    shift
done
[ $# -gt 0 ] && shift

$bao token revoke -self > /dev/null
unset BAO_TOKEN
exec "$@"
