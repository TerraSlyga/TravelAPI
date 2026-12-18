<#
.SYNOPSIS
  Runs TravelAPI k6 performance tests while streaming real-time metrics
  (avg, p95, p99, native histograms, counters, rates, and stage/phase tags)
  to the local Prometheus + Grafana stack via Prometheus Remote Write.

.EXAMPLE
  .\tests\performance-tests\run-with-monitoring.ps1 -Test smoke
  .\tests\performance-tests\run-with-monitoring.ps1 -Test load
  .\tests\performance-tests\run-with-monitoring.ps1 -Test stress
  .\tests\performance-tests\run-with-monitoring.ps1 -Test spike
  .\tests\performance-tests\run-with-monitoring.ps1 -Test endurance
#>

param(
  [ValidateSet(
    'smoke',
    'load',
    'stress',
    'spike',
    'endurance',
    'crud',
    'location-management',
    'read-heavy',
    'write-heavy',
    'realistic-user-journey',
    'validation'
  )]
  [string]$Test = 'load',

  [string]$BaseUrl = $(if ($env:BASE_URL) { $env:BASE_URL } else { 'http://127.0.0.1:4567' }),
  [string]$PrometheusWriteUrl = $(if ($env:K6_PROMETHEUS_RW_SERVER_URL) { $env:K6_PROMETHEUS_RW_SERVER_URL } else { 'http://127.0.0.1:9090/api/v1/write' }),
  [string]$TestId = '',
  [string[]]$ExtraArgs = @()
)

$ErrorActionPreference = 'Stop'

$ScriptMap = @{
  'smoke'                  = 'smoke-test.js'
  'load'                   = 'load-test.js'
  'stress'                 = 'stress-test.js'
  'spike'                  = 'spike-test.js'
  'endurance'              = 'endurance-test.js'
  'crud'                   = 'crud-load-test.js'
  'location-management'    = 'location-management-load-test.js'
  'read-heavy'             = 'read-heavy-load-test.js'
  'write-heavy'            = 'write-heavy-load-test.js'
  'realistic-user-journey' = 'realistic-user-journey-test.js'
  'validation'             = 'validation-load-test.js'
}

$ScriptFile = Join-Path $PSScriptRoot $ScriptMap[$Test]
if (-not (Test-Path $ScriptFile)) {
  throw "k6 test script not found: $ScriptFile"
}

if ([string]::IsNullOrWhiteSpace($TestId)) {
  $Timestamp = Get-Date -Format 'yyyyMMdd-HHmmss'
  $TestId = "travelapi-$Test-$Timestamp"
}

$ResultsDir = Join-Path $PSScriptRoot '..\..\k6-results'
New-Item -ItemType Directory -Force -Path $ResultsDir | Out-Null
$SummaryPath = Join-Path $ResultsDir "$TestId-summary.json"

# Configure k6 Prometheus Remote Write streaming (avg, p(95), p(99) + native histograms)
$env:K6_PROMETHEUS_RW_SERVER_URL = $PrometheusWriteUrl
$env:K6_PROMETHEUS_RW_TREND_STATS = 'avg,min,med,max,p(90),p(95),p(99)'
$env:K6_PROMETHEUS_RW_TREND_AS_NATIVE_HISTOGRAM = 'true'
$env:K6_PROMETHEUS_RW_PUSH_INTERVAL = '5s'

Write-Host '================================================================================' -ForegroundColor Cyan
Write-Host "Running TravelAPI k6 test : $Test ($($ScriptMap[$Test]))" -ForegroundColor Cyan
Write-Host "Target API BASE_URL       : $BaseUrl"
Write-Host "Prometheus Remote Write   : $PrometheusWriteUrl"
Write-Host "Grafana Live Dashboard    : http://127.0.0.1:3000/d/travelapi-k6-perf?var-testid=$TestId"
Write-Host "Test Run Tag (testid)     : $TestId"
Write-Host '================================================================================' -ForegroundColor Cyan

$K6Args = @(
  'run',
  '-o', 'experimental-prometheus-rw',
  '--tag', "testid=$TestId",
  '--tag', "suite=$Test",
  '-e', "BASE_URL=$BaseUrl",
  "--summary-export=$SummaryPath"
) + $ExtraArgs + @($ScriptFile)

& k6 @K6Args
exit $LASTEXITCODE
