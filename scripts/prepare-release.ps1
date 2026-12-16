param(
    [string]$Root = (Split-Path -Parent $PSScriptRoot)
)

$gradlePath = Join-Path $Root "app\build.gradle.kts"
$updatePath = Join-Path $Root "update.json"
$apkPath = Join-Path $Root "app\build\outputs\apk\debug\app-debug.apk"

if (-not (Test-Path $gradlePath)) { throw "找不到 $gradlePath" }
if (-not (Test-Path $updatePath)) { throw "找不到 $updatePath" }
if (-not (Test-Path $apkPath)) {
    throw "APK 不存在，请先编译：./gradlew assembleDebug（或 Gradle 的 assembleDebug）"
}

$gradle = Get-Content $gradlePath -Raw -Encoding UTF8
$versionName = [regex]::Match($gradle, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
$versionCode = [regex]::Match($gradle, 'versionCode\s*=\s*(\d+)').Groups[1].Value
if (-not $versionName -or -not $versionCode) {
    throw "未能从 build.gradle.kts 读取 versionName / versionCode"
}

$releaseDir = Join-Path $Root "release"
New-Item -ItemType Directory -Force $releaseDir | Out-Null
$fileName = "Translator_android-v$versionName-debug.apk"
$targetApk = Join-Path $releaseDir $fileName
Copy-Item $apkPath $targetApk -Force

$apkUrl = "https://github.com/rommel-jz/Translator_android/releases/download/v$versionName/$fileName"
$json = Get-Content $updatePath -Raw -Encoding UTF8 | ConvertFrom-Json
$json.versionCode = [int]$versionCode
$json.versionName = $versionName
$json.apkUrl = $apkUrl
$json.mirrors = @(
    "https://ghproxy.net/$apkUrl",
    "https://gh-proxy.com/$apkUrl"
)

$text = $json | ConvertTo-Json -Depth 5
[System.IO.File]::WriteAllText($updatePath, $text, (New-Object System.Text.UTF8Encoding($false)))

Write-Host "已复制 APK：release\$fileName"
Write-Host "已更新 update.json：versionCode=$versionCode, versionName=$versionName"
Write-Host "提交并推送到 main 后，GitHub Actions 会自动创建 Release。"
