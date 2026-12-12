# Kubernetes

The same stack as `compose.yaml`, on Kubernetes, rolled out the GitOps way with a Helm chart, Argo CD and
Kargo. Everything runs in Docker, so there is nothing to install but Docker.

    .\k8s.ps1        # Windows PowerShell
    sh k8s.sh         # Linux, macOS or Git Bash

Both start `compose.k8s.yaml` and follow the deploy step until the stack runs, then print the addresses. They
are the same as with compose, plus Argo CD on https://localhost:9443 and Kargo on https://localhost:9444.
Without the scripts:

    docker compose -f compose.k8s.yaml up -d --build
    docker compose -f compose.k8s.yaml logs -f deploy

Stop compose.yaml's stack first (`docker compose down`), since both use the same ports. Docker needs about
8 GB of memory for it. The first start takes 30 to 60 minutes, most of it the cluster pulling the images.

## What runs where

`compose.k8s.yaml` starts four containers:

| Container | What it does |
| --- | --- |
| k3s | one Kubernetes node (k3s, a certified Kubernetes). Privileged, since it runs the cluster's containers inside it |
| registry | the local image registry. The deploy step pushes to it, k3s and Kargo pull from it |
| charts | a plain Helm chart repository: nginx serving the packaged charts and `index.yaml` |
| deploy | the deploy step, `backend/deploy/deploy.sh`. Runs once and stops |

In the cluster:

| Namespace | What |
| --- | --- |
| nordicbank-dev | the stack in dev, from the chart in `backend/deploy/helm/nordicbank` |
| nordicbank-test, nordicbank-prod | the same for test and prod, when they are turned on |
| argocd | Argo CD, which keeps each namespace in line with the chart |
| kargo | Kargo, which decides which build each environment runs |
| nordicbank | the Kargo project: the warehouse, a stage per environment, the freight and promotions |
| cert-manager | cert-manager, for Kargo's own certificates |

## Environments, app of apps

The deploy step makes one Argo CD Application, `nordicbank-environments`. It renders the chart in
`backend/deploy/helm/environments`, which has:

- an Application per environment, `nordicbank-dev`, `nordicbank-test` and `nordicbank-prod`, each with the
  nordicbank chart and its own values file, `values.dev.yaml`, `values.test.yaml` or `values.prod.yaml`, on
  top of `values.yaml`
- the Kargo project, the warehouse and a stage per environment. dev takes new builds straight from the
  warehouse, test takes them from dev, prod from test.

What differs per environment:

| | dev | test | prod |
| --- | --- | --- | --- |
| copies of account-service and web | 1 | 2 | 3 and 2 |
| demo data | yes | yes | no |
| ports on the host | yes | no | no |
| promoted | by itself | by itself, after dev | by hand in Kargo |
| data, memory | the defaults | the defaults | more |

Only dev is on, since a laptop has memory for one copy of the stack. To turn test or prod on, set `enabled:
true` for it in `backend/deploy/helm/environments/values.yaml` and run the deploy step again. Turning one off
again removes its Application and its stack. Only one environment can have the host ports, so test and prod
keep theirs inside the cluster. To reach one, forward a port, here test's Jaeger to https://localhost:16687:

    docker compose -f compose.k8s.yaml run --rm -p 127.0.0.1:16687:16687 deploy kubectl -n nordicbank-test port-forward --address 0.0.0.0 svc/jaeger 16687:16686

The public addresses in `values.yaml` are dev's, so logging in to test's portal or Grafana from the browser would need
test's own addresses in `values.test.yaml` too.

The root Application leaves the chart version and image digests of the environments' Applications alone,
since Kargo sets those.

## How a change gets out

1. The deploy step builds the images with the build settings in `compose.yaml` and pushes them to the
   registry as `latest`. An image that didn't change keeps its digest.
2. It packages the chart, with `backend/infra` copied into it, and bumps the chart's version only when
   something in it changed.
3. Kargo's warehouse sees a new image digest or chart version. That is new freight.
4. The dev stage promotes new freight by itself. Kargo points dev's Argo CD Application at the chart version and
   sets the image digests on it.
5. Argo CD syncs, and the services roll over one copy at a time.
6. When dev is healthy with it, test gets the same freight, if it is on. prod waits for someone to promote it
   in Kargo's UI.

So after a change in the code, the chart or `backend/infra`, run the deploy step again:

    docker compose -f compose.k8s.yaml run --rm deploy

or `.\k8s.ps1` again. In Kargo's UI you can see the freight and promote an older build back by hand.

## From GitHub: CI builds, the cluster pulls

The steps above build on the laptop. The cluster can instead follow what CI publishes, so nothing is built
locally and a push to main is all it takes to get a change out:

