#!/bin/sh
# Starts Redis with TLS only and one user per service. A client logs in with its certificate: the name in it
# is its Redis user (tls-auth-clients-user CN). The users have no password, so AUTH can't log in as them.
# A client without a certificate from our CA doesn't get through the TLS handshake, and the default user is off.
#   account-service, ledger-service  SET and PING on dpop:jti:*  (DPoP replay check)
#                                    INCR and PEXPIRE on ratelimit:<own name>:*  (rate limits)
#   customer-portal                  SET, GETEX, GETDEL, DEL, INCR, PEXPIRE and PING on portal:*
#                                    (logins, sessions and the login rate limit)
#   support-portal                   the same on support:*, the support app's own
# The part in brackets is a selector: those commands only on those keys.
# The certificates are in /certs, made by infra/certs/make-certs.sh.
set -eu

cat > /tmp/redis.conf <<CONF
port 0
tls-port 6379
tls-cert-file /certs/redis.crt
tls-key-file /certs/redis.key
tls-ca-cert-file /certs/ca.crt
tls-auth-clients yes
tls-auth-clients-user CN
save ""
appendonly no
user default off
user account-service on resetpass resetkeys ~dpop:jti:* resetchannels -@all +set +ping (~ratelimit:account-service:* +incr +pexpire)
user ledger-service on resetpass resetkeys ~dpop:jti:* resetchannels -@all +set +ping (~ratelimit:ledger-service:* +incr +pexpire)
user customer-portal on resetpass resetkeys ~portal:* resetchannels -@all +set +getex +getdel +del +incr +pexpire +ping
user support-portal on resetpass resetkeys ~support:* resetchannels -@all +set +getex +getdel +del +incr +pexpire +ping
CONF

exec redis-server /tmp/redis.conf
