# Signs one exe with the WBS code-signing cert (thumbprint = $args[0]) using a
# trusted timestamp server. Idempotent: skips files that already carry a valid signature.
param([Parameter(Mandatory=$true)][string]$Thumbprint,
      [Parameter(Mandatory=$true)][string]$Path)

$ErrorActionPreference = 'Stop'
Import-Module Certificate -ErrorAction SilentlyContinue
$sig = Get-AuthenticodeSignature -FilePath $Path
if ($sig.Status -eq 'Valid' -and $sig.SignerCertificate.Thumbprint -eq $Thumbprint -and $sig.TimeStamperCertificate) {
    Write-Output "AlreadySigned"
    exit 0
}
# jpackage marks the app-image launcher read-only - clear it or signing is denied
$readAttr = Get-Item -LiteralPath $Path
if ($readAttr.IsReadOnly) { $readAttr.IsReadOnly = $false }
$store = New-Object System.Security.Cryptography.X509Certificates.X509Store('My','CurrentUser')
$store.Open([System.Security.Cryptography.X509Certificates.OpenFlags]::ReadOnly)
$certificate = $store.Certificates | Where-Object { $_.Thumbprint -eq $Thumbprint } | Select-Object -First 1
$store.Close()
if (-not $certificate -or -not $certificate.HasPrivateKey) { throw "Signing certificate $Thumbprint not found in CurrentUser\\My" }
# http, not https: some PowerShell 5.1 builds reject an https timestamp URL
# with "must be fully qualified"; the server still issues a valid timestamp.
$result = Set-AuthenticodeSignature -FilePath $Path `
    -HashAlgorithm SHA256 `
    -Certificate $certificate `
    -TimestampServer 'http://timestamp.digicert.com'
Write-Output $result.Status
$signed = Get-AuthenticodeSignature -FilePath $Path
# Some systems report an untrusted self-signed root as UnknownError (with that
# message) instead of NotTrusted - the signature itself is still intact.
$okStatus = $signed.Status -in @('Valid','NotTrusted') -or
    ($signed.Status -eq 'UnknownError' -and $signed.StatusMessage -match 'not trusted')
if (-not $okStatus -or $signed.SignerCertificate.Thumbprint -ne $Thumbprint -or !$signed.TimeStamperCertificate) {
    throw "Expected timestamped signature missing or invalid on $Path ($($signed.Status))"
}
