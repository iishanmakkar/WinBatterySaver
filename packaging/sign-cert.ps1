# Creates (once) or reuses the free WBS code-signing cert in CurrentUser\My.
# A persistent cert keeps the publisher identity stable across releases.
#
# On headless runners (Windows Server Core) the PKI Certificate provider is
# unavailable, so there is no Cert: drive and New-SelfSignedCertificate cannot
# run. There we create the cert with the .NET CertificateRequest API and export
# it to a PFX the signing step reads instead of the store.
$ErrorActionPreference = "Stop"
$subject = "CN=Windows Battery Saver, O=WBS Open Source, C=IN"
$pfxPath = Join-Path $PSScriptRoot "..\build\selfsign.pfx"
$storeAvailable = $false
try { $storeAvailable = [bool](Test-Path Cert:\CurrentUser\My) } catch { $storeAvailable = $false }

if ($storeAvailable) {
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
}

# Reuse the PFX we created on an earlier run.
if (Test-Path $pfxPath) {
    $existing = New-Object System.Security.Cryptography.X509Certificates.X509Certificate2($pfxPath)
    if ($existing.NotAfter -gt (Get-Date)) {
        Write-Output "CERT_THUMBPRINT=$($existing.Thumbprint)"
        Write-Output "CERT_REUSED=1"
        Write-Output "CERT_PFX=$pfxPath"
        exit 0
    }
}

if ($storeAvailable) {
    $cert = New-SelfSignedCertificate -Subject $subject -KeyUsage DigitalSignature -FriendlyName "WBS Battery Saver Code Sign" -CertStoreLocation "Cert:\CurrentUser\My" -Type CodeSigningCert -NotAfter (Get-Date).AddYears(10)
    Write-Output "CERT_THUMBPRINT=$($cert.Thumbprint)"
    Write-Output "CERT_REUSED=0"
    exit 0
}

# Headless: .NET CertificateRequest (RSA 2048, SHA-256, code signing EKU).
$rsa = [System.Security.Cryptography.RSA]::Create(2048)
$req = New-Object System.Security.Cryptography.X509Certificates.CertificateRequest($subject, $rsa, [System.Security.Cryptography.HashAlgorithmName]::SHA256, [System.Security.Cryptography.RSASignaturePadding]::Pkcs1)
$oids = New-Object System.Security.Cryptography.OidCollection
$oids.Add([System.Security.Cryptography.Oid]::new("1.3.6.1.5.5.7.3.3")) | Out-Null
$req.CertificateExtensions.Add((New-Object System.Security.Cryptography.X509Certificates.X509EnhancedKeyUsageExtension($oids, $false)))
$req.CertificateExtensions.Add((New-Object System.Security.Cryptography.X509Certificates.X509KeyUsageExtension(
    [System.Security.Cryptography.X509Certificates.X509KeyUsageFlags]::DigitalSignature, $false)))
$cert = $req.CreateSelfSigned([DateTimeOffset]::UtcNow.AddDays(-1), [DateTimeOffset]::UtcNow.AddYears(10))
$pfxBytes = $cert.Export([System.Security.Cryptography.X509Certificates.X509ContentType]::Pfx)
$pfxDir = Split-Path -Parent $pfxPath
if (-not (Test-Path $pfxDir)) { New-Item -ItemType Directory -Force -Path $pfxDir | Out-Null }
[IO.File]::WriteAllBytes($pfxPath, $pfxBytes)
Write-Output "CERT_THUMBPRINT=$($cert.Thumbprint)"
Write-Output "CERT_REUSED=0"
Write-Output "CERT_PFX=$pfxPath"
