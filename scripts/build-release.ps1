<#
.SYNOPSIS
    构建 ISOdroid release APK 并校验版本号与签名证书。

.PARAMETER Mode
    Dev（默认）：开发版，版本名默认形如 1.3.0-dev.<短哈希>（未提交改动追加 -dirty）。
    Beta：预览版，需配合 -VersionName 指定，例如 1.3.0-beta.1。
    Release：正式版，需配合 -VersionName 指定纯语义版本号（例如 1.3.0），
             要求工作区干净、存在 tag v<VersionName> 且指向当前 HEAD。

.PARAMETER VersionName
    显式版本名（可带 v 前缀，打包进 APK 的版本名不带 v）。Dev 模式留空则自动生成。

.PARAMETER VersionCode
    显式整数版本号。默认 1000 + git 提交总数，始终大于历史内部构建号。

.PARAMETER BaseVersion
    未指定 VersionName 时的基准版本号，默认 1.3.0。

.PARAMETER SkipClean
    跳过 clean，做增量构建。

.EXAMPLE
    .\scripts\build-release.ps1 -SkipClean
    .\scripts\build-release.ps1 -Mode Beta -VersionName 1.3.0-beta.1
    .\scripts\build-release.ps1 -Mode Release -VersionName 1.3.0
#>
[CmdletBinding()]
param(
    [ValidateSet('Dev', 'Beta', 'Release')]
    [string]$Mode = 'Dev',
    [string]$VersionName = "",
    [int]$VersionCode = 0,
    [string]$BaseVersion = '1.3.0',
    [switch]$SkipClean
)

$ErrorActionPreference = 'Stop'

$root      = Split-Path -Parent $PSScriptRoot
$envFile   = Join-Path $root 'keystore\signing.env'
$distDir   = Join-Path $root 'dist'
$apkSrc    = Join-Path $root 'app\build\outputs\apk\release\app-release.apk'
$stateFile = Join-Path $distDir 'last-build.json'

if (-not (Test-Path $envFile)) {
    throw "找不到签名凭据: $envFile`n请先创建密钥，见 scripts/README.md"
}
if (-not (Test-Path (Join-Path $root 'local.properties'))) {
    throw "缺少 local.properties（需包含 sdk.dir=...）"
}

# ---------- Git 状态与版本推导 ----------
Push-Location $root
try {
    $gitSha = (git rev-parse --short HEAD).Trim()
    if (-not $gitSha) { throw '无法读取 git commit 短哈希' }
    $gitStatus = git status --porcelain
    $gitDirty = ($null -ne $gitStatus -and $gitStatus.Count -gt 0 -and ($gitStatus | Where-Object { $_ }).Count -gt 0)
    $commitCount = [int]((git rev-list --count HEAD).Trim())
} finally {
    Pop-Location
}

if ($VersionCode -le 0) { $VersionCode = 1000 + $commitCount }
$cleanName = $VersionName.Trim().TrimStart('v')

switch ($Mode) {
    'Dev' { }
    'Beta' {
        if (-not $cleanName -or $cleanName -notmatch '^\d+\.\d+\.\d+-[0-9A-Za-z.\-]+$') {
            throw "Beta 模式要求 -VersionName 形如 1.3.0-beta.1（当前: '$cleanName'）"
        }
    }
    'Release' {
        if ($cleanName -notmatch '^\d+\.\d+\.\d+$') {
            throw "Release 模式要求 -VersionName 形如 1.3.0（当前: '$cleanName'）"
        }
        if ($gitDirty) {
            throw 'Release 构建要求工作区干净（存在未提交改动），请先提交或暂存改动。'
        }
        $tag = "v$cleanName"
        Push-Location $root
        try {
            git rev-parse -q --verify "refs/tags/$tag" 2>$null | Out-Null
            if ($LASTEXITCODE -ne 0) {
                throw "Release 构建要求存在本地 tag $tag（尚未创建该 tag）"
            }
            $tagCommit = (git rev-list -n 1 $tag).Trim()
            $headCommit = (git rev-parse HEAD).Trim()
            if ($tagCommit -ne $headCommit) {
                throw "Tag $tag 指向 $tagCommit，与当前 HEAD $headCommit 不一致"
            }
        } finally {
            Pop-Location
        }
    }
}

# ---------- JDK ----------
$jdkCandidates = @(
    @(
        'C:\Program Files\Eclipse Adoptium\jdk-21.0.12.101-hotspot',
        'C:\Program Files\Android\Android Studio\jbr',
        $env:JAVA_HOME
    ) | Where-Object { $_ -and (Test-Path (Join-Path $_ 'bin/javac.exe')) }
)

if (-not $jdkCandidates) {
    $onPath = Get-Command javac -ErrorAction SilentlyContinue
    if ($onPath) { $env:JAVA_HOME = Split-Path (Split-Path $onPath.Source -Parent) -Parent }
}
if ($jdkCandidates) { $env:JAVA_HOME = $jdkCandidates[0] }
if (-not $env:JAVA_HOME -or -not (Test-Path (Join-Path $env:JAVA_HOME 'bin/javac.exe'))) {
    throw "找不到可用的 JDK 17+（需要 javac），请设置 JAVA_HOME"
}
Write-Host "JDK      : $env:JAVA_HOME" -ForegroundColor Cyan

