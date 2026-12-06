# Creates (once) or reuses the free WBS code-signing cert in CurrentUser\My.
# A persistent cert keeps the publisher identity stable across releases.
$ErrorActionPreference = "Stop"
# Windows runners do not always auto-load the PKI module (no Cert: drive).
Import-Module Certificate -ErrorAction SilentlyContinue
if (-not (Test-Path Cert:\CurrentUser\My)) { throw "Cert: drive unavailable - cannot create the code-signing certificate" }
$subject = "CN=Windows Battery Saver, O=WBS Open Source, C=IN"

$store = New-Object System.Security.Cryptography.X509Certificates.X509Store('My','CurrentUser')
$store.Open([System.Security.Cryptography.X509Certificates.OpenFlags]::ReadOnly)
$existing = $store.Certificates |
    Where-Object { $_.Subject -eq $subject -and $_.HasPrivateKey -and $_.NotBefore -le (Get-Date) -and $_.NotAfter -gt (Get-Date) } |
    Sort-Object NotAfter -Descending | Select-Object -First 1
$store.Close()

if ($existing) {
    Write-Output "CERT_THUMBPRINT=$($existing.Thumbprint)"
    Write-Output "CERT_REUSED=1"
    exit 0
}

$cert = New-SelfSignedCertificate -Subject $subject -KeyUsage DigitalSignature -FriendlyName "WBS Battery Saver Code Sign" -CertStoreLocation "Cert:\CurrentUser\My" -Type CodeSigningCert -NotAfter (Get-Date).AddYears(10)
Write-Output "CERT_THUMBPRINT=$($cert.Thumbprint)"
Write-Output "CERT_REUSED=0"
