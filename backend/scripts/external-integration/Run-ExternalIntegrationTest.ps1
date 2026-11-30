# Independent external-service integration test runner (#72).
#
# Starts a throwaway environment, runs external_integration_test.py against it, and removes it again:
#   1) BTS MySQL only, from the existing isolated e2e compose file of ticket-fds-demo-ticketing
#      (container cdbts-e2e-bts-mysql, 127.0.0.1:3317, tmpfs, schema.sql). The Demo backend, Demo DB and Redis are NOT started.
#   2) ticket-fds-ai (real model bundle) with uvicorn
#   3) this repository's BTS backend with two service IDs, two scoped admin keys and AI enabled
#
# It never touches the Dev database (fairticket-mysql, 3306) or the Showcase environment.
# API keys are generated for this run only, kept in memory, and passed through environment variables.
# Nothing is written inside the repository; logs go to a temp folder.
# This file is ASCII on purpose (Windows PowerShell 5.1 reads scripts without BOM in the system code page).
param(
    [string]$DemoRepo = (Join-Path $PSScriptRoot '..\..\..\..\demo-ticketing'),
    [string]$AiRepo = (Join-Path $PSScriptRoot '..\..\..\..\ai'),
    [int]$BtsPort = 18082,
    [int]$AiPort = 18002,
    [int]$AiWaitSeconds = 120,
    [switch]$KeepEnvironment
)
$ErrorActionPreference = 'Stop'
$backend = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$compose = Join-Path (Resolve-Path $DemoRepo).Path 'e2e\compose.yaml'
$AiRepo = (Resolve-Path $AiRepo).Path
$aiPython = Join-Path $AiRepo '.venv\Scripts\python.exe'
if (-not (Test-Path $compose)) { throw "e2e compose file not found: $compose" }
if (-not (Test-Path $aiPython)) { throw "ticket-fds-ai virtualenv not found: $aiPython (create it and pip install -r requirements.txt)" }
if (-not (Test-Path (Join-Path $AiRepo 'models\behavior_model.joblib'))) { throw 'ticket-fds-ai model bundle not found (models\behavior_model.joblib)' }

$logs = Join-Path ([IO.Path]::GetTempPath()) ("bts-external-it-" + [guid]::NewGuid().ToString('N').Substring(0, 8))
New-Item -ItemType Directory -Force $logs | Out-Null

