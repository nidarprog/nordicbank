#!/usr/bin/env bash
# Publishes a build. CI runs it on main once the checks pass; it runs from the repository root.
# Pushes our images to REGISTRY tagged with VERSION and the commit, then packages both charts as VERSION into
# PAGES_DIR, the chart repository that is served at PAGES_URL. The nordicbank chart gets the image tag
# written into its values, so the chart version alone says which build it is, and Kargo only has to watch it.
#   REGISTRY=ghcr.io/owner VERSION=0.2.7 PAGES_DIR=pages PAGES_URL=https://owner.github.io/repo \
#       bash backend/deploy/release.sh
set -euo pipefail

: "${REGISTRY:?}" "${VERSION:?}" "${PAGES_DIR:?}" "${PAGES_URL:?}"
REGISTRY=$(echo "$REGISTRY" | tr '[:upper:]' '[:lower:]')
COMMIT=${COMMIT:-$(git rev-parse --short HEAD)}
SERVICES="account-service ledger-service customer-portal web support-web e2e"
# Without the build attestation, which has a timestamp in it, an image that didn't change keeps its digest.
export BUILDX_NO_DEFAULT_ATTESTATIONS=1

log() {
    echo "[release] $*"
}

log "building the images"
# shellcheck disable=SC2086 # one argument per service
docker compose --progress quiet build $SERVICES
for service in $SERVICES; do
    for tag in "$VERSION" "$COMMIT"; do
        docker tag "nordicbank/$service:local" "$REGISTRY/nordicbank/$service:$tag"
        docker push --quiet "$REGISTRY/nordicbank/$service:$tag" > /dev/null
    done
    log "pushed $REGISTRY/nordicbank/$service:$VERSION"
done

work=$(mktemp -d)
cp -r backend/deploy/helm/nordicbank "$work/nordicbank"
rm -rf "$work/nordicbank/files"
mkdir "$work/nordicbank/files"
cp -r backend/infra "$work/nordicbank/files/infra"
# Our images are the only ones with tag: local in the values.
sed -i "s/^    tag: local$/    tag: \"$VERSION\"/" "$work/nordicbank/values.yaml"
[ "$(grep -c "tag: \"$VERSION\"" "$work/nordicbank/values.yaml")" -eq 6 ] \
    || { log "expected six image tags in the chart's values"; exit 1; }

mkdir -p "$PAGES_DIR"
for chart in "$work/nordicbank" backend/deploy/helm/environments; do
    helm package "$chart" --version "$VERSION" --app-version "$COMMIT" --destination "$PAGES_DIR" > /dev/null
done
merge=()
[ -f "$PAGES_DIR/index.yaml" ] && merge=(--merge "$PAGES_DIR/index.yaml")
helm repo index "$PAGES_DIR" --url "$PAGES_URL" "${merge[@]}"
# GitHub Pages serves the files as they are.
touch "$PAGES_DIR/.nojekyll"
rm -rf "$work"
log "packaged the charts as $VERSION for $PAGES_URL"
