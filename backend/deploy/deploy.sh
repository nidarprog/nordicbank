#!/usr/bin/env bash
# The deploy step of compose.k8s.yaml. Runs in the k8s-tools image with the Docker socket, the repository at
# /repo and k3s's kubeconfig.
#   deploy.sh up             cert-manager, Argo CD and Kargo the first time, then builds and pushes the images,
#                            packages the charts and lets Kargo roll the new build out to dev. Waits until it
#                            runs. With SOURCE=github nothing is built here: Kargo follows what CI published to
#                            GitHub (images on ghcr.io, charts on GitHub Pages) instead.
#   deploy.sh e2e            the end-to-end checks as a Job in the cluster.
#   deploy.sh password NAME  the admin password for argocd or kargo.
#   deploy.sh token          an OpenBao token for the UI, valid for eight hours.
#   deploy.sh kubectl ARGS   kubectl against the cluster, for example a port-forward to test or prod.
# Safe to run again: what is there already is left alone.
set -euo pipefail

REPO=/repo
DEPLOY=$REPO/backend/deploy
# The same registry twice: k3s and this container reach it on the compose network, the Docker daemon on the
# host on its published port.
REGISTRY=172.31.250.10:5000
PUSH_REGISTRY=localhost:5001
CHARTS_URL=http://172.31.250.11:8080
SOURCE=${SOURCE:-local}
GITHUB_REPOSITORY=${GITHUB_REPOSITORY:-nidarprog/nordicbank}
CHARTS_DIR=/charts
NAMESPACE=nordicbank-dev
APP=nordicbank-dev
ROOT_APP=nordicbank-environments
SERVICES="account-service ledger-service customer-portal web support-web"

CERT_MANAGER_VERSION=v1.21.3
ARGOCD_CHART_VERSION=10.20.9
KARGO_VERSION=1.12.8

log() {
    echo "[deploy] $*"
}

# k3s writes its kubeconfig for 127.0.0.1. Here it is k3s on the compose network.
setup_kubeconfig() {
    for _ in $(seq 1 120); do
        [ -s /kubeconfig/kubeconfig.yaml ] && break
        sleep 2
    done
    sed 's#https://127.0.0.1:6443#https://k3s:6443#' /kubeconfig/kubeconfig.yaml > /tmp/kubeconfig
    export KUBECONFIG=/tmp/kubeconfig
    until kubectl get --raw /readyz > /dev/null 2>&1; do
        sleep 2
    done
}

# installed <release> <namespace> <chart version> [values file]: whether that version is deployed already,
# with those values. The release's description keeps a hash of the values file it was installed with.
installed() {
    helm list -n "$2" -o json 2>/dev/null | jq -e --arg r "$1" --arg v "$3" \
        '.[] | select(.name == $r and .status == "deployed" and (.chart | endswith("-" + $v)))' \
        > /dev/null || return 1
    [ -z "${4:-}" ] && return 0
    [ "$(helm status "$1" -n "$2" -o json | jq -r .info.description)" = "$(values_hash "$4")" ]
}

values_hash() {
    echo "values $(sha256sum "$1" | cut -c1-16)"
}

install_platform() {
    if ! installed cert-manager cert-manager "$CERT_MANAGER_VERSION"; then
        log "installing cert-manager $CERT_MANAGER_VERSION (Kargo needs it for its certificates)"
        helm upgrade --install cert-manager oci://quay.io/jetstack/charts/cert-manager \
            --version "$CERT_MANAGER_VERSION" --namespace cert-manager --create-namespace \
            --set crds.enabled=true --wait --timeout 10m > /dev/null
    fi

    if ! installed argocd argocd "$ARGOCD_CHART_VERSION" "$DEPLOY/platform/argocd-values.yaml"; then
        log "installing Argo CD (chart $ARGOCD_CHART_VERSION)"
        helm repo add argo https://argoproj.github.io/argo-helm > /dev/null
        helm upgrade --install argocd argo/argo-cd --version "$ARGOCD_CHART_VERSION" \
            --namespace argocd --create-namespace -f "$DEPLOY/platform/argocd-values.yaml" \
            --description "$(values_hash "$DEPLOY/platform/argocd-values.yaml")" --wait --timeout 10m > /dev/null
    fi

    if ! installed kargo kargo "$KARGO_VERSION" "$DEPLOY/platform/kargo-values.yaml"; then
        log "installing Kargo $KARGO_VERSION"
        kubectl create namespace kargo --dry-run=client -o yaml | kubectl apply -f - > /dev/null
        # The admin password is made once and kept in a Secret; Kargo only gets its hash.
        if ! kubectl -n kargo get secret kargo-admin-login > /dev/null 2>&1; then
            kubectl -n kargo create secret generic kargo-admin-login \
                --from-literal=password="$(openssl rand -hex 16)" \
                --from-literal=signing-key="$(openssl rand -hex 32)" > /dev/null
        fi
        password=$(kubectl -n kargo get secret kargo-admin-login -o jsonpath='{.data.password}' | base64 -d)
        signing_key=$(kubectl -n kargo get secret kargo-admin-login -o jsonpath='{.data.signing-key}' | base64 -d)
        hash=$(htpasswd -nbBC 10 "" "$password" | tr -d ':\n' | sed 's/^\$2y/$2a/')
        cat > /tmp/kargo-admin.yaml <<YAML
api:
  adminAccount:
    passwordHash: '$hash'
    tokenSigningKey: '$signing_key'
YAML
        helm upgrade --install kargo oci://ghcr.io/akuity/kargo-charts/kargo --version "$KARGO_VERSION" \
            --namespace kargo -f "$DEPLOY/platform/kargo-values.yaml" -f /tmp/kargo-admin.yaml \
            --description "$(values_hash "$DEPLOY/platform/kargo-values.yaml")" --wait --timeout 10m > /dev/null
        rm -f /tmp/kargo-admin.yaml
    fi
}

