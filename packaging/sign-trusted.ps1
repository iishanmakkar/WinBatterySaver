# WBS - trusted-CA code signing (the permanent fix for Smart App Control).
#
# Once the project has a real certificate-authority certificate, signing is:
#   .\gradlew.bat releaseBundle '-PsignPfx=C:\path\cert.pfx'
# or call this script directly per file:
#   powershell -File sign-trusted.ps1 -Pfx cert.pfx -PasswordEnv WBS_SIGN_PFX_PASS -Path some.exe
#
# The PFX password is read from the named environment variable, used once to
# import the certificate into a temporary CurrentUser store entry, and never
# passed on a command line (where same-user processes could read it).
#
# Where to get a recognized-CA cert (see docs/signing.md for full detail):
#   - SignPath Foundation  : FREE for open-source projects (application + approval)
#   - Certum (SimplySign)  : ~69 EUR/yr, open-source code signing, trusted CA
#   - Azure Trusted Signing: $9.99/mo, Microsoft's own CA (best SAC/SmartScreen outcome)
param(
    [Parameter(Mandatory=$true)][string]$Path,     # exe to sign
    [Parameter(Mandatory=$true)][string]$Pfx,      # path to PFX file
    [string]$PasswordEnv = 'WBS_SIGN_PFX_PASS',    # env var holding the PFX password
    [string]$Timestamp = 'http://timestamp.digicert.com'
)

$ErrorActionPreference = 'Stop'
Import-Module Certificate -ErrorAction SilentlyContinue

# locate signtool (Windows SDK) - fail clearly instead of trusting PATH
$signtool = Get-ChildItem 'C:\Program Files (x86)\Windows Kits\10\bin' -Recurse -Filter signtool.exe -ErrorAction SilentlyContinue |
    Where-Object { $_.FullName -match 'x64' } |
    Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
if (-not $signtool) { throw "signtool.exe not found under Windows Kits\10\bin - install the Windows SDK" }

$pass = [Environment]::GetEnvironmentVariable($PasswordEnv)
if (-not $pass) { throw "PFX password not found in env var $PasswordEnv" }

# Import into a temporary store entry, sign by thumbprint, then remove it.
$collection = New-Object System.Security.Cryptography.X509Certificates.X509Certificate2Collection
$collection.Import($Pfx, $pass, [System.Security.Cryptography.X509Certificates.X509KeyStorageFlags]::Exportable)
$thumbprint = $collection[0].Thumbprint
$store = New-Object System.Security.Cryptography.X509Certificates.X509Store('My','CurrentUser')
$store.Open([System.Security.Cryptography.X509Certificates.OpenFlags]::ReadOnly)
$existedBefore = @($store.Certificates | Where-Object { $_.Thumbprint -eq $thumbprint }).Count -gt 0
$store.Close()
$secPass = ConvertTo-SecureString $pass -AsPlainText -Force
$pass = $null
$cert = Import-PfxCertificate -FilePath $Pfx -Password $secPass -CertStoreLocation 'Cert:\CurrentUser\My'
try {
    & $signtool sign /fd SHA256 /td SHA256 /tr $Timestamp /sha1 $cert.Thumbprint $Path
    if ($LASTEXITCODE -ne 0) { throw "signtool failed with exit $LASTEXITCODE" }

    $status = (Get-AuthenticodeSignature -FilePath $Path).Status
    if ($status -ne 'Valid') { throw "Signature verification failed on $Path ($status)" }
    Write-Output "SIGNED $Path -> $status"
} finally {
    if (-not $existedBefore) {
        Remove-Item -LiteralPath ("Cert:\CurrentUser\My\" + $cert.Thumbprint) -ErrorAction SilentlyContinue
    }
}
