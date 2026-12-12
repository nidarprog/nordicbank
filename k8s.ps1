# Starts NordicBank on Kubernetes (k3s in a container, with Argo CD and Kargo), follows the deploy step until
# the stack runs, and prints where everything is. Run it again after a change to roll the new build out.
#   .\k8s.ps1
# Without a shell profile that allows scripts: powershell -ExecutionPolicy Bypass -File k8s.ps1
# Stop compose.yaml's stack first (docker compose down): both use the same ports.
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

docker compose -f compose.k8s.yaml up -d --build @args
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
docker compose -f compose.k8s.yaml logs -f --no-log-prefix deploy
$code = docker inspect -f '{{.State.ExitCode}}' nordicbank-k8s-deploy-1
if ($code -ne '0') {
    Write-Host ''
    Write-Host 'The deploy step failed. See what runs with:'
    Write-Host '  docker compose -f compose.k8s.yaml exec k3s kubectl -n nordicbank-dev get pods'
    exit 1
}
