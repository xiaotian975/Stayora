param([ValidateRange(3,30)][int]$SecondsPerPhase=10)
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
$stamp=Get-Date -Format 'yyyyMMdd-HHmmss-fff'
$project="stayora-commit-probe-$stamp"
$evidence=Join-Path $root "evidence/phase8/commit-capacity-$stamp"
$saved=@{}; $ownedProject=$false; $compose=$null
New-Item -ItemType Directory -Force $evidence | Out-Null
Push-Location $root
. (Join-Path $root 'tests/perf/commit-probe.ps1')
function Checked([string]$Executable,[string[]]$Arguments,[string]$Log) {
    try {$ErrorActionPreference='Continue'; & $Executable @Arguments > $Log 2>&1; $code=$LASTEXITCODE}
    finally {$ErrorActionPreference='Stop'}
    if($code -ne 0){Get-Content $Log -Tail 20 | ForEach-Object {Write-Host $_};throw "$Executable failed (exit $code). See $Log"}
}
function Snapshot([string]$Stage) {
    Checked docker @('stats','--no-stream','--format','{{json .}}') (Join-Path $evidence "all-container-stats-$Stage.jsonl")
    Checked docker ($compose+@('exec','-T','mysql','sh','-c','cat /proc/loadavg /proc/meminfo /proc/stat; for kind in cpu io memory; do if [ -r /proc/pressure/$kind ]; then echo PRESSURE:$kind; cat /proc/pressure/$kind; fi; done')) (Join-Path $evidence "docker-vm-$Stage.txt")
    $query="SELECT EVENT_NAME,COUNT_READ,SUM_TIMER_READ,COUNT_WRITE,SUM_TIMER_WRITE,COUNT_MISC,SUM_TIMER_MISC FROM performance_schema.file_summary_by_event_name WHERE EVENT_NAME LIKE 'wait/io/file/innodb/%' OR EVENT_NAME LIKE 'wait/io/file/sql/%';"
    try {
        $ErrorActionPreference='Continue'
        $query | & docker @compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --protocol=socket -uroot -N -B' > (Join-Path $evidence "mysql-file-io-$Stage.tsv") 2> (Join-Path $evidence "mysql-file-io-$Stage-stderr.log")
        $code=$LASTEXITCODE
    } finally {$ErrorActionPreference='Stop'}
    if($code -ne 0){throw 'Could not capture MySQL file I/O counters'}
}
try {
    Checked docker @('info','--format','{{.ServerVersion}} {{.OSType}}') (Join-Path $evidence 'docker-preflight.log')
    if((Get-Content (Join-Path $evidence 'docker-preflight.log') -Raw).Trim() -notmatch '^\S+ linux$'){throw 'Docker Linux engine is required'}
    Checked docker @('info','--format','cpus={{.NCPU}} memoryBytes={{.MemTotal}} storage={{.Driver}}') (Join-Path $evidence 'docker-resources.txt')
    Checked docker @('ps','--format','{{.Names}}|{{.Status}}') (Join-Path $evidence 'running-containers-before.txt')
    . (Join-Path $root 'use-stayora-tools.ps1')
    if(!(Test-Path 'hotel-service/target/app.jar')){throw 'Build applications first: .\mvnw.cmd -B -ntp verify'}
    $classes=Compile-CommitProbe $root $evidence
    foreach($name in @('MYSQL_ROOT_PASSWORD','STAYORA_DB_PASSWORD')) {
        $saved[$name]=[Environment]::GetEnvironmentVariable($name,'Process')
        [Environment]::SetEnvironmentVariable($name,[Guid]::NewGuid().ToString('N'),'Process')
    }
    $config=New-CommitProbeCompose $root $classes $SecondsPerPhase
    $composeFile=Join-Path $evidence 'compose.json'
    $config | ConvertTo-Json -Depth 12 | Set-Content $composeFile -Encoding UTF8
    $compose=@('compose','-f',$composeFile,'-p',$project)
    Checked docker ($compose+@('config','--quiet')) (Join-Path $evidence 'compose-validation.log')
    Write-Host 'Starting only an isolated MySQL and a JDBC commit probe; existing containers remain running.'
    $ownedProject=$true
    Checked docker ($compose+@('up','-d','--wait','--wait-timeout','150','mysql')) (Join-Path $evidence 'mysql-startup.log')
    Checked docker ($compose+@('build','commit-probe')) (Join-Path $evidence 'probe-image-build.log')
    Snapshot 'before'
    Write-Host "Measuring one and sixteen connections, $SecondsPerPhase seconds per phase (warmup/setup additional)."
    Checked docker ($compose+@('run','--rm','-T','--no-deps','commit-probe')) (Join-Path $evidence 'probe.log')
    Snapshot 'after'
    $rows=@(Get-Content (Join-Path $evidence 'probe.log') | Where-Object {$_ -like 'RESULT *'})
    if($rows.Count -ne 1){throw 'Expected one completed commit probe result'}
    $result=$rows[0].Substring(7) | ConvertFrom-Json
    if(!$result.diagnosticOnly -or $result.formalPerformanceAccepted -or !$result.rowIntegrityVerified -or
       $result.innodbFlushLogAtTrxCommit -ne 1 -or $result.syncBinlog -ne 1 -or !$result.binaryLogEnabled -or
       $result.groupCommitDelayMicros -ne 0 -or $result.mysqlBufferPoolMiB -ne 256 -or $result.phases.Count -ne 2 -or
       $result.phases[0].connections -ne 1 -or $result.phases[1].connections -ne 16){throw 'Incomplete or invalid durable commit diagnostic'}
    foreach($phase in $result.phases){
        if($phase.transactions -le 0 -or $phase.elapsedSeconds -le 0 -or $phase.requestedSeconds -ne $SecondsPerPhase){throw 'Invalid measurement window'}
        Write-Host ("{0} connections: {1} transactions/s; commit P50/P95/P99 = {2}/{3}/{4} ms; capped={5}" -f
            $phase.connections,$phase.transactionsPerSecond,$phase.commitP50Ms,$phase.commitP95Ms,$phase.commitP99Ms,$phase.sampleLimitReached)
    }
    $result | ConvertTo-Json -Depth 6 | Set-Content (Join-Path $evidence 'summary.json') -Encoding UTF8
    Write-Host "Commit diagnostic captured (not P01 acceptance). Evidence: $evidence"
} catch {
    $_ | Out-String | Set-Content (Join-Path $evidence 'failure-error.log') -Encoding UTF8
    throw
} finally {
    if($ownedProject){
        try {Checked docker ($compose+@('logs','--no-color','mysql')) (Join-Path $evidence 'mysql.log')} catch {Write-Warning $_}
        # Only this invocation's explicitly named project owns the temporary volume.
        try {Checked docker ($compose+@('down','--volumes','--remove-orphans')) (Join-Path $evidence 'cleanup.log')} catch {Write-Warning $_}
    }
    foreach($name in $saved.Keys){[Environment]::SetEnvironmentVariable($name,$saved[$name],'Process')}
    Pop-Location
}
