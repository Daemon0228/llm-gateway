param(
    [Parameter(Mandatory)][string]$HarnessRepo,
    [string]$Python = 'python',
    [switch]$FullVerify
)

$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path -LiteralPath $HarnessRepo).Path
$pythonPath = (Get-Command $Python).Source
$root = (Resolve-Path "$PSScriptRoot/../..").Path
$relativeRun = "work/m6-harness-$([guid]::NewGuid().ToString('N').Substring(0,8))"
$run = Join-Path $root $relativeRun
New-Item -ItemType Directory -Path $run | Out-Null

git -c core.autocrlf=false -C $repo archive --format=zip --output="$run/source.zip" e3ccd01
if ($LASTEXITCODE) { throw 'Harness revision e3ccd01 is required' }
Expand-Archive -LiteralPath "$run/source.zip" -DestinationPath "$run/harness"
git -C $root apply --directory="$relativeRun/harness" "$PSScriptRoot/gateway.patch"
if ($LASTEXITCODE) { throw 'Could not apply the Harness adapter' }

$environment = @{
    M6_HARNESS_DIR = "$run/harness"
    M6_PYTHON = $pythonPath
    EVAL_WS_ROOT = "$run/eval-workspaces"
    ENCRYPTION_KEY = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
    M6_UPSTREAM_KEY = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(24))
}
if ($FullVerify) {
    $environment.JWT_SECRET = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
    $environment.M1_TEST_UPSTREAM_API_KEY = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(24))
    $mavenArguments = @('-B', '-ntp', 'verify', '-Dit.test=IT*,*IT,*ITCase,HarnessGatewayCheck',
        '-Dfailsafe.failIfNoSpecifiedTests=false')
} else {
    $mavenArguments = @('-B', '-ntp', '-pl', 'gateway', 'test-compile', 'failsafe:integration-test',
        'failsafe:verify', '-Dit.test=HarnessGatewayCheck')
}
$previous = @{}
foreach ($name in $environment.Keys) {
    $previous[$name] = [Environment]::GetEnvironmentVariable($name)
}

Write-Output "M6_EVAL_ROOT $run"
Push-Location $root
try {
    foreach ($name in $environment.Keys) {
        [Environment]::SetEnvironmentVariable($name, $environment[$name])
    }
    mvn @mavenArguments
    if ($LASTEXITCODE) { throw 'Harness integration verification failed' }
} finally {
    foreach ($name in $previous.Keys) {
        if ($null -eq $previous[$name]) {
            Remove-Item -LiteralPath "Env:$name" -ErrorAction SilentlyContinue
        } else {
            [Environment]::SetEnvironmentVariable($name, $previous[$name])
        }
    }
    Pop-Location
}
