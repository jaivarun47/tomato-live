param(
    [Parameter(Mandatory)]
    [ValidateSet('smoke', 'g2', 'evaluation')]
    [string]$Profile,
    [string]$Report,
    [string]$PythonExe = 'py',
    [string]$DockerContext = 'desktop-linux',
    [string[]]$SimulatorOptions = @()
)

$ErrorActionPreference = 'Stop'
$project = 'tomato-phase9-' + [Guid]::NewGuid().ToString('N').Substring(0, 12)
$compose = @('--context', $DockerContext, 'compose', '--env-file', '.env.example', '--project-name', $project,
    '-f', 'compose.yaml', '-f', 'tools/load/compose.phase9.yaml')
if (-not $Report) { $Report = "target/phase9/$Profile" }
[string[]]$pythonArgs = if ($PythonExe -eq 'py') { '-3', '-B' } else { '-B' }
$port = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
$port.Start()
try { $env:TOMATO_PORT = [string]$port.LocalEndpoint.Port }
finally { $port.Stop() }
$generator = [Security.Cryptography.RandomNumberGenerator]::Create()
try {
    $jwt = New-Object byte[] 32
    $generator.GetBytes($jwt)
    $env:TOMATO_AUTH_JWT_SECRET_BASE64 = [Convert]::ToBase64String($jwt)
} finally {
    $generator.Dispose()
}
$env:POSTGRES_PASSWORD = [Guid]::NewGuid().ToString('N')
$env:PHASE9_WEBHOOK_SECRET = [Guid]::NewGuid().ToString('N')
$env:TOMATO_PAYMENT_WEBHOOK_SECRET = $env:PHASE9_WEBHOOK_SECRET
$env:TOMATO_EVAL_ENABLED = 'true'
$env:TOMATO_SUPPORT_AI_ENABLED = 'false'
$env:TOMATO_SUPPORT_AI_API_KEY = ''
$env:TOMATO_SUPPORT_AI_BASE_URL = ''
$env:TOMATO_SUPPORT_AI_MODEL = ''
$env:TOMATO_PAYMENT_WEBHOOK_TOLERANCE_SECONDS = '300'
$env:TOMATO_RIDER_HEARTBEAT_TIMEOUT_SECONDS = '60'
$env:TOMATO_DISPATCH_RADIUS_METERS = '3000'
$env:TOMATO_DISPATCH_OFFER_SECONDS = '30'
$env:TOMATO_DISPATCH_RETRY_MILLIS = '1000'
$env:TOMATO_DISPATCH_POLL_MILLIS = '250'
$env:TOMATO_DISPATCH_BATCH_SIZE = '32'
$env:TOMATO_TRACKING_ETA_SPEED_KMH = '20'
$env:TOMATO_TRACKING_LAST_KNOWN_RETENTION_SECONDS = '86400'
$env:TOMATO_TRACKING_POLL_MILLIS = '1000'
$env:TOMATO_TRACKING_KEEPALIVE_SECONDS = '10'
$env:TOMATO_TRACKING_LIFETIME_SECONDS = '300'
$env:TOMATO_TRACKING_MAX_CONNECTIONS = '512'

Push-Location (Join-Path $PSScriptRoot '../..')
try {
    $revision = git rev-parse --short HEAD
    if ($LASTEXITCODE -ne 0) { throw 'Could not determine the repository revision.' }
    $pythonVersion = & $PythonExe @pythonArgs --version
    if ($LASTEXITCODE -ne 0) { throw 'Python 3.11+ is required. Supply its executable with -PythonExe.' }
    Write-Output "$project on loopback port $env:TOMATO_PORT, $pythonVersion, revision $revision"
    docker @compose up --build --detach --wait --wait-timeout 90
    if ($LASTEXITCODE -ne 0) { throw 'Disposable Compose project failed the startup check.' }
    & $PythonExe @pythonArgs tools/load/simulator.py $Profile --base-url "http://127.0.0.1:$env:TOMATO_PORT" `
        --compose-project $project --docker-context $DockerContext --revision $revision --report $Report @SimulatorOptions
    if ($LASTEXITCODE -ne 0) { throw "Profile $Profile failed. Check the report at $Report." }
} finally {
    docker @compose down --volumes
    $cleanupExit = $LASTEXITCODE
    Pop-Location
    if ($cleanupExit -ne 0) { throw "Could not clean up the dedicated project $project." }
}