# After a restart of k3s the platform takes a while to come back, and Kargo's webhooks have to answer before
# the pipeline can be applied.
wait_for_platform() {
    for namespace in cert-manager argocd kargo; do
        kubectl -n "$namespace" wait --for=condition=Available deployment --all --timeout=15m > /dev/null
    done
}

# The digest the registry has for an image's latest tag.
digest() {
    curl -fsSI \
        -H 'Accept: application/vnd.oci.image.index.v1+json' \
        -H 'Accept: application/vnd.docker.distribution.manifest.list.v2+json' \
        -H 'Accept: application/vnd.oci.image.manifest.v1+json' \
        -H 'Accept: application/vnd.docker.distribution.manifest.v2+json' \
        "http://$REGISTRY/v2/nordicbank/$1/manifests/latest" \
        | tr -d '\r' | sed -n 's/^[Dd]ocker-[Cc]ontent-[Dd]igest: //p'
}

# Builds the images with compose.yaml's own build settings and pushes them as latest. An image that didn't
# change keeps its digest, so Kargo sees nothing new for it.
push_images() {
    log "building the images"
    # shellcheck disable=SC2086 # one argument per service
    docker compose -f "$REPO/compose.yaml" --progress quiet build $SERVICES e2e
    for service in $SERVICES e2e; do
        docker tag "nordicbank/$service:local" "$PUSH_REGISTRY/nordicbank/$service:latest"
        # Docker Desktop's port forwarding now and then drops a big layer; the registry keeps what it got.
        for try in 1 2 3 4 5; do
            docker push --quiet "$PUSH_REGISTRY/nordicbank/$service:latest" > /dev/null && break
            [ "$try" -eq 5 ] && exit 1
            log "push of $service failed, trying again"
            sleep 5
        done
        log "pushed $service $(digest "$service")"
    done
}

# package <chart dir> <version file>: packages a chart into the chart repository, with a new version only when
# something in it changed. The nordicbank chart gets a copy of backend/infra, which its ConfigMaps are made of.
package() {
    name=$(basename "$1")
    rm -rf "/tmp/chart-$name"
    cp -r "$1" "/tmp/chart-$name"
    if [ "$name" = nordicbank ]; then
        rm -rf "/tmp/chart-$name/files"
        mkdir -p "/tmp/chart-$name/files"
        cp -r "$REPO/backend/infra" "/tmp/chart-$name/files/infra"
    fi
    hash=$(cd "/tmp/chart-$name" && find . -type f -print0 | sort -z | xargs -0 sha256sum | sha256sum | cut -c1-16)
    if [ -f "$CHARTS_DIR/$2" ] && [ "$(cat "$CHARTS_DIR/$2.hash" 2>/dev/null)" = "$hash" ]; then
        log "chart $name unchanged, version $(cat "$CHARTS_DIR/$2")"
        return
    fi
    last=$(cat "$CHARTS_DIR/$2" 2>/dev/null || echo 0.1.0)
    version="0.1.$(( ${last##*.} + 1 ))"
    helm package "/tmp/chart-$name" --version "$version" --destination "$CHARTS_DIR" > /dev/null
    helm repo index "$CHARTS_DIR" --url "$CHARTS_URL"
    echo "$version" > "$CHARTS_DIR/$2"
    echo "$hash" > "$CHARTS_DIR/$2.hash"
    chmod -R a+rX "$CHARTS_DIR"
    log "packaged chart $name $version"
}

