# Starts the whole stack and prints where everything is. Arguments go on to docker compose up, for example:
#   .\dev.ps1
#   .\dev.ps1 --no-build
#   .\dev.ps1 --logs       then follows the logs of all of it. Ctrl+C stops following, the stack keeps running.
# Without a shell profile that allows scripts: powershell -ExecutionPolicy Bypass -File dev.ps1
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

# Builds what changed, unless told --no-build.
$follow = $args -contains '--logs'
$rest = @($args | Where-Object { $_ -ne '--logs' })
$build = if ($rest -contains '--no-build') { @() } else { @('--build') }
docker compose up -d --wait @build @rest
if ($LASTEXITCODE -ne 0) {
    Write-Host ''
    Write-Host 'Not everything came up. See what is wrong with: docker compose ps -a, and docker compose logs <name>'
    Write-Host 'A slow first start can run past the wait. Running the same command again usually gets the rest up.'
    exit $LASTEXITCODE
}

$links = @(
    @('Customer portal',        'https://localhost:3000',        'kari.nordmann or ola.nordmann, or BankID'),
    @('Keycloak admin',         'https://localhost:8443/admin/', 'admin, password in OpenBao: secret/keycloak/admin'),
    @('Grafana',                'https://localhost:3001',        'drift.admin, through Keycloak'),
    @('OpenBao UI',             'https://localhost:8200/ui',     'token: docker compose run --rm openbao-init token'),
    @('Mailpit',                'https://localhost:8025',        "Grafana's alert mails"),
    @('Kafka UI',               'https://localhost:8090',        ''),
    @('Jaeger',                 'https://localhost:16686',       'traces'),
    @('account-service API',    'https://localhost:8081',        'DPoP-bound token'),
    @('ledger-service API',     'https://localhost:8082',        'DPoP-bound token'),
    @('Postgres',               'localhost:5432',                'TLS only'),
    @('Kafka',                  'localhost:29092',               'TLS with a client certificate'),
    @('Redis',                  'localhost:6379',                'TLS with a client certificate')
)

Write-Host ''
Write-Host 'NordicBank is up:'
Write-Host ''
foreach ($link in $links) {
    Write-Host ('  {0,-21} {1,-31} {2}' -f $link[0], $link[1], $link[2])
}
Write-Host ''
Write-Host '  The test users'' passwords are in OpenBao, under secret/test-users.'
Write-Host '  Run all the tests:  docker compose --profile test run --rm --build tests'
Write-Host '  Stop:               docker compose down      (add -v to start over with new data and passwords)'
Write-Host '  Logs:               docker compose logs -f   (or one of them: docker compose logs -f account-service)'
Write-Host ''

if ($follow) {
    docker compose logs -f --tail 20
}
