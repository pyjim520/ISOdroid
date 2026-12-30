$ErrorActionPreference = 'Stop'

$source = Join-Path (Split-Path -Parent $PSScriptRoot) 'build-release.ps1'
$tokens = $null
$parseErrors = $null
$ast = [System.Management.Automation.Language.Parser]::ParseFile($source, [ref]$tokens, [ref]$parseErrors)
if ($parseErrors.Count) { throw ($parseErrors | Out-String) }

# 仅执行实际脚本的 JDK 候选赋值，不读取签名、不构建、不修改环境变量。
$assignment = $ast.Find({
    param($node)
    $node -is [System.Management.Automation.Language.AssignmentStatementAst] -and
        $node.Left.Extent.Text -eq '$jdkCandidates'
}, $true)
if (-not $assignment) { throw 'JDK candidate assignment not found' }
$selection = [scriptblock]::Create($assignment.Extent.Text)

function Test-JdkSelection([string[]]$AvailableJdks) {
    function Join-Path([string]$Path, [string]$ChildPath) {
        return "$Path/$ChildPath"
    }
    function Test-Path([Parameter(ValueFromPipeline = $true)][string]$LiteralPath, [string]$Path) {
        $target = if ($LiteralPath) { $LiteralPath } else { $Path }
        $normalized = $target -replace '\\', '/'
        $allowed = @($AvailableJdks | Where-Object { $_ } | ForEach-Object { ("$($_)" -replace '\\', '/') + '/bin/javac.exe' })
        return ($normalized -in $allowed)
    }

    . $selection
    if ($jdkCandidates -isnot [array]) { throw 'JDK candidates must remain an array' }
    $expectedCount = $AvailableJdks.Count
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin/javac.exe'))) { $expectedCount++ }
    if ($jdkCandidates.Count -ne $expectedCount) { throw 'Wrong JDK candidate count' }
    if ($AvailableJdks.Count -gt 0 -and $jdkCandidates[0] -ne $AvailableJdks[0]) {
        throw 'The first JDK must be a full path, not its first character'
    }
    Write-Output "PASS JDK selection: $($AvailableJdks.Count) candidates"
}

Test-JdkSelection @('C:\Program Files\Android\Android Studio\jbr')
Test-JdkSelection @()
Test-JdkSelection @(
    'C:\Program Files\Eclipse Adoptium\jdk-21.0.12.101-hotspot',
    'C:\Program Files\Android\Android Studio\jbr'
)

# 校验 aapt 不可用时的版本名兜底逻辑：Dev 模式工作区 dirty 时兜底名必须带 -dirty。
$fallback = $ast.Find({
    param($node)
    $node -is [System.Management.Automation.Language.IfStatementAst] -and
        $node.Extent.Text -match '\$actualName\s*=\s*"\$BaseVersion-dev\.\$gitSha'
}, $true)
if (-not $fallback) { throw 'Fallback versionName assignment not found' }
$fallbackBlock = [scriptblock]::Create($fallback.Extent.Text)

function Test-DirtyFallback([bool]$Dirty, [string]$ExpectedName) {
    $cleanName = ''
    $actualName = ''
    $BaseVersion = '1.3.0'
    $gitSha = 'abc1234'
    $gitDirty = $Dirty
    . $fallbackBlock
    if ($actualName -ne $ExpectedName) {
        throw "Wrong fallback versionName for dirty=${Dirty}: got '$actualName', expected '$ExpectedName'"
    }
    Write-Output "PASS fallback versionName: dirty=$Dirty -> $actualName"
}

Test-DirtyFallback $true '1.3.0-dev.abc1234-dirty'
Test-DirtyFallback $false '1.3.0-dev.abc1234'
