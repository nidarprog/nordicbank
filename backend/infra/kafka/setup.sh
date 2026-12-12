#!/usr/bin/env bash
# Creates the topics and what each user may do. Safe to run on every start.
#
# Runs in Kafka's network namespace and talks to the broker on localhost:9091, a plaintext listener that
# nothing outside the Kafka container can reach. Everything else logs in with a client certificate, and the
# name in it is the user below. With the StandardAuthorizer a user can only do what an ACL allows.
set -euo pipefail

BIN=/opt/kafka/bin
BOOTSTRAP="${KAFKA_BOOTSTRAP:-localhost:9091}"
PAYMENTS="payments.payment-events.v1"
DLT="$PAYMENTS.dlt"
AUDIT="audit.audit-events.v1"
TOPICS=(
  "accounts.account-events.v1"
  "$PAYMENTS"
  "$DLT"
  "ledger.posting-events.v1"
)

for topic in "${TOPICS[@]}"; do
  $BIN/kafka-topics.sh --bootstrap-server "$BOOTSTRAP" --create --if-not-exists \
    --topic "$topic" --partitions 3 --replication-factor 1
done

# The copy of account-service's audit log. One partition so the entries stay in order, and kept forever.
$BIN/kafka-topics.sh --bootstrap-server "$BOOTSTRAP" --create --if-not-exists \
  --topic "$AUDIT" --partitions 1 --replication-factor 1 --config retention.ms=-1 --config retention.bytes=-1

allow() {
  $BIN/kafka-acls.sh --bootstrap-server "$BOOTSTRAP" --add --allow-principal "User:$1" "${@:2}" > /dev/null
}

# account-service publishes payment events from its outbox. It is the only service that should.
allow account-service --operation Write --operation Describe --topic "$PAYMENTS"
allow account-service --operation Write --operation Describe --topic "$AUDIT"

# The ledger books payment events in its own consumer group and puts the ones it can't book aside.
allow ledger-service --operation Read --operation Describe --topic "$PAYMENTS"
allow ledger-service --operation Read --group ledger-service
allow ledger-service --operation Write --operation Describe --topic "$DLT"

# The portal reads payment events from the end, without a group, to tell customers when money comes in.
allow customer-portal --operation Read --operation Describe --topic "$PAYMENTS"

# dlt-replay reads the dead letter topic without a group and sends single events back.
allow dlt-replay --operation Read --operation Describe --topic "$DLT"
allow dlt-replay --operation Write --operation Describe --topic "$PAYMENTS"

# The e2e run reads both topics, checks the ledger's offsets, and writes a copy and a broken event to the
# payment topic on purpose. It may not write to the dead letter topic.
allow e2e --operation Read --operation Describe --topic "$PAYMENTS"
allow e2e --operation Write --topic "$PAYMENTS"
allow e2e --operation Read --operation Describe --topic "$DLT"
allow e2e --operation Describe --group ledger-service
# And reads the audit copy to check it against the chain in the database.
allow e2e --operation Read --operation Describe --topic "$AUDIT"

# Kafka UI can look at everything and change nothing.
allow kafka-ui --operation Read --operation Describe --operation DescribeConfigs --topic '*'
allow kafka-ui --operation Describe --group '*'
allow kafka-ui --operation Describe --operation DescribeConfigs --cluster

$BIN/kafka-topics.sh --bootstrap-server "$BOOTSTRAP" --list
$BIN/kafka-acls.sh --bootstrap-server "$BOOTSTRAP" --list | grep -c "principal=User:" | xargs echo "ACL entries:"
