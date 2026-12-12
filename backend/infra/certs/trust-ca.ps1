# Lets the browser trust the stack's local CA, for your own Windows user. Removes the CA it trusted before,
# since a new one is made after docker compose down -v, when the certificates run out, or with RENEW_CERTS.
# Run it from the repo root after docker compose up, or once the Kubernetes stack is up:
#   powershell -ExecutionPolicy Bypass -File backend/infra/certs/trust-ca.ps1
# Windows asks you to confirm the new CA. Chrome and Edge use this store, Firefox has its own.
$ErrorActionPreference = 'Stop'

$name = 'CN=NordicBank local CA'
$file = Join-Path ([IO.Path]::GetTempPath()) 'nordicbank-ca.crt'

# From compose's stack, or else from the Kubernetes one (compose.k8s.yaml), which keeps it in a Secret.
$ErrorActionPreference = 'Continue'
docker compose cp account-service:/certs/ca.crt $file 2>&1 | Out-Null
if ($LASTEXITCODE -ne 0) {
    $encoded = docker compose -f compose.k8s.yaml exec -T k3s kubectl -n nordicbank-dev get secret certs-web -o 'jsonpath={.data.ca\.crt}' 2>&1
    if ($LASTEXITCODE -ne 0 -or -not $encoded) { throw 'could not get the CA, is one of the stacks running?' }
    [IO.File]::WriteAllBytes($file, [Convert]::FromBase64String("$encoded"))
}
$ErrorActionPreference = 'Stop'

$new = New-Object Security.Cryptography.X509Certificates.X509Certificate2 $file
$old = Get-ChildItem Cert:\CurrentUser\Root | Where-Object { $_.Subject -eq $name -and $_.Thumbprint -ne $new.Thumbprint }
foreach ($cert in $old) {
    Remove-Item $cert.PSPath
    Write-Output "removed the old CA, valid until $($cert.NotAfter)"
}

if (Get-ChildItem Cert:\CurrentUser\Root | Where-Object { $_.Thumbprint -eq $new.Thumbprint }) {
    Write-Output 'the CA is already trusted'
} else {
    Import-Certificate -FilePath $file -CertStoreLocation Cert:\CurrentUser\Root | Out-Null
    Write-Output "trusted the CA, valid until $($new.NotAfter)"
}
Remove-Item $file
