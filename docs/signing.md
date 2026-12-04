# Signing Pacekiln for Windows

The build signs the launcher before creating the installers and ZIP. It then signs each installer before computing checksums. Run these commands from the repository root on Windows with the JDK 17 toolchain and WiX available.

## Local signing

```powershell
.\gradlew.bat releaseBundle
```

This creates or reuses a self-signed code-signing certificate in the current user's personal certificate store. It requires access to the timestamp service. Other machines may report an untrusted publisher. Application-control policies determine which binaries may run.

## Trusted signing

Provide the signing PFX path and set its password through the process environment variable `WBS_SIGN_PFX_PASS`. The Windows SDK signing tool must be available.

```powershell
.\gradlew.bat releaseBundle '-PsignPfx=C:\signing\publisher.pfx'
```

To verify the signed artifacts, inspect the installer and the launcher in the extracted ZIP using `Get-AuthenticodeSignature`. Check the signer, timestamp, and trust status. Compare each distribution file's SHA-256 with `build/dist/SHA256SUMS.txt`.

Use `.\gradlew.bat jpackageAppImage` for development builds that do not require a signing certificate.
