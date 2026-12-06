# Signs one exe with the WBS code-signing cert (thumbprint = $args[0]) using a
# trusted timestamp server. Idempotent: skips files that already carry a valid signature.
param([Parameter(Mandatory=$false)][string]$Thumbprint,
      [Parameter(Mandatory=$false)][string]$Pfx,
      [Parameter(Mandatory=$true)][string]$Path)

$ErrorActionPreference = 'Stop'
Import-Module Certificate -ErrorAction SilentlyContinue

# Headless path (no Cert: store): sign directly from the PFX with signtool.
if ($Pfx) {
    $signtool = Get-ChildItem 'C:\Program Files (x86)\Windows Kits\10\bin' -Recurse -Filter signtool.exe -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -match 'x64' } | Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
    if (-not $signtool) { throw "signtool.exe not found under Windows Kits\10\bin - install the Windows SDK" }
    # jpackage marks the app-image launcher read-only - clear it or signing is denied.
    $attr = Get-Item -LiteralPath $Path
    if ($attr.IsReadOnly) { $attr.IsReadOnly = $false }
    $cert = New-Object System.Security.Cryptography.X509Certificates.X509Certificate2($Pfx)
    & $signtool sign /fd SHA256 /td SHA256 /tr 'http://timestamp.digicert.com' /f $Pfx $Path
    if ($LASTEXITCODE -ne 0) { throw "signtool failed with exit $LASTEXITCODE on $Path" }
    $signed = Get-AuthenticodeSignature -FilePath $Path
    $okStatus = $signed.Status -in @('Valid','NotTrusted') -or ($signed.Status -eq 'UnknownError' -and $signed.StatusMessage -match 'not trusted')
    if (-not $okStatus -or $signed.SignerCertificate.Thumbprint -ne $cert.Thumbprint) {
        throw "Signature verification failed on $Path ($($signed.Status))"
    }
    Write-Output $signed.Status
    exit 0
}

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
