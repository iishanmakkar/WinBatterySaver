# Signs one exe with the WBS code-signing cert (thumbprint = $args[0]) using a
# trusted timestamp server. Idempotent: skips files that already carry a valid signature.
param([Parameter(Mandatory=$true)][string]$Thumbprint,
      [Parameter(Mandatory=$true)][string]$Path)

$ErrorActionPreference = 'Stop'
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
$result = Set-AuthenticodeSignature -FilePath $Path `
    -HashAlgorithm SHA256 `
    -Certificate $certificate `
    -TimestampServer 'http://timestamp.digicert.com'
Write-Output $result.Status
$signed = Get-AuthenticodeSignature -FilePath $Path
if ($signed.Status -notin @('Valid','NotTrusted') -or $signed.SignerCertificate.Thumbprint -ne $Thumbprint -or !$signed.TimeStamperCertificate) {
    throw "Expected timestamped signature missing or invalid on $Path ($($signed.Status))"
}
