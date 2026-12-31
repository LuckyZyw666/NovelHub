#Requires -Version 7.0
param([string]$Jdk=$env:JAVA_HOME, [string]$Engine="$PSScriptRoot\..\dist\小说下载器\SoNovel")
$ErrorActionPreference='Stop'
$Engine=(Resolve-Path -LiteralPath $Engine).Path
$root=New-Item -ItemType Directory -Path "$PSScriptRoot\..\target\worker-$([guid]::NewGuid())" -Force
$cp="$root;$Engine\app.jar"
& "$Jdk\bin\javac.exe" --release 21 -encoding UTF-8 -proc:none -cp "$Engine\app.jar" -d $root "$PSScriptRoot\..\NovelWorker.java" "$PSScriptRoot\WorkerFixture.java"
if ($LASTEXITCODE) {throw 'Compilation failed'}
'[{"name":"test","url":"https://example.invalid/","search":{"url":"https://example.invalid/search","method":"post","data":"{searchkey: %s}","result":"article","bookName":"a","author":"b"},"needProxy":true,"crawl":{"maxAttempts":2},"book":{"bookName":"h1","author":"b"},"toc":{"item":"a"},"chapter":{"content":"#text","paragraphTagClosed":true,"paragraphTag":"p","filterTxt":"ignore","filterTag":"script"}}]' | Set-Content "$root\rules.json"
function Test-WorkerScenario($mode,$calls,$hasFile) {
    $work=New-Item -ItemType Directory -Path "$root\$mode"
    if ($mode -notin 'preview','search') {Copy-Item "$root\preview\preview.json" -Destination $work}
    Push-Location $work
    try {
        $lines = & "$Engine\runtime\bin\java.exe" "-Dfile.encoding=UTF-8" -cp $cp WorkerFixture $Engine $mode 2>stderr.log
        if ($LASTEXITCODE -or $lines -notcontains "calls=$calls") {
            $lines
            Get-Content stderr.log -Tail 20
            throw "Unexpected worker requests in $mode"
        }
        $file = @(Get-ChildItem -File -Filter '*.txt')
        if ($mode -eq 'search' -and (!($lines -match '"type":"results"' | Where-Object { $_ -match '"bookName":"测试书"' }) -or
            ($lines -match '"type":"results"' | Where-Object { $_ -match '/related' }) -or !($lines -match '"rejected":20'))) {
            $lines
            throw "Incorrect search results"
        }
        if ($file.Count -ne [int]$hasFile) {throw "Unexpected output in $mode"}
        if ($hasFile) {
            $book = Get-Content -Raw -LiteralPath $file[0].FullName
            if (!$book.Contains('chapter/one') -or !$book.Contains('chapter/three') -or $book.Contains('chapter/two') -ne ($mode -eq 'resume')) {
                throw "Incorrect content in $mode"
            }
        }
        if ($mode -in 'partial','strict' -and !($lines -match '"type":"missing"' | Where-Object { $_ -match '"data":\[2\]' })) {throw 'Missing chapter list incorrect'}
        $reason = switch -Wildcard ($mode) {
            'http*' { 'HTTP ' + $mode.Substring(4) }
            'tls' { '证书' }
            'partial' { '超时' }
        }
        if ($reason -and !($lines -match '"type":"diagnosis"' | Where-Object { $_ -match $reason })) {
            $lines
            throw "Incorrect diagnosis in $mode"
        }
        Write-Host "$mode OK $calls"
    } finally {Pop-Location}
}
Test-WorkerScenario search '{/book=1, /search=1}' $false
Test-WorkerScenario preview '{/book=2}' $false
Test-WorkerScenario strict '{/one=2, /three=1, /two=3}' $false
Test-WorkerScenario partial '{/two=3}' $true
foreach ($code in 403,404) {Test-WorkerScenario "http$code" '{/two=1}' $true}
Test-WorkerScenario http429 '{/two=3}' $true
Test-WorkerScenario tls '{/two=3}' $true
Test-WorkerScenario resume '{/two=1}' $true
Get-ChildItem "$root\cache" -Recurse -File | ForEach-Object { $_.LastWriteTimeUtc=[DateTime]::UtcNow.AddDays(-8) }
Test-WorkerScenario empty '{/one=3, /three=3, /two=3}' $false