package_charts() {
    package "$DEPLOY/helm/nordicbank" version
    package "$DEPLOY/helm/environments" environments-version
    CHART_VERSION=$(cat "$CHARTS_DIR/version")
    ENVIRONMENTS_VERSION=$(cat "$CHARTS_DIR/environments-version")
}

# Where CI publishes: the images on ghcr.io and the chart repository on GitHub Pages, both public.
use_github() {
    owner=$(echo "${GITHUB_REPOSITORY%%/*}" | tr '[:upper:]' '[:lower:]')
    REGISTRY=ghcr.io/$owner
    CHARTS_URL=https://$owner.github.io/${GITHUB_REPOSITORY#*/}
    IMAGES_FROM_CHART=true
}

# The newest version of a chart in the chart repository.
newest_version() {
    helm repo add nordicbank "$CHARTS_URL" --force-update > /dev/null
    helm search repo "nordicbank/$1" -o json | jq -r --arg name "nordicbank/$1" '.[] | select(.name == $name) | .version'
}

# The charts CI published last. Kargo takes newer ones by itself after this.
github_versions() {
    CHART_VERSION=$(newest_version nordicbank)
    ENVIRONMENTS_VERSION=$(newest_version nordicbank-environments)
    if [ -z "$CHART_VERSION" ] || [ -z "$ENVIRONMENTS_VERSION" ]; then
        log "no charts at $CHARTS_URL yet. CI publishes them when main has passed its checks."
        exit 1
    fi
    log "the newest build on GitHub is $CHART_VERSION"
}

# App of apps: the one Application this script makes. It renders the environments chart, which has an
# Application per environment and the Kargo pipeline. Kargo changes the chart version and image digests of
# those Applications after this, so the root one leaves those fields alone.
apply_root_application() {
    kubectl apply -f - > /dev/null <<YAML
apiVersion: argoproj.io/v1alpha1
kind: Application
metadata:
  name: $ROOT_APP
  namespace: argocd
spec:
  project: default
  destination:
    server: https://kubernetes.default.svc
    namespace: argocd
  source:
    repoURL: $CHARTS_URL
    chart: nordicbank-environments
    targetRevision: "$ENVIRONMENTS_VERSION"
    helm:
      valuesObject:
        chartRepo: $CHARTS_URL
        registry: $REGISTRY
        imagesFromChart: $IMAGES_FROM_CHART
        initialChartVersion: "$CHART_VERSION"
  ignoreDifferences:
    - group: argoproj.io
      kind: Application
      jqPathExpressions:
        - .spec.source.targetRevision
        - .spec.source.helm.parameters
        - .operation
  syncPolicy:
    automated:
      prune: true
      selfHeal: true
    syncOptions:
      - RespectIgnoreDifferences=true
    retry:
      limit: 10
      backoff:
        duration: 10s
        maxDuration: 3m
YAML
    # Look at the registry and the chart repository now, not at the next interval.
    for _ in $(seq 1 60); do
        kubectl -n nordicbank get warehouse builds > /dev/null 2>&1 && break
        sleep 5
    done
    kubectl -n nordicbank annotate warehouse builds --overwrite "kargo.akuity.io/refresh=$(date +%s)" > /dev/null
}

# Coming from a local build, Kargo left image digests on the environments' Applications as Helm parameters.
# They would win over the tags in the chart from CI, and the root Application leaves parameters alone, so they
# go here.
drop_image_digests() {
    for app in $(kubectl -n argocd get applications -o name | grep '/nordicbank-' | grep -v "/$ROOT_APP\$"); do
        if [ -n "$(kubectl -n argocd get "$app" -o jsonpath='{.spec.source.helm.parameters}')" ]; then
            kubectl -n argocd patch "$app" --type json \
                -p '[{"op": "remove", "path": "/spec/source/helm/parameters"}]' > /dev/null
            log "dropped the image digests from the local build on ${app#*/}"
        fi
    done
}

# The value of a Helm parameter Kargo set on the dev Application.
parameter() {
    kubectl -n argocd get application "$APP" \
        -o jsonpath="{.spec.source.helm.parameters[?(@.name=='$1')].value}" 2>/dev/null || true
}

