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

function Assert-ReleaseRejected([string]$Name, [switch]$VerifyOnly, [switch]$RequireApkSha256, [string]$ExpectedError) {
    $target = Join-Path $release "Translator_android-v$Name-debug.apk"
    $before = (Get-FileHash -LiteralPath $target).Hash
    $beforeJson = (Get-FileHash -LiteralPath $manifest).Hash
    $rejected = $false
    try {
        & $prepare -Root $sandbox -VerifyOnly:$VerifyOnly -RequireApkSha256:$RequireApkSha256
    } catch {
        if ($ExpectedError -and $_.Exception.Message -notmatch $ExpectedError) { throw }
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
    $expectedHash = (Get-FileHash -LiteralPath $fixture -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($json.versionCode -ne 24 -or $json.versionName -cne '0.17' -or $json.notes -cne 'keep' -or
        $json.apkSha256 -cne $expectedHash -or (Get-FileHash -LiteralPath $target).Hash -ne $expectedHash) {
        throw 'Valid APK or manifest did not match expected release'
    }

    # A legacy manifest may omit the digest. A new release must include it.
    $json.PSObject.Properties.Remove('apkSha256')
    $json | ConvertTo-Json | Set-Content -LiteralPath $manifest -Encoding UTF8
    & $prepare -Root $sandbox -VerifyOnly
    Assert-ReleaseRejected '0.17' -VerifyOnly -RequireApkSha256 -ExpectedError 'apkSha256'

    # A present value must be valid even in compatibility mode.
    Add-Member -InputObject $json -NotePropertyName apkSha256 -NotePropertyValue $expectedHash
    foreach ($invalid in @($null, '', 123, ('f' * 63), ('g' * 64), ('0' * 64))) {
        $json.apkSha256 = $invalid
        $json | ConvertTo-Json | Set-Content -LiteralPath $manifest -Encoding UTF8
        Assert-ReleaseRejected '0.17' -VerifyOnly -ExpectedError 'apkSha256'
    }
    Assert-ReleaseRejected '0.17' -VerifyOnly -RequireApkSha256 -ExpectedError 'apkSha256'

    # Re-preparing a release must replace a previous version's digest.
    & $prepare -Root $sandbox
    $json = Get-Content -LiteralPath $manifest -Raw -Encoding UTF8 | ConvertFrom-Json
    if ($json.apkSha256 -cne $expectedHash) { throw 'Stale APK digest was not replaced' }
    $json.apkSha256 = $expectedHash.ToUpperInvariant()
    $json | ConvertTo-Json | Set-Content -LiteralPath $manifest -Encoding UTF8
    $beforeJson = (Get-FileHash -LiteralPath $manifest).Hash
    & $prepare -Root $sandbox -VerifyOnly -RequireApkSha256
    if ((Get-FileHash -LiteralPath $manifest).Hash -ne $beforeJson -or
        (Get-FileHash -LiteralPath $target).Hash -ne $expectedHash) {
        throw 'Verification changed the manifest or APK'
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
    # A matching file digest must not mask the existing APK verification test.
    $json.apkSha256 = (Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash
    $json | ConvertTo-Json | Set-Content -LiteralPath $manifest -Encoding UTF8
    Assert-ReleaseRejected '0.17' -VerifyOnly
    Copy-Item -LiteralPath $fixture -Destination $target -Force
    $json.apkSha256 = $expectedHash
    $json | ConvertTo-Json | Set-Content -LiteralPath $manifest -Encoding UTF8
    & $prepare -Root $sandbox -VerifyOnly -RequireApkSha256
    Write-Host 'Release checks passed'
} finally {
    if ((Split-Path -Parent (Resolve-Path -LiteralPath $sandbox).Path) -eq $tempDir.TrimEnd('\', '/')) {
        Remove-Item -LiteralPath $sandbox -Recurse -Force
    }
}
