# Run with PowerShell 7 from any directory. No SDK installation required.
#Requires -Version 7.0
[CmdletBinding()]
param([switch]$Test, [switch]$PortableOnly, [switch]$CompileOnly, [string]$Jdk = $env:JAVA_HOME)
$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$cache = "$root\target\desktop-cache"
$so = "$root\target\novel-cache"
$dist = "$PSScriptRoot\dist"
$bundle = "$dist\小说下载器"
$version = '2.5.3'
$hash = '12A6FE21F2FE1F139934750A946335481C11AC6BCBC779D715DC54CBE061D139'
$web = "$cache\webview"
$wix = "$cache\wix\tools"
$exe = "$bundle\小说下载器.exe"
$engine = "$bundle\SoNovel"
New-Item -ItemType Directory -Force -Path $cache, $bundle, $so, "$engine\bridge" | Out-Null
if (!$Jdk -or !(Test-Path "$Jdk\bin\javac.exe")) {
    $Jdk = (Get-ChildItem "$HOME\.jdks\*21*\bin\javac.exe" | Select-Object -First 1).Directory.Parent.FullName
}
if (!$Jdk) {throw 'Specify a JDK 21 directory with -Jdk'}

function Get-VerifiedArtifact($name, $url, $sha, $dir = $cache) {
    $file = Join-Path $dir $name
    if (!(Test-Path -LiteralPath $file)) {
        & curl.exe --proto '=https' --proto-redir '=https' -fsSL --retry 2 --connect-timeout 20 --max-time 2400 $url -o "$file.part"
        if ($LASTEXITCODE -ne 0) { throw "Download failed: $url" }
        if ((Get-FileHash -LiteralPath "$file.part").Hash -ne $sha) { throw "SHA-256 mismatch: $name" }
        Move-Item -LiteralPath "$file.part" -Destination $file
    }
    if ((Get-FileHash -LiteralPath $file).Hash -ne $sha) { throw "SHA-256 mismatch: $file" }
    if ($name.EndsWith('.zip') -and $dir -eq $cache) {
        Expand-Archive -LiteralPath $file -DestinationPath "$cache\$([IO.Path]::GetFileNameWithoutExtension($file))" -Force
    }
}
Get-VerifiedArtifact windows.tar.gz 'https://github.com/freeok/so-novel/releases/download/v1.12.1/sonovel-windows.tar.gz' '9E285746F633DF5A2F007B8279865346A798C9E39225BE6BA8A342FE53E40B71' $so
Get-VerifiedArtifact source.zip 'https://codeload.github.com/freeok/so-novel/zip/refs/tags/v1.12.1' 'A3AFD89DBD76C91FF3BC126E356A9CEB46FE2FB6EC9B496ED1BD4C4488599E2F' $so
tar.exe -xzf "$so\windows.tar.gz" -C $bundle SoNovel/runtime SoNovel/app.jar SoNovel/config.ini
if ($LASTEXITCODE) {throw 'Cannot extract so-novel runtime'}
New-Item -ItemType Directory -Force -Path "$engine\rules" | Out-Null
Copy-Item -LiteralPath "$root\android\app\src\main\assets\rules\main.json" -Destination "$engine\rules\main.json" -Force
Expand-Archive -LiteralPath "$so\source.zip" -DestinationPath $so -Force
Copy-Item "$so\so-novel-1.12.1\LICENSE" "$engine\AGPL-3.0.txt"
Copy-Item -LiteralPath "$so\so-novel-1.12.1\bundle\DISCLAIMER.md","$PSScriptRoot\NovelWorker.java","$so\source.zip" -Destination $engine
& "$Jdk\bin\javac.exe" --release 21 -encoding UTF-8 -proc:none -cp "$engine\app.jar" -d "$engine\bridge" "$PSScriptRoot\NovelWorker.java"
if ($LASTEXITCODE) {throw 'Java bridge compilation failed'}
Get-VerifiedArtifact core.exe "https://github.com/zhongbai2333/Tomato-Novel-Downloader/releases/download/v$version/TomatoNovelDownloader-Win64-v$version.exe" $hash
Get-VerifiedArtifact webview.zip 'https://api.nuget.org/v3-flatcontainer/microsoft.web.webview2/1.0.4402.50/microsoft.web.webview2.1.0.4402.50.nupkg' 'CE932A5FC2E49A050839434EEC3D31F8FF0B7CB8E2FFCC79CB541B256F4B1F2B'
Copy-Item -LiteralPath "$cache\core.exe" -Destination "$bundle\TomatoCore.exe"
Copy-Item -LiteralPath "$web\lib\net462\Microsoft.Web.WebView2.Core.dll", "$web\lib\net462\Microsoft.Web.WebView2.WinForms.dll", "$web\runtimes\win-x64\native\WebView2Loader.dll" -Destination $bundle
Copy-Item -LiteralPath "$web\LICENSE.txt" -Destination "$bundle\WebView2-LICENSE.txt"
Copy-Item -LiteralPath "$web\NOTICE.txt" -Destination "$bundle\WebView2-NOTICE.txt"
Copy-Item -LiteralPath "$root\licenses\Tomato-MIT.txt" -Destination "$bundle\LICENSE.txt"
Copy-Item -LiteralPath "$root\licenses\msedge-tts-LICENSE.txt" -Destination $bundle
Copy-Item -LiteralPath "$PSScriptRoot\使用说明.txt" -Destination $bundle
"namespace TomatoDesktop { static class Build { public const string Version = ""$version"", CoreHash = ""$hash""; } }" | Set-Content -LiteralPath "$so\Build.cs"
$icon = "$root\assets\Tomato-downloader-ico.ico"
Push-Location $PSScriptRoot
try {
    $resources = 'bridge.js', 'desktop.js', 'desktop.css', 'other.js', 'assets\landscape.jpg', 'assets\classics.jpg' |
        ForEach-Object { "/resource:$_,$([IO.Path]::GetFileName($_))" }
    & "$env:WINDIR\Microsoft.NET\Framework64\v4.0.30319\csc.exe" /nologo /target:winexe /platform:x64 /optimize+ /codepage:65001 "/out:$exe" "/win32icon:$icon" /win32manifest:app.manifest @resources /reference:System.Web.Extensions.dll "/reference:$bundle\Microsoft.Web.WebView2.Core.dll" "/reference:$bundle\Microsoft.Web.WebView2.WinForms.dll" Core.cs Desktop.cs Smoke.cs OtherBooks.cs "$so\Build.cs"
    if ($LASTEXITCODE) { throw 'Desktop compilation failed' }
    if ($Test) {
        $tests = New-Item -Type Directory -Path "$so\test-$([guid]::NewGuid())"
        $app = Start-Process -FilePath $exe -ArgumentList '--smoke-test' -WorkingDirectory $tests.FullName -PassThru -WindowStyle Hidden
        if (!$app.WaitForExit(370000)) { $app.Kill(); throw "Smoke test timeout in $tests" }
        $dir = (Get-ChildItem -LiteralPath $tests.FullName -Directory | Select-Object -First 1).FullName
        Write-Host "Test output: $dir"
        if ($app.ExitCode -ne 0 -or !(Test-Path -LiteralPath "$dir\success.txt")) {
            if (Test-Path -LiteralPath "$dir\error.txt") { Get-Content -LiteralPath "$dir\error.txt" }
            throw "Smoke test failed ($($app.ExitCode))"
        }
        if (Get-Process -Id (Get-Content -LiteralPath "$dir\pid.txt") -ErrorAction SilentlyContinue) { throw 'Core still running' }
        Get-Content -LiteralPath "$dir\success.txt"
    }
    if ($CompileOnly) { return }
    $zip = "$dist\NovelHub-Win64-Portable.zip"
    Compress-Archive -LiteralPath $bundle -DestinationPath $zip -Force
    $artifacts = @($zip)
    if (!$PortableOnly) {
        Get-VerifiedArtifact wix.zip 'https://api.nuget.org/v3-flatcontainer/wix/3.14.1/wix.3.14.1.nupkg' '15D50463C73DCE31FBEA5440AC33AF47E92D54D4188166D207E9E39577B8FE0F'
        $msi = "$dist\NovelHub-Win64-Setup.msi"
        $license = (Get-Content -LiteralPath "$root\licenses\Tomato-MIT.txt") -join '\par '
        "{\rtf1\ansi\deff0{\fonttbl{\f0 Segoe UI;}}\f0\fs18 $license}" | Set-Content -LiteralPath "$cache\license.rtf" -Encoding ascii
        & "$wix\heat.exe" dir $engine -nologo -gg -srd -sfrag -scom -sreg -cg OtherEngine -dr ENGINEDIR -var var.Engine -out "$so\engine.wxs"
        if ($LASTEXITCODE) { throw 'Engine manifest failed' }
        & "$wix\candle.exe" -nologo -arch x64 "-dBundle=$bundle" "-dEngine=$engine" "-dIcon=$icon" "-dLicense=$cache\license.rtf" -out "$so\" setup.wxs "$so\engine.wxs"
        if ($LASTEXITCODE) { throw 'MSI compilation failed' }
        & "$wix\light.exe" -nologo -spdb -sval -ext "$wix\WixUIExtension.dll" -cultures:zh-cn -out $msi "$so\setup.wixobj" "$so\engine.wixobj"
        if ($LASTEXITCODE) { throw 'MSI linking failed' }
        $artifacts += $msi
    }
    Get-FileHash -LiteralPath $artifacts | ForEach-Object { "$($_.Hash)  $(Split-Path -Leaf $_.Path)" } | Set-Content -LiteralPath "$dist\SHA256SUMS.txt"
    Write-Host "Ready: $dist"
} finally { Pop-Location }