# Kargo only promotes freight that is newer than the last one. Going back to a build it has seen before, say local
# again after a run from GitHub with the same images, makes no new freight, so dev would wait forever. Then the old
# freight is promoted here. $1 is the digests the freight must have, {} when the images come with the chart.
promote_known_freight() {
    freight=$(kubectl -n nordicbank get freight -o json 2>/dev/null | jq -r --arg chart "$CHART_VERSION" \
        --argjson digests "$1" '
        (.items | sort_by(.metadata.creationTimestamp) | last | .metadata.name) as $newest
        | [.items[]
            | select(.charts[0].version == $chart)
            | select(([.images[]? | {key: (.repoURL | split("/") | last), value: .digest}] | from_entries)
                == $digests)]
        | sort_by(.metadata.creationTimestamp) | last | .metadata.name // empty
        | select(. != $newest)') || return 1
    [ -n "$freight" ] || return 1
    stage=$(kubectl -n nordicbank get stage dev -o json 2>/dev/null) || return 1
    [ "$(echo "$stage" | jq -r '.status.currentPromotion.freight.name // empty')" = "" ] || return 1
    [ "$(echo "$stage" | jq -r '.status.freightHistory[0].items[].name')" != "$freight" ] || return 1
    kubectl -n nordicbank create -f - > /dev/null <<EOF || return 1
apiVersion: kargo.akuity.io/v1alpha1
kind: Promotion
metadata:
  name: dev-$(date +%s)
  namespace: nordicbank
spec:
  stage: dev
  freight: $freight
EOF
    log "Kargo had this build already, promoted freight $(echo "$freight" | cut -c1-7) to dev again"
}

wait_for_rollout() {
    log "waiting for Kargo to promote the build and Argo CD to roll it out"
    want_digests='{}'
    if [ "$IMAGES_FROM_CHART" = false ]; then
        for service in $SERVICES; do
            want_digests=$(echo "$want_digests" | jq -c --arg s "$service" --arg d "$(digest "$service")" '.[$s] = $d')
        done
    fi
    started=$(date +%s)
    promoted=false
    want_version=$CHART_VERSION
    deadline=$(( $(date +%s) + 90 * 60 ))
    last=""
    while [ "$(date +%s)" -lt "$deadline" ]; do
        current=true
        # The API server can be slow to answer while everything starts, so a failed call is only another round.
        [ "$(kubectl -n argocd get application "$APP" -o jsonpath='{.spec.source.targetRevision}' 2>/dev/null)" \
            = "$want_version" ] \
            || current=false
        # Right after the Application changed, its status is still the one from before. It counts once Argo CD has
        # compared and synced what the Application says now.
        kubectl -n argocd get application "$APP" -o json 2>/dev/null | jq -e \
            '.status.sync.comparedTo.source == .spec.source and .status.operationState.syncResult.source == .spec.source' \
            > /dev/null || current=false
        # With images from the chart the version says it all; otherwise the digests have to be the newest too.
        if [ "$IMAGES_FROM_CHART" = false ]; then
            for pair in accountService:account-service ledgerService:ledger-service customerPortal:customer-portal web:web \
                supportWeb:support-web; do
                [ "$(parameter "images.${pair%%:*}.digest")" = "$(digest "${pair#*:}")" ] || current=false
            done
        fi
        status=$(kubectl -n argocd get application "$APP" \
            -o jsonpath='{.status.sync.status} {.status.health.status} {.status.operationState.phase}' 2>/dev/null \
            || true)
        if [ "$status" != "$last" ]; then
            log "Argo CD: $status (newest build promoted: $current)"
            last=$status
        fi
        case "$status" in
            "Synced Healthy Succeeded") [ "$current" = true ] && return 0 ;;
        esac
        # Give the warehouse two minutes to make new freight before falling back to an old one.
        if [ "$current" = false ] && [ "$promoted" = false ] && [ $(( $(date +%s) - started )) -gt 120 ]; then
            promote_known_freight "$want_digests" && promoted=true
        fi
        sleep 10
    done
    log "not healthy after 90 minutes. See: kubectl -n $NAMESPACE get pods"
    exit 1
}

print_links() {
    cat <<TEXT

NordicBank is up on Kubernetes (k3s), namespace $NAMESPACE:

  Customer portal       https://localhost:3000          kari.nordmann or ola.nordmann, or BankID
  Keycloak admin        https://localhost:8443/admin/   admin, password in OpenBao: secret/keycloak/admin
  Grafana               https://localhost:3001          drift.admin, through Keycloak
  OpenBao UI            https://localhost:8200/ui       token: docker compose -f compose.k8s.yaml run --rm deploy token
  Mailpit               https://localhost:8025          Grafana's alert mails
  Kafka UI              https://localhost:8090
  Jaeger                https://localhost:16686         traces
  account-service API   https://localhost:8081          DPoP-bound token
  ledger-service API    https://localhost:8082          DPoP-bound token
  Argo CD               https://localhost:9443          admin, password: ... run --rm deploy password argocd
  Kargo                 https://localhost:9444          admin, password: ... run --rm deploy password kargo

  Argo CD and Kargo use their own self-signed certificates, so the browser warns about those two.
  The test users' passwords are in OpenBao, under secret/test-users.
  Run the end-to-end checks:  docker compose -f compose.k8s.yaml run --rm deploy e2e
  kubectl:                    docker compose -f compose.k8s.yaml exec k3s kubectl -n $NAMESPACE get pods
  Stop:                       docker compose -f compose.k8s.yaml down   (add -v to start over)

TEXT
}

run_e2e() {
    log "running the end-to-end checks in the cluster"
    kubectl -n "$NAMESPACE" delete job e2e --ignore-not-found --wait > /dev/null
    rm -rf /tmp/chart-e2e
    cp -r "$DEPLOY/helm/nordicbank" /tmp/chart-e2e
    rm -rf /tmp/chart-e2e/files
    mkdir -p /tmp/chart-e2e/files
    cp -r "$REPO/backend/infra" /tmp/chart-e2e/files/infra
    # The e2e image of the build that runs: its version from CI, or the newest one pushed here.
    registry=$(kubectl -n argocd get application "$APP" -o jsonpath='{.spec.source.helm.valuesObject.registry}')
    if [ "$(kubectl -n argocd get application "$ROOT_APP" \
        -o jsonpath='{.spec.source.helm.valuesObject.imagesFromChart}')" = true ]; then
        image=(--set images.e2e.tag="$(kubectl -n argocd get application "$APP" -o jsonpath='{.spec.source.targetRevision}')")
    else
        image=(--set images.e2e.tag=latest --set images.e2e.digest="$(digest e2e)")
    fi
    helm template nordicbank /tmp/chart-e2e --namespace "$NAMESPACE" --show-only templates/e2e.yaml \
        -f /tmp/chart-e2e/values.dev.yaml --set e2e.enabled=true --set registry="$registry" "${image[@]}" \
        | kubectl -n "$NAMESPACE" apply -f - > /dev/null
    kubectl -n "$NAMESPACE" wait --for=condition=Ready pod -l app.kubernetes.io/name=e2e --timeout=5m > /dev/null \
        || true
    kubectl -n "$NAMESPACE" logs -f job/e2e -c e2e || true
    for _ in $(seq 1 30); do
        succeeded=$(kubectl -n "$NAMESPACE" get job e2e -o jsonpath='{.status.succeeded}')
        failed=$(kubectl -n "$NAMESPACE" get job e2e -o jsonpath='{.status.failed}')
        [ "${succeeded:-0}" -gt 0 ] && { log "e2e passed"; return 0; }
        [ "${failed:-0}" -gt 0 ] && { log "e2e failed"; return 1; }
        sleep 2
    done
    log "e2e didn't finish"
    return 1
}

setup_kubeconfig
case "${1:-up}" in
    up)
        install_platform
        wait_for_platform
        IMAGES_FROM_CHART=false
        case "$SOURCE" in
            local) push_images; package_charts ;;
            github) use_github; github_versions ;;
            *) echo "SOURCE is local or github, not $SOURCE" >&2; exit 2 ;;
        esac
        apply_root_application
        [ "$IMAGES_FROM_CHART" = true ] && drop_image_digests
        wait_for_rollout
        print_links
        ;;
    e2e)
        run_e2e
        ;;
    password)
        case "${2:-}" in
            argocd) kubectl -n argocd get secret argocd-initial-admin-secret -o jsonpath='{.data.password}' | base64 -d ;;
            kargo) kubectl -n kargo get secret kargo-admin-login -o jsonpath='{.data.password}' | base64 -d ;;
            *) echo "usage: deploy.sh password argocd|kargo" >&2; exit 2 ;;
        esac
        echo
        ;;
    kubectl)
        shift
        exec kubectl "$@"
        ;;
    token)
        kubectl -n "$NAMESPACE" exec openbao-0 -c init -- sh /scripts/setup.sh token
        echo
        ;;
    *)
        echo "usage: deploy.sh up|e2e|password argocd|kargo|token" >&2
        exit 2
        ;;
esac