function New-TestKey([string]$prefix) {
    $bytes = New-Object byte[] 24
    [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
    $prefix + (-join ($bytes | ForEach-Object { $_.ToString('x2') }))
}
function Get-Sha256Hex([string]$value) {
    $sha = [Security.Cryptography.SHA256]::Create()
    -join ($sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($value)) | ForEach-Object { $_.ToString('x2') })
}
function Test-PortFree([int]$port) {
    -not (Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue)
}
function Wait-Http([string]$url, [int]$seconds) {
    $deadline = (Get-Date).AddSeconds($seconds)
    while ((Get-Date) -lt $deadline) {
        try { Invoke-WebRequest -UseBasicParsing -Uri $url -TimeoutSec 3 | Out-Null; return $true }
        catch { if ($_.Exception.Response) { return $true } }
        Start-Sleep -Seconds 2
    }
    return $false
}
function Start-Logged([string]$name, [string]$file, [string[]]$arguments, [string]$dir, [hashtable]$vars) {
    $saved = @{}
    foreach ($k in $vars.Keys) { $saved[$k] = [Environment]::GetEnvironmentVariable($k); [Environment]::SetEnvironmentVariable($k, $vars[$k]) }
    try {
        Start-Process -FilePath $file -ArgumentList $arguments -WorkingDirectory $dir -PassThru -WindowStyle Hidden `
            -RedirectStandardOutput (Join-Path $logs "$name.log") -RedirectStandardError (Join-Path $logs "$name.err.log")
    } finally {
        foreach ($k in $vars.Keys) { [Environment]::SetEnvironmentVariable($k, $saved[$k]) }
    }
}

# Refuse to run next to an existing e2e environment or on busy ports: this run must own what it later removes.
$ErrorActionPreference = 'Continue'
$existing = docker ps -a --filter 'name=cdbts-e2e-' --format '{{.Names}}' 2>$null
$dockerOk = ($LASTEXITCODE -eq 0)
$ErrorActionPreference = 'Stop'
if (-not $dockerOk) { throw 'Docker is not running.' }
if ($existing) { throw 'An e2e environment already exists (cdbts-e2e-* containers). Stop it first; this script will not reuse or remove it.' }
foreach ($port in @($BtsPort, $AiPort, 3317)) { if (-not (Test-PortFree $port)) { throw "Port $port is already in use." } }

$serviceA = 'it-svc-a'; $serviceB = 'it-svc-b'
$keyA = New-TestKey 'it-a-'; $keyB = New-TestKey 'it-b-'
$adminA = New-TestKey 'it-admin-a-'; $adminB = New-TestKey 'it-admin-b-'
$processes = @()
$exitCode = 1
try {
    $ErrorActionPreference = 'Continue'
    docker compose -f $compose up -d --wait bts-mysql
    $composeExit = $LASTEXITCODE
    $ErrorActionPreference = 'Stop'
    if ($composeExit -ne 0) { throw 'failed to start the isolated BTS MySQL container' }

    $processes += Start-Logged 'ai' $aiPython @('-m', 'uvicorn', 'app.main:app', '--host', '127.0.0.1', '--port', "$AiPort") $AiRepo @{}
    if (-not (Wait-Http "http://127.0.0.1:$AiPort/health" 120)) { throw "ticket-fds-ai did not start. See $logs\ai.err.log" }
    $health = Invoke-RestMethod -Uri "http://127.0.0.1:$AiPort/health" -TimeoutSec 5
    Write-Output "AI model: $($health.modelVersion), threshold $($health.anomalyThreshold)"

    $btsEnv = @{
        SERVER_PORT = "$BtsPort"
        DB_URL = 'jdbc:mysql://127.0.0.1:3317/fairticket_db?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&characterEncoding=UTF-8'
        DB_USERNAME = 'bts_e2e'; DB_PASSWORD = 'bts-e2e-only'; JPA_SHOW_SQL = 'false'
        BTS_API_KEY_HASHES = ('{"' + $serviceA + '":"' + (Get-Sha256Hex $keyA) + '","' + $serviceB + '":"' + (Get-Sha256Hex $keyB) + '"}')
        BTS_ADMIN_API_KEYS = ('[{"hash":"' + (Get-Sha256Hex $adminA) + '","allServices":false,"services":["' + $serviceA + '"]},' +
            '{"hash":"' + (Get-Sha256Hex $adminB) + '","allServices":false,"services":["' + $serviceB + '"]}]')
        AI_ENABLED = 'true'; AI_BASE_URL = "http://127.0.0.1:$AiPort"; AI_POLL_MS = '5000'
    }
    $processes += Start-Logged 'bts' (Join-Path $backend 'gradlew.bat') @('bootRun', '--console=plain') $backend $btsEnv
    if (-not (Wait-Http "http://127.0.0.1:$BtsPort/api/v1/users" 300)) { throw "BTS did not start. See $logs\bts.log" }

    $testEnv = @{
        BTS_BASE_URL = "http://127.0.0.1:$BtsPort"; IT_AI_WAIT_SECONDS = "$AiWaitSeconds"; PYTHONIOENCODING = 'utf-8'
        IT_SERVICE_A_ID = $serviceA; IT_SERVICE_A_KEY = $keyA; IT_ADMIN_A_KEY = $adminA
        IT_SERVICE_B_ID = $serviceB; IT_SERVICE_B_KEY = $keyB; IT_ADMIN_B_KEY = $adminB
    }
    $saved = @{}
    foreach ($k in $testEnv.Keys) { $saved[$k] = [Environment]::GetEnvironmentVariable($k); [Environment]::SetEnvironmentVariable($k, $testEnv[$k]) }
    try {
        & python (Join-Path $PSScriptRoot 'external_integration_test.py')
        $exitCode = $LASTEXITCODE
    } finally {
        foreach ($k in $testEnv.Keys) { [Environment]::SetEnvironmentVariable($k, $saved[$k]) }
    }
} finally {
    if ($KeepEnvironment) {
        Write-Output "Environment kept (-KeepEnvironment). Logs: $logs. Stop the processes and run 'docker compose -f $compose down' yourself."
    } else {
        foreach ($p in $processes) { if ($p) { & taskkill.exe /PID $p.Id /T /F 2>$null | Out-Null } }
        $ErrorActionPreference = 'Continue'
        docker compose -f $compose down
        Write-Output "Environment removed. Logs: $logs"
    }
}
exit $exitCode