1. CI's `release` job runs on main after the build, the tests and the compose run with e2e and Playwright
   have passed (`.github/workflows/ci.yml`).
2. `backend/deploy/release.sh` pushes the images to `ghcr.io/<owner>/nordicbank/...`, tagged with the
   version `0.2.<run number>` and the commit.
3. It packages both charts as that version, with the image tags written into the nordicbank chart's values,
   and adds them to the chart repository on the `gh-pages` branch, which GitHub Pages serves.
4. In the cluster Kargo watches only that chart repository. A new chart version is the whole build in one
   piece of freight, and from there it goes the same way: dev by itself, then test, prod by hand.

GitHub never reaches into the cluster; the cluster asks GitHub for new versions every minute. To start that
way, or switch a running cluster over:

    $env:NORDICBANK_SOURCE = "github"; .\k8s.ps1          # Windows PowerShell
    NORDICBANK_SOURCE=github sh k8s.sh                    # Linux, macOS or Git Bash

The deploy step then installs the platform as before, takes the newest version from the chart repository and
waits for dev to run it. Without the variable it builds locally again. For a fork, set `NORDICBANK_GITHUB` to
its `owner/repo`.

Once per repository on GitHub, since the cluster pulls without logging in:

- Settings, Pages: deploy from the branch `gh-pages`, folder `/`. The first release job makes the branch.
- The five packages under the profile's Packages (`nordicbank/account-service`, `ledger-service`,
  `customer-portal`, `web` and `e2e`): Package settings, change visibility to public.

## The chart

`backend/deploy/helm/nordicbank` has one template per part of the stack and uses the files in
`backend/infra` as they are, so the two setups can't drift apart. What is different from compose:

- `depends_on` is Argo CD sync waves: OpenBao first, then Postgres, Kafka, Redis and the observability, then
  Keycloak, then the services, then the web page. Argo CD waits for each wave to be healthy.
- certs-init is a Job that runs before every sync. It runs `make-certs.sh` once and turns each component's
  files into a Secret of its own (`certs-<name>`). Only that component mounts it.
- openbao-init and kafka-init run next to OpenBao and Kafka in the same pod. openbao-init unseals OpenBao again
  if it finds it sealed. The unseal key is on a volume only openbao-init mounts.
- account-service and the web page can run as more than one copy, with a disruption budget. ledger-service and
  the portal backend run as one, since each makes its client keys at startup and keeps them in memory: Keycloak
  would only know the key of one copy. A rolling update starts the new copy before it stops the old one.
- The ports on the host go through k3s's own load balancer, in the environment that has them.
- The probes wait longer than compose's health checks before they give up on a container. On a laptop the node
  is short of CPU while everything starts, and a probe that gives up too soon takes OpenBao or Keycloak out of
  its Service, which makes the services that need them stop too.

Render it without a cluster, from the repository:

    docker compose -f compose.k8s.yaml run --rm --no-deps --entrypoint sh deploy -c \
      "cp -r /repo/backend/deploy/helm/nordicbank /tmp/c && mkdir -p /tmp/c/files && cp -r /repo/backend/infra /tmp/c/files/ && helm template t /tmp/c -f /tmp/c/values.dev.yaml"

## Commands

| What | Command |
| --- | --- |
| roll out the newest build | `docker compose -f compose.k8s.yaml run --rm deploy` |
| follow CI instead of building here | `docker compose -f compose.k8s.yaml run --rm -e SOURCE=github deploy` |
| end-to-end checks in the cluster | `docker compose -f compose.k8s.yaml run --rm deploy e2e` |
| Argo CD's admin password | `docker compose -f compose.k8s.yaml run --rm deploy password argocd` |
| Kargo's admin password | `docker compose -f compose.k8s.yaml run --rm deploy password kargo` |
| kubectl from the deploy step | `docker compose -f compose.k8s.yaml run --rm deploy kubectl get applications -n argocd` |
| an OpenBao token for the UI | `docker compose -f compose.k8s.yaml run --rm deploy token` |
| kubectl | `docker compose -f compose.k8s.yaml exec k3s kubectl -n nordicbank-dev get pods` |
| stop | `docker compose -f compose.k8s.yaml down` |
| start over | `docker compose -f compose.k8s.yaml down -v` |

## What it doesn't do

- All environments run on the same node, so test and prod are there to show the flow, not to keep prod apart
  from the rest. A real setup has a cluster for prod.
- Kargo updates the environments' Argo CD Applications directly instead of writing the new versions to Git. That needs no Git
  server, but the Application in the cluster is the record of what runs, not a commit.
- Argo CD and Kargo use their own self-signed certificates, not the stack's CA.
- Postgres, Kafka, Redis and OpenBao are one copy each, the same as in compose.
