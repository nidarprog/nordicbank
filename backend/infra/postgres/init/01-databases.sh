#!/usr/bin/env bash
# Runs once, on the first start of an empty data volume. Each service gets its own database, owned by a role
# nobody logs in as. OpenBao makes the users the services log in with, as members of that role, and drops them
# again after an hour; see infra/openbao/setup.sh. Keycloak still has a fixed user, with its password in OpenBao.
set -euo pipefail

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  -v keycloak_password="$KEYCLOAK_DB_PASSWORD" \
  -v openbao_password="$OPENBAO_DB_PASSWORD" <<'SQL'
CREATE ROLE keycloak LOGIN PASSWORD :'keycloak_password';
CREATE DATABASE keycloak OWNER keycloak;

CREATE ROLE account_service NOLOGIN;
CREATE DATABASE accounts OWNER account_service;

CREATE ROLE ledger_service NOLOGIN;
CREATE DATABASE ledger OWNER ledger_service;

REVOKE ALL ON DATABASE accounts FROM PUBLIC;
REVOKE ALL ON DATABASE ledger FROM PUBLIC;
REVOKE ALL ON DATABASE keycloak FROM PUBLIC;

-- OpenBao's own user. It may make users and put them in the owner roles, but can't use those roles itself, so
-- it can't read the data. It may end the sessions of the users it drops. OpenBao changes the password at once.
CREATE ROLE openbao LOGIN CREATEROLE PASSWORD :'openbao_password';
GRANT account_service, ledger_service, pg_read_all_stats TO openbao WITH ADMIN TRUE, INHERIT FALSE, SET FALSE;
GRANT pg_signal_backend TO openbao;
SQL
