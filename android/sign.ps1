#Requires -Version 7.0
[CmdletBinding()]
param(
    [string]$Sdk = $env:ANDROID_HOME,
    [string]$KeyDirectory = "$HOME\.android\novelhub-signing",
    [string]$Output = "$PSScriptRoot\..\dist\android"
)
$ErrorActionPreference = "Stop"
$tools = Join-Path $Sdk "build-tools\35.0.0"
$unsigned = "$PSScriptRoot\app\build\outputs\apk\release\app-release-unsigned.apk"
$key = Join-Path $KeyDirectory "novelhub.p12"
if (!(Test-Path -LiteralPath $unsigned)) { throw 'Run :app:assembleRelease first' }
if (!(Test-Path -LiteralPath $key)) { throw "Missing PKCS12 file $key" }

New-Item -Type Directory -Path $Output -Force | Out-Null
$env:ANDROID_HOME = $Sdk
$version = ConvertFrom-StringData (Get-Content -Raw "$PSScriptRoot/version.properties")
$apk = Join-Path $Output "NovelHub-$($version.versionName)-arm64-v8a.apk"
$temporary = Join-Path $Output "signed-$([guid]::NewGuid()).apk"
$localPassword = !$env:NOVELHUB_KEY_PASSWORD
try {
    if ($localPassword) {
        $secure = Get-Content -LiteralPath "$KeyDirectory\password.dpapi" | ConvertTo-SecureString
        $env:NOVELHUB_KEY_PASSWORD = [Net.NetworkCredential]::new('', $secure).Password
    }
    & "$tools\apksigner.bat" sign --ks $key --ks-key-alias novelhub --ks-pass env:NOVELHUB_KEY_PASSWORD --v4-signing-enabled false --out $temporary $unsigned
    if ($LASTEXITCODE) { throw 'Signing failed' }
} finally {
    if ($localPassword) { Remove-Item Env:NOVELHUB_KEY_PASSWORD -ErrorAction SilentlyContinue }
}
& "$tools\apksigner.bat" verify --verbose --print-certs $temporary
if ($LASTEXITCODE) { throw 'Signature verification failed' }
& "$tools\zipalign.exe" -c -P 16 4 $temporary
if ($LASTEXITCODE) { throw 'Unaligned APK' }
python "$PSScriptRoot\verify-apk.py" $temporary
if ($LASTEXITCODE) { throw 'APK verification failed' }
Move-Item -LiteralPath $temporary -Destination $apk -Force
$hash = (Get-FileHash -LiteralPath $apk).Hash.ToLowerInvariant()
"$hash  $(Split-Path -Leaf $apk)" | Set-Content -Encoding ascii -LiteralPath (Join-Path $Output 'SHA256SUMS.txt')
Get-Item -LiteralPath $apk | Select-Object FullName, Length
