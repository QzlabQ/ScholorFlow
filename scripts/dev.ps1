$ErrorActionPreference = 'Stop'

$scriptPath = Join-Path $PSScriptRoot 'dev_env.py'
$pythonLauncher = Get-Command py -ErrorAction SilentlyContinue

if ($pythonLauncher -and -not $env:VIRTUAL_ENV) {
    & $pythonLauncher.Source -3 $scriptPath @args
    exit $LASTEXITCODE
}

$python = Get-Command python -ErrorAction SilentlyContinue
if (-not $python) {
    $python = Get-Command python3 -ErrorAction SilentlyContinue
}
if (-not $python) {
    Write-Error 'Python 3.10 or newer is required.'
    exit 1
}

& $python.Source $scriptPath @args
exit $LASTEXITCODE
