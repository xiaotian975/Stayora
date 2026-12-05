[CmdletBinding()]
param(
    [string]$JMeterHome = '.\.tools\apache-jmeter-5.6.3',
    [string]$Python = 'python',
    [ValidateRange(1024,65000)][int]$FaultPortBase = 48081,
    [string]$ResumeFrom,
    [string]$RecoveryFrom,
    [switch]$PerformanceFirst,
    [switch]$OfflineOnly
)

$ErrorActionPreference = 'Stop'
Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    if (Test-Path -LiteralPath '.\use-stayora-tools.ps1') { . .\use-stayora-tools.ps1 }
    $arguments = @('.\tests\acceptance\finalize_acceptance.py', '--jmeter-home', $JMeterHome, '--fault-port-base', "$FaultPortBase")
    if ($OfflineOnly) { $arguments += '--offline-only' }
    if ($ResumeFrom) { $arguments += @('--resume-from', $ResumeFrom) }
    if ($RecoveryFrom) { $arguments += @('--recovery-from', $RecoveryFrom) }
    if ($PerformanceFirst) { $arguments += '--performance-first' }
    & $Python @arguments
    if ($LASTEXITCODE -ne 0) { throw "Final acceptance is incomplete. Inspect the printed closeout evidence directory." }
} finally { Pop-Location }
