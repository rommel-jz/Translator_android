$ErrorActionPreference = 'Stop'

# Exercise both local preparation and the CI check using a real, signed fixture.
$prepare = Join-Path $PSScriptRoot 'prepare-release.ps1'
$fixture = Join-Path (Split-Path -Parent $PSScriptRoot) 'release/Translator_android-v0.17-debug.apk'
$tempDir = [IO.Path]::GetFullPath([IO.Path]::GetTempPath())
$sandbox = Join-Path $tempDir ("translator-release-test-" + [Guid]::NewGuid().ToString('N'))
$build = Join-Path $sandbox 'app/build/outputs/apk/debug'
$release = Join-Path $sandbox 'release'
$manifest = Join-Path $sandbox 'update.json'
$gradle = Join-Path $sandbox 'app/build.gradle.kts'

function Set-TestVersion([int]$Code, [string]$Name, [string]$Package = 'com.rommel.translator') {
    @"
applicationId = "$Package"
versionCode = $Code
versionName = "$Name"
"@ | Set-Content -LiteralPath $gradle -Encoding UTF8
}

function Assert-ReleaseRejected([string]$Name, [switch]$VerifyOnly) {
    $target = Join-Path $release "Translator_android-v$Name-debug.apk"
    $before = (Get-FileHash -LiteralPath $target).Hash
    $beforeJson = (Get-FileHash -LiteralPath $manifest).Hash
    $rejected = $false
    try {
        & $prepare -Root $sandbox -VerifyOnly:$VerifyOnly
    } catch {
        $rejected = $true
        Write-Host "Rejected as expected - $_"
    }
    if (!$rejected -or (Get-FileHash -LiteralPath $target).Hash -ne $before -or
        (Get-FileHash -LiteralPath $manifest).Hash -ne $beforeJson) {
        throw 'Invalid release accepted or existing files modified'
    }
}

New-Item -ItemType Directory -Path $sandbox | Out-Null
try {
    New-Item -ItemType Directory -Path $build, $release | Out-Null
    $source = Join-Path $build 'app-debug.apk'
    $target = Join-Path $release 'Translator_android-v0.17-debug.apk'
    Copy-Item -LiteralPath $fixture -Destination $source
    '{"versionCode":1,"versionName":"older","apkUrl":"","mirrors":[],"notes":"keep"}' |
        Set-Content -LiteralPath $manifest -Encoding UTF8
    'existing' | Set-Content -LiteralPath $target
    'existing' | Set-Content -LiteralPath (Join-Path $release 'Translator_android-v0.18-debug.apk')
    Set-TestVersion 25 '0.17'
    Assert-ReleaseRejected '0.17'
    Set-TestVersion 24 '0.18'
    Assert-ReleaseRejected '0.18'
    Set-TestVersion 24 '0.17' 'example.invalid'
    Assert-ReleaseRejected '0.17'

    Set-TestVersion 24 '0.17'
    & $prepare -Root $sandbox
    $json = Get-Content -LiteralPath $manifest -Raw -Encoding UTF8 | ConvertFrom-Json
    if ($json.versionCode -ne 24 -or $json.versionName -cne '0.17' -or $json.notes -cne 'keep' -or
        (Get-FileHash -LiteralPath $target).Hash -ne (Get-FileHash -LiteralPath $fixture).Hash) {
        throw 'Valid APK or manifest did not match expected release'
    }
    $json.versionCode = 25
    $json | ConvertTo-Json | Set-Content -LiteralPath $manifest -Encoding UTF8
    Assert-ReleaseRejected '0.17' -VerifyOnly
    $json.versionCode = 24
    $json | ConvertTo-Json | Set-Content -LiteralPath $manifest -Encoding UTF8
    # Keep the package readable by aapt, while invalidating the signature.
    Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem
    $zip = [IO.Compression.ZipFile]::Open($target, [IO.Compression.ZipArchiveMode]::Update)
    try { $null = $zip.CreateEntry('tampered.txt') } finally { $zip.Dispose() }
    Assert-ReleaseRejected '0.17' -VerifyOnly
    Copy-Item -LiteralPath $fixture -Destination $target -Force
    & $prepare -Root $sandbox -VerifyOnly
    Write-Host 'Release checks passed'
} finally {
    if ((Split-Path -Parent (Resolve-Path -LiteralPath $sandbox).Path) -eq $tempDir.TrimEnd('\', '/')) {
        Remove-Item -LiteralPath $sandbox -Recurse -Force
    }
}
