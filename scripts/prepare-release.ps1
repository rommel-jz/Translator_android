param(
    [string]$Root = (Split-Path -Parent $PSScriptRoot),
    [switch]$VerifyOnly
)

$ErrorActionPreference = 'Stop'
$Root = (Resolve-Path -LiteralPath $Root).Path
$gradlePath = Join-Path $Root "app/build.gradle.kts"
$updatePath = Join-Path $Root "update.json"
$gradle = Get-Content -LiteralPath $gradlePath -Raw -Encoding UTF8
$package = [regex]::Match($gradle, '(?m)^\s*applicationId\s*=\s*"([^"]+)"').Groups[1].Value
$versionName = [regex]::Match($gradle, '(?m)^\s*versionName\s*=\s*"([\w.-]+)"').Groups[1].Value
$versionCode = [regex]::Match($gradle, '(?m)^\s*versionCode\s*=\s*(\d+)\b').Groups[1].Value
if ($package -cne 'com.rommel.translator' -or -not $versionName -or -not $versionCode) {
    throw "请核对 build.gradle.kts 中的 applicationId、versionName 和 versionCode"
}

$releaseDir = Join-Path $Root "release"
$fileName = "Translator_android-v$versionName-debug.apk"
$targetApk = Join-Path $releaseDir $fileName
$apkUrl = "https://github.com/rommel-jz/Translator_android/releases/download/v$versionName/$fileName"
$json = Get-Content -LiteralPath $updatePath -Raw -Encoding UTF8 | ConvertFrom-Json
if ($VerifyOnly) {
    $apkPath = $targetApk
    if ($json.versionCode -ne [int]$versionCode -or $json.versionName -cne $versionName -or $json.apkUrl -cne $apkUrl) {
        throw "update.json 的版本号或下载地址与预期发布包不一致"
    }
} else {
    $apkPath = Join-Path $Root "app/build/outputs/apk/debug/app-debug.apk"
}
if (-not (Test-Path -LiteralPath $apkPath -PathType Leaf)) {
    throw "找不到 APK，请先编译并准备发布包。缺少 $apkPath"
}

# 本地和 CI 使用同一套 SDK 工具，读取实际 APK，无需私钥。
$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
$properties = Join-Path $Root 'local.properties'
if (-not $sdk -and (Test-Path -LiteralPath $properties)) {
    $sdk = [regex]::Match((Get-Content -LiteralPath $properties -Raw -Encoding UTF8), '(?m)^sdk\.dir\s*=\s*(.+)').Groups[1].Value
    $sdk = $sdk.Trim().Replace('\:', ':').Replace('\\', '\')
}
if (-not $sdk) { $sdk = Join-Path $HOME 'dev-env/android-sdk' }
$tools = Get-ChildItem -LiteralPath (Join-Path $sdk 'build-tools') -Directory -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' } |
    Sort-Object -Property { [version]$_.Name } -Descending | Select-Object -First 1
if (-not $tools) { throw '未找到 Android SDK Build-Tools，请设置 ANDROID_HOME' }
$aapt = Join-Path $tools.FullName 'aapt'
$apksigner = Join-Path $tools.FullName 'apksigner'
if ([IO.Path]::DirectorySeparatorChar -eq '\') {
    $aapt += '.exe'
    $apksigner += '.bat'
}
$badging = & $aapt dump badging $apkPath
if ($LASTEXITCODE -ne 0) { throw "无法读取 APK 信息。请检查 $apkPath" }
$header = $badging | Select-Object -First 1
if ($header -cnotmatch "^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'") {
    throw "无法解析 APK 包名和版本。请检查 $apkPath"
}
if ($Matches[1] -cne $package -or $Matches[2] -cne $versionCode -or $Matches[3] -cne $versionName) {
    throw "APK 应为 $package v$versionName ($versionCode)，实际为 $($Matches[1]) v$($Matches[3]) ($($Matches[2]))。请重新编译。"
}

# 固定证书指纹见 keystore/README.md。签名不匹配时禁止覆盖发布包。
$expectedCert = '7cd44dadd2826276233d0bf67fbd9bab3d3759bd38d629d625448fb2137e06fc'
$signatures = & $apksigner verify --print-certs-pem $apkPath
if ($LASTEXITCODE -ne 0) { throw 'APK 签名验证失败' }
# Build-Tools 34 和 37 的签名者标签不同，直接对 PEM 中的 DER 证书计算指纹。
$certs = [regex]::Matches(($signatures -join "`n"), '(?m)^-----BEGIN CERTIFICATE-----\s+([A-Za-z0-9+/=\s]+)-----END CERTIFICATE-----$')
if ($certs.Count -ne 1) {
    throw "Build-Tools $($tools.Name) 应返回唯一签名证书，实际读取到 $($certs.Count) 个"
}
$der = [Convert]::FromBase64String($certs[0].Groups[1].Value)
$sha256 = [Security.Cryptography.SHA256]::Create()
try {
    $actualCert = [BitConverter]::ToString($sha256.ComputeHash($der)).Replace('-', '')
} finally {
    $sha256.Dispose()
}
if ($actualCert -ne $expectedCert) {
    throw 'APK 签名证书不匹配，请按 keystore/README.md 配置原签名后重新编译'
}
Write-Host "已验证 APK 包名、版本和签名。$package v$versionName ($versionCode)"
if ($VerifyOnly) { return }

$json.versionCode = [int]$versionCode
$json.versionName = $versionName
$json.apkUrl = $apkUrl
$json.mirrors = @(
    "https://ghproxy.net/$apkUrl",
    "https://gh-proxy.com/$apkUrl"
)

$text = $json | ConvertTo-Json -Depth 5
New-Item -ItemType Directory -Force -Path $releaseDir | Out-Null
Copy-Item -LiteralPath $apkPath -Destination $targetApk -Force
[System.IO.File]::WriteAllText($updatePath, $text, (New-Object System.Text.UTF8Encoding($false)))

Write-Host "已复制 APK：release\$fileName"
Write-Host "已更新 update.json：versionCode=$versionCode, versionName=$versionName"
Write-Host "提交并推送到 main 后，GitHub Actions 会自动创建 Release。"
