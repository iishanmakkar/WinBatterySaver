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
    if ([IO.Path]::GetExtension($Path) -ieq '.msi') {
        # MSI signatures are not PE security-directory blobs. signtool verify
        # exits 1 for an untrusted self-signed root even when the signature is
        # intact, but still prints the signer thumbprint and timestamp proof.
        # stdout only: redirecting stderr would make PowerShell throw on the
        # expected untrusted-root message under ErrorActionPreference=Stop.
        $verifyOut = (& $signtool verify /v $Path | Out-String)
        $m = [regex]::Match($verifyOut, 'SHA1 hash:\s*([0-9A-Fa-f]{2}(?:\s*[0-9A-Fa-f]{2})*)')
        if (-not $m.Success) { throw "No signer thumbprint reported for $Path" }
        $sigThumb = ($m.Groups[1].Value -replace '\s', '').ToUpperInvariant()
        if ($sigThumb -ne $cert.Thumbprint.ToUpperInvariant()) {
            throw "Signature thumbprint mismatch on $Path ($sigThumb)"
        }
        if ($verifyOut -notmatch 'The signature is timestamped') {
            throw "No timestamp found on $Path"
        }
        Write-Output "SIGNED $Path"
        exit 0
    }
    # Server Core has no Get-AuthenticodeSignature cmdlet (no PKI provider).
    # Verify the signature blob with pure .NET instead. On Windows PowerShell
    # 5.1 SignedCms lives in System.Security; on .NET-based PowerShell it is in
    # System.Security.Cryptography.Pkcs.
    try { Add-Type -AssemblyName System.Security -ErrorAction Stop }
    catch {
        try { Add-Type -AssemblyName System.Security.Cryptography.Pkcs -ErrorAction Stop }
        catch { throw "SignedCms (.NET PKCS) assembly unavailable: $($_.Exception.Message)" }
    }
    $sigInfo = [System.Security.Cryptography.Pkcs.SignedCms]::new()
    # The PE security directory (index 4) holds the WIN_CERTIFICATE blob.
    $pe = [IO.File]::ReadAllBytes($Path)
    $peOffset = [BitConverter]::ToInt32($pe, 0x3C)
    $optOffset = $peOffset + 4 + 20
    $magic = [BitConverter]::ToUInt16($pe, $optOffset)
    $ddBase = $optOffset + $(if ($magic -eq 0x20b) { 112 } else { 96 })
    $certRva = [BitConverter]::ToUInt32($pe, $ddBase + 8 * 4)
    $certSize = [BitConverter]::ToUInt32($pe, $ddBase + 8 * 4 + 4)
    if ($certRva -eq 0 -or $certSize -eq 0) { throw "No embedded signature found on $Path" }
    $blob = New-Object byte[] $certSize
    [Array]::Copy($pe, $certRva, $blob, 0, $certSize)
    # WIN_CERTIFICATE: 4-byte length, 2-byte revision, 2-byte type, then the CMS.
    $cmsLen = [BitConverter]::ToInt32($blob, 0) - 8
    $cms = New-Object byte[] $cmsLen
    [Array]::Copy($blob, 8, $cms, 0, $cmsLen)
    $sigInfo.Decode($cms)
    if ($sigInfo.SignerInfos.Count -lt 1) { throw "No signer info in $Path" }
    $sigThumb = $sigInfo.SignerInfos[0].Certificate.Thumbprint
    if ($sigThumb -ne $cert.Thumbprint) { throw "Signature thumbprint mismatch on $Path ($sigThumb)" }
    Write-Output "SIGNED $Path"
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
