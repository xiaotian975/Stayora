param(
    [ValidateRange(1,500)][int]$Rounds = 100,
    [string]$Python = 'python'
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss-fff'
$project = "stayora-calendar-lock-$stamp"
$evidence = Join-Path $root "evidence/phase8/calendar-lock-$stamp"
$saved = @{}
$compose = $null
$ownedProject = $false
. (Join-Path $root 'tests/faults/calendar-probe.ps1')
New-Item -ItemType Directory -Force -Path $evidence | Out-Null
Push-Location $root

function Checked([string]$Executable, [string[]]$Arguments, [string]$Log) {
    try {
        $ErrorActionPreference = 'Continue'
        & $Executable @Arguments > $Log 2>&1
        $code = $LASTEXITCODE
    } finally { $ErrorActionPreference = 'Stop' }
    if ($code -ne 0) {
        Get-Content $Log -Tail 25 | ForEach-Object { Write-Host $_ }
        throw "$Executable failed with exit code $code. See $Log"
    }
}

try {
    Checked docker @('info','--format','{{.ServerVersion}} {{.OSType}}') (Join-Path $evidence 'docker-preflight.log')
    if ((Get-Content (Join-Path $evidence 'docker-preflight.log') -Raw).Trim() -notmatch '^\S+ linux$') {
        throw 'This regression requires the Docker Linux engine.'
    }
    . (Join-Path $root 'use-stayora-tools.ps1')
    Write-Host 'Building current applications and running unit tests...'
    $maven = Join-Path $root '.tools/apache-maven-3.9.16/bin/mvn.cmd'
    if (!(Test-Path $maven)) { $maven = Join-Path $root 'mvnw.cmd' }
    $buildArgs = @('-B','-ntp','verify')
    if (Test-Path (Join-Path $root '.tools/phase6-maven')) {
        $buildArgs += "-Dmaven.repo.local=$((Join-Path $root '.tools/phase6-maven') -replace '\\','/')"
    }
    $buildArgs += "-Dcsp.sentinel.log.dir=$((Join-Path $evidence 'sentinel-logs') -replace '\\','/')"
    Checked $maven $buildArgs (Join-Path $evidence 'build.log')
    Checked $Python @('tests/perf/verify-artifacts.py','--report',(Join-Path $evidence 'application-artifacts.json')) (Join-Path $evidence 'artifact-check.log')

    $classes = Compile-CalendarProbe $root $evidence

    foreach ($name in @('MYSQL_ROOT_PASSWORD','STAYORA_DB_PASSWORD')) {
        $saved[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
        [Environment]::SetEnvironmentVariable($name, ([Guid]::NewGuid().ToString('N')), 'Process')
    }
    $config = New-CalendarProbeCompose $root $classes $Rounds
    $composeFile = Join-Path $evidence 'compose.json'
    $config | ConvertTo-Json -Depth 12 | Set-Content $composeFile -Encoding UTF8
    $compose = @('compose','-f',$composeFile,'-p',$project)
    Checked docker ($compose + @('config','--quiet')) (Join-Path $evidence 'compose-validation.log')
    Write-Host 'Starting an isolated MySQL and the calendar probe (no JMeter load)...'
    $ownedProject = $true
    Checked docker ($compose + @('up','-d','--wait','--wait-timeout','150','mysql')) (Join-Path $evidence 'mysql-startup.log')
    Checked docker ($compose + @('build','calendar-probe')) (Join-Path $evidence 'probe-image-build.log')
    Checked docker ($compose + @('run','--rm','-T','--no-deps','calendar-probe')) (Join-Path $evidence 'probe.log')
    $resultLines = @(Get-Content (Join-Path $evidence 'probe.log') | Where-Object { $_ -like 'RESULT *' })
    if ($resultLines.Count -ne 1) { throw 'Expected one completed probe result.' }
    $result = $resultLines[0].Substring(7) | ConvertFrom-Json
    if (!$result.passed -or $result.legacyDeadlocks -ne 1 -or $result.orderedFailures -ne 0 -or
        $result.rounds -ne $Rounds -or $result.uniqueEvents -ne (4 + 16 * $Rounds) -or
        !$result.rollbackVerified -or !$result.replayVerified) { throw 'Calendar regression assertions failed.' }
    $result | ConvertTo-Json | Set-Content (Join-Path $evidence 'summary.json') -Encoding UTF8
    Get-Content (Join-Path $evidence 'probe.log') | Where-Object { $_ -like 'PASS *' } | ForEach-Object { Write-Host $_ }
    Write-Host "PASS calendar locking regression. This is not P01 performance acceptance. Evidence: $evidence"
} catch {
    $_ | Out-String | Set-Content (Join-Path $evidence 'failure-error.log') -Encoding UTF8
    throw
} finally {
    if ($ownedProject) {
        # Only this invocation's named Compose project owns the volumes being removed.
        try { Checked docker ($compose + @('logs','--no-color','mysql')) (Join-Path $evidence 'mysql.log') }
        catch { Write-Warning $_ }
        try { Checked docker ($compose + @('down','--volumes','--remove-orphans')) (Join-Path $evidence 'cleanup.log') }
        catch { Write-Warning $_ }
    }
    foreach ($name in $saved.Keys) { [Environment]::SetEnvironmentVariable($name, $saved[$name], 'Process') }
    Pop-Location
}
