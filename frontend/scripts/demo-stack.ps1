param([switch] $Qualify, [switch] $Simulator)

$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$docker = Get-Command docker -ErrorAction SilentlyContinue
$dockerPath = if ($docker) { $docker.Source } else { "$env:ProgramFiles\Docker\Docker\resources\bin\docker.exe" }
if (-not (Test-Path -LiteralPath $dockerPath)) { throw 'Install and start Docker Desktop before running the demo.' }

function New-DemoSecret {
    $random = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $bytes = New-Object byte[] 32
        $random.GetBytes($bytes)
        [Convert]::ToBase64String($bytes)
    } finally { $random.Dispose() }
}
function Get-FreeLoopbackPort {
    $listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, 0)
    try {
        $listener.Start()
        $listener.LocalEndpoint.Port
    } finally { $listener.Stop() }
}

$project = 'tomato-phase10-' + [Guid]::NewGuid().ToString('N').Substring(0, 12)
$env:POSTGRES_PASSWORD = New-DemoSecret
$env:TOMATO_AUTH_JWT_SECRET_BASE64 = New-DemoSecret
$env:TOMATO_PAYMENT_WEBHOOK_SECRET = New-DemoSecret
$env:TOMATO_EVAL_ENABLED = 'true'
$env:TOMATO_DEMO_ENABLED = 'true'
$env:TOMATO_DEMO_ADMISSION_ENABLED = 'true'
$env:TOMATO_DEMO_SIMULATOR_ENABLED = if ($Qualify -or $Simulator) { 'true' } else { 'false' }
$env:TOMATO_DEMO_ADMISSION_CODE = New-DemoSecret
$env:TOMATO_DEMO_JWT_SECRET_BASE64 = New-DemoSecret
$env:TOMATO_DEMO_PAYMENT_SECRET = New-DemoSecret
$env:TOMATO_DEMO_SESSION_SECONDS = '3600'
$env:TOMATO_DEMO_MAX_ACTIVE_SESSIONS = if ($Qualify) { '7' } else { '4' }
$env:TOMATO_SUPPORT_AI_ENABLED = 'false'
$env:TOMATO_SUPPORT_AI_BASE_URL = ''
$env:TOMATO_SUPPORT_AI_API_KEY = ''
$env:TOMATO_SUPPORT_AI_MODEL = ''
$env:TOMATO_PORT = [string](Get-FreeLoopbackPort)
do { $env:PHASE10_FRONTEND_PORT = [string](Get-FreeLoopbackPort) } while ($env:PHASE10_FRONTEND_PORT -eq $env:TOMATO_PORT)
$env:TOMATO_BACKEND_URL = 'http://127.0.0.1:' + $env:TOMATO_PORT
$env:PHASE10_SCREENSHOT_DIR = Join-Path $repo 'target/phase10.2c'
$compose = @('--context', 'desktop-linux', 'compose', '--env-file', (Join-Path $repo '.env.example'),
    '-f', (Join-Path $repo 'compose.yaml'), '-p', $project)

Push-Location $repo
try {
    if ($Qualify) {
        Push-Location frontend
        try {
            npm.cmd run build
            if ($LASTEXITCODE) { throw 'Production frontend build failed.' }
        } finally { Pop-Location }
    }
    & $dockerPath @compose up --detach --build --wait
    if ($LASTEXITCODE) { throw 'The disposable demo backend failed to start.' }
    if ($Qualify) {
        # Only the legacy regression needs a private CLI admin. The scoped browser test starts with the invitation.
        $adminOutput = @(& $dockerPath @compose run --rm --no-deps -T app issue-admin)
        if ($LASTEXITCODE) { throw 'The private admin CLI failed.' }
        $json = $adminOutput | Where-Object { $_ -match '^\s*\{.*"token"\s*:' } | Select-Object -Last 1
        if (-not $json) { throw 'The private admin CLI returned no credentials.' }
        $env:PHASE10_ADMIN_TOKEN = ($json | ConvertFrom-Json).token
        $adminOutput = $json = $null
        $specification = Invoke-RestMethod ($env:TOMATO_BACKEND_URL + '/v3/api-docs')
        $paths = $specification.paths.PSObject.Properties.Name
        $required = @('/api/eval/actors', '/api/orders', '/api/orders/{id}', '/api/orders/{id}/status',
            '/api/orders/{id}/track', '/api/riders/{id}/location', '/api/riders/{id}/offers',
            '/api/riders/{id}/offers/{offerId}/accept', '/api/payments/webhook', '/api/support/ask',
            '/api/demo/sessions', '/api/demo/actors', '/api/demo/admin/orders', '/api/demo/orders/{id}/payments/simulate',
            '/api/demo/orders/{id}/track', '/api/demo/support/ask', '/api/demo/admin/inference',
            '/api/demo/simulations', '/api/demo/simulations/{id}', '/api/demo/simulations/{id}/cancel')
        foreach ($path in $required) {
            if ($path -notin $paths) { throw "OpenAPI is missing $path." }
        }
        Write-Host "OpenAPI advertises all $($required.Count) demo paths."
        Push-Location frontend
        try {
            npm.cmd run test:e2e
            if ($LASTEXITCODE) { throw 'Browser qualification failed.' }
        } finally { Pop-Location }
    } else {
        Write-Host "Frontend opens at http://127.0.0.1:$env:PHASE10_FRONTEND_PORT."
        Write-Host 'Share the invitation privately with the evaluator. Exit this shell to stop the demo.'
        $start = [System.Diagnostics.ProcessStartInfo]::new()
        $start.FileName = (Get-Command node.exe).Source
        $start.Arguments = 'node_modules/vite/bin/vite.js --host 127.0.0.1 --strictPort --port ' + $env:PHASE10_FRONTEND_PORT
        $start.WorkingDirectory = Join-Path $repo 'frontend'
        $start.UseShellExecute = $false
        $start.CreateNoWindow = $true
        foreach ($name in @('TOMATO_AUTH_JWT_SECRET_BASE64', 'TOMATO_PAYMENT_WEBHOOK_SECRET', 'POSTGRES_PASSWORD', 'PHASE10_ADMIN_TOKEN',
            'TOMATO_DEMO_ADMISSION_CODE', 'TOMATO_DEMO_JWT_SECRET_BASE64', 'TOMATO_DEMO_PAYMENT_SECRET')) {
            $start.EnvironmentVariables.Remove($name)
        }
        $vite = [System.Diagnostics.Process]::Start($start)
        try {
            powershell.exe -NoProfile -ExecutionPolicy Bypass -NoExit
        } finally {
            if (-not $vite.HasExited) { $vite.Kill(); $vite.WaitForExit() }
            $vite.Dispose()
        }
    }
} finally {
    & $dockerPath @compose down --volumes --rmi local
    Pop-Location
}
