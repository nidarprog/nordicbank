#!/bin/sh
# Starts NordicBank on Kubernetes (k3s in a container, with Argo CD and Kargo), follows the deploy step until
# the stack runs, and prints where everything is. Run it again after a change to roll the new build out.
#   sh k8s.sh
# Stop compose.yaml's stack first (docker compose down): both use the same ports.
set -e
cd "$(dirname "$0")"

docker compose -f compose.k8s.yaml up -d --build "$@"
docker compose -f compose.k8s.yaml logs -f --no-log-prefix deploy
if [ "$(docker inspect -f '{{.State.ExitCode}}' nordicbank-k8s-deploy-1)" != 0 ]; then
    echo
    echo "The deploy step failed. See what runs with:"
    echo "  docker compose -f compose.k8s.yaml exec k3s kubectl -n nordicbank-dev get pods"
    exit 1
fi