# ---------- Android SDK ----------
$localProps = Get-Content (Join-Path $root 'local.properties')
$sdkLine = $localProps | Where-Object { $_ -match '^sdk\.dir=' } | Select-Object -First 1
if ($sdkLine) {
    $env:ANDROID_HOME = ($sdkLine -replace '^sdk\.dir=', '' -replace '\\:', ':' -replace '\\\\', '\')
}
if (-not $env:ANDROID_HOME) { throw "无法确定 Android SDK 路径（缺少 local.properties 的 sdk.dir）" }
Write-Host "SDK      : $env:ANDROID_HOME" -ForegroundColor Cyan

$buildToolsDir = Get-ChildItem (Join-Path $env:ANDROID_HOME 'build-tools') -Directory -ErrorAction SilentlyContinue |
    Sort-Object Name -Descending | Select-Object -First 1 -ExpandProperty FullName
$aapt = if ($buildToolsDir) { Join-Path $buildToolsDir 'aapt.exe' } else { $null }
$apksigner = if ($buildToolsDir) { Join-Path $buildToolsDir 'apksigner.bat' } else { $null }

# ---------- 签名凭据 ----------
Get-Content $envFile | ForEach-Object {
    if ($_ -match '^\s*([A-Z_]+)\s*=\s*(.+?)\s*$') {
        Set-Item -Path "Env:$($Matches[1])" -Value $Matches[2]
    }
}
foreach ($k in 'KEYSTORE_FILE','KEYSTORE_PASSWORD','KEY_ALIAS','KEY_PASSWORD') {
    if (-not (Get-Item "Env:$k" -ErrorAction SilentlyContinue)) { throw "signing.env 缺少 $k" }
}

$env:VERSION_NAME = ""
$env:VERSION_CODE = "$VersionCode"
Write-Host "模式     : $Mode"
if ($cleanName) { Write-Host "请求版本 : $cleanName" -ForegroundColor Cyan }
Write-Host "请求代码 : $VersionCode" -ForegroundColor Cyan
Write-Host ""

# ---------- 构建 ----------
New-Item -ItemType Directory -Force -Path $distDir | Out-Null
$gradleLog = Join-Path $distDir 'build.log'

Push-Location $root
try {
    $gradleArgs = @()
    if (-not $SkipClean) { $gradleArgs += 'clean' }
    $gradleArgs += 'assembleRelease'
    if ($cleanName) { $gradleArgs += "-PversionName=$cleanName" }
    $gradleArgs += "-PbaseVersion=$BaseVersion"
    $gradleArgs += "-PversionCode=$VersionCode"
    $gradleArgs += '--console=plain'

    Write-Host "执行: gradlew $($gradleArgs -join ' ')" -ForegroundColor DarkGray
    Write-Host ""

    & .\gradlew.bat @gradleArgs 2>&1 | Tee-Object -FilePath $gradleLog | ForEach-Object { Write-Host $_ }
    $rc = $LASTEXITCODE

    if ($rc -ne 0) {
        Write-Host ""
        Write-Host "Gradle 失败（退出码 $rc）。输出尾部：" -ForegroundColor Red
        Get-Content $gradleLog -ErrorAction SilentlyContinue |
            Select-Object -Last 30 | ForEach-Object { Write-Host "  $_" -ForegroundColor DarkRed }
        Write-Host ""
        Write-Host "完整日志: $gradleLog" -ForegroundColor Yellow
        throw "Gradle 构建失败（退出码 $rc）"
    }
} finally {
    Pop-Location
}

if (-not (Test-Path $apkSrc)) { throw "构建成功但找不到产物: $apkSrc" }

$actualCode = $VersionCode
$actualName = $cleanName
if (-not $actualName) { $actualName = "$BaseVersion-dev.$gitSha" + $(if ($gitDirty) { '-dirty' } else { '' }) }
if ($aapt -and (Test-Path $aapt)) {
    $badging = & $aapt dump badging $apkSrc | Select-Object -First 1
    if ($badging -match "versionCode='([^']+)'") { $actualCode = [int]$Matches[1] }
    if ($badging -match "versionName='([^']+)'") { $actualName = $Matches[1] }
}
if ($Mode -eq 'Dev' -and -not $VersionName -and $gitDirty -and -not $actualName.EndsWith('-dirty')) {
    throw "工作区有未提交改动但构建出的版本名未标记 -dirty: $actualName"
}

$apkName = "ISOdroid-$actualName.apk"
$apkDst  = Join-Path $distDir $apkName
Copy-Item $apkSrc $apkDst -Force

$certSha256 = ''
if ($apksigner -and (Test-Path $apksigner)) {
    $certOut = & $apksigner verify --print-certs $apkDst 2>&1 | Out-String
    if ($certOut -match 'SHA-256 digest:\s*([0-9a-fA-F]+)') {
        $certSha256 = ($Matches[1] -replace ':', '').ToUpperInvariant()
    } else {
        throw "APK 签名校验失败或证书指纹缺失：$certOut"
    }
}

$hash = (Get-FileHash $apkDst -Algorithm SHA256).Hash
$size = (Get-Item $apkDst).Length

@{
    versionName = $actualName
    versionCode = $actualCode
    gitSha      = $gitSha
    apk         = $apkName
    sha256      = $hash
    certSha256  = $certSha256
    builtAt     = (Get-Date).ToString('s')
} | ConvertTo-Json | Set-Content $stateFile -Encoding UTF8

Write-Host ""
Write-Host "构建完成" -ForegroundColor Green
Write-Host "  产物       : $apkDst"
Write-Host "  版本       : $actualName ($actualCode)"
Write-Host "  大小       : $size bytes"
Write-Host "  APK SHA256 : $hash"
Write-Host "  证书 SHA256: $certSha256"
Write-Host ""
Write-Host "安装：" -ForegroundColor Yellow
Write-Host "  adb install -r `"$apkDst`""
