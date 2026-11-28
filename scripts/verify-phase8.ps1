[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    $stamp = Get-Date -Format 'yyyyMMdd-HHmmss-fff'
    $report = Join-Path (Get-Location) "evidence/phase8/$stamp"
    New-Item -ItemType Directory -Force $report | Out-Null
    $revision = & git rev-parse HEAD
    if ($LASTEXITCODE -ne 0) { throw 'Cannot record Git revision' }
    $revision | Set-Content (Join-Path $report 'git-revision.txt')
    & git status --short | Set-Content (Join-Path $report 'working-tree.txt')
    foreach ($stage in @('Phase3','Phase7')) {
        $phase = $stage.ToLowerInvariant()
        $previous = @(Get-ChildItem "evidence/$phase" -Directory -ErrorAction SilentlyContinue | ForEach-Object Name)
        $arguments = @{ $stage = $true; Verbose = $true }
        & (Join-Path $PSScriptRoot 'verify-phase1.ps1') @arguments
        $created = @(Get-ChildItem "evidence/$phase" -Directory | Where-Object { $_.Name -notin $previous })
        if ($created.Count -ne 1) { throw "Expected one new evidence directory for $stage" }
        if (Test-Path (Join-Path $created[0].FullName 'failure-error.log')) { throw "$stage recorded a failure" }
        $passCount = @(Select-String (Join-Path $created[0].FullName 'results.log') -Pattern '^PASS ').Count
        [pscustomobject]@{stage=$stage; passed=$passCount; evidence=$created[0].FullName} |
            ConvertTo-Json -Compress | Add-Content (Join-Path $report 'functional-results.jsonl')
    }
    Write-Host "Phase 8 functional suites passed. Evidence: $report"
} finally {
    Pop-Location
}
