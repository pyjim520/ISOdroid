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
    function Test-Path([string]$Path) {
        $Path -in @($AvailableJdks | ForEach-Object { Join-Path $_ 'bin\javac.exe' })
    }

    . $selection
    if ($jdkCandidates -isnot [array]) { throw 'JDK candidates must remain an array' }
    $expectedCount = $AvailableJdks.Count
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\javac.exe'))) { $expectedCount++ }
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
