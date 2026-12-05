[CmdletBinding()]
param(
    [Parameter(Mandatory=$true)][string]$JMeterHome,
    [ValidateSet('P01','P03')][string]$Scenario = 'P01',
    [switch]$Smoke,
    [switch]$Diagnostic,
    [switch]$Stress,
    [switch]$JvmProfile,
    [switch]$TransactionProfile,
    [switch]$ContainerLoad,
    [string]$Python = 'python',
    [string]$JMeterJavaHome,
    [ValidateRange(0,1000)][int]$JMeterThreads = 0,
    [switch]$VerifyReliability,
    [ValidateRange(1,3)][int]$Rounds = 3,
    [ValidateRange(2,64)][int]$ReservePoolSize = 16,
    [ValidateSet('pooled','fresh')][string]$BookingRedisMode = 'pooled',
    [ValidateSet(0,128,160,192,224,256)][int]$ReserveHeapMiB = 0,
    [ValidateRange(0,200)][int]$ReserveHttpThreads = 0,
    [ValidateSet(128,256,384,512)][int]$MySqlBufferPoolMiB = 256,
    [ValidateRange(768,4096)][int]$MySqlMemoryMiB = 1024,
    [ValidateRange(0,10000)][int]$MySqlCommitDelayMicros = 0,
    [ValidateRange(1024,65535)][int]$UserPort = 58081,
    [ValidateRange(1024,65535)][int]$MarketingPort = 58085,
    [ValidateRange(0,30)][int]$WarmupRampSeconds = 5
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'file-hash.ps1')
if ($Stress -and ($Scenario -ne 'P01' -or $Smoke -or $Diagnostic)) { throw 'Stress is P01-only and cannot be combined with Smoke or Diagnostic.' }
if ($JvmProfile -and !$Diagnostic) { throw 'JvmProfile is only available with Diagnostic; recordings are not formal performance acceptance.' }
if ($TransactionProfile -and !$Diagnostic) { throw 'TransactionProfile is diagnostic-only; it cannot run formal performance acceptance.' }
if ($TransactionProfile -and $JvmProfile) { throw 'Run transaction profiling and JFR separately to keep diagnostic overhead attributable.' }
if ($ContainerLoad -and !$Diagnostic) { throw 'ContainerLoad is diagnostic-only; it cannot run formal performance acceptance.' }
if($MySqlMemoryMiB -lt ($MySqlBufferPoolMiB+640)){throw 'MySQL container memory must leave at least 640 MiB beyond the Buffer Pool.'}
if($ReserveHttpThreads -gt 0 -and $ReserveHttpThreads -lt 10){throw 'Reserve HTTP threads must allow the ten minimum spare threads.'}
if($JMeterThreads -gt 0 -and $JMeterThreads -lt 10){throw 'JMeterThreads must be 0 (profile default) or between 10 and 1000.'}
if ($Diagnostic) {
    if ($Scenario -ne 'P01') { throw 'Diagnostic capture currently targets the P01 booking path.' }
    $Smoke = $true # Reuse functional-only evaluation; a diagnostic can never pass formal acceptance.
}
$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
$saved = @{}
$compose = $null
$loadProcess = $null
$roundDir = $null
$report = $null
. (Join-Path $PSScriptRoot 'jmeter-process.ps1')
. (Join-Path $root 'tests/perf/flight-probe.ps1')
. (Join-Path $root 'tests/perf/transaction-probe.ps1')
. (Join-Path $root 'tests/perf/container-load.ps1')
function Checked([string]$Executable, [string[]]$Arguments) {
    & $Executable @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Executable failed with exit code $LASTEXITCODE" }
}
function Invoke-ComposeStep([string]$Stage, [string[]]$Arguments) {
    $stdout = Join-Path $roundDir "$Stage-stdout.log"
    $stderr = Join-Path $roundDir "$Stage-stderr.log"
    try {
        $ErrorActionPreference = 'Continue'
        & docker @compose @Arguments 1> $stdout 2> $stderr
        $code = $LASTEXITCODE
    } finally { $ErrorActionPreference = 'Stop' }
    foreach ($path in @($stdout,$stderr)) {
        if (Test-Path -LiteralPath $path) { Get-Content -LiteralPath $path | ForEach-Object { Write-Host $_ } }
    }
    @{stage=$Stage;exitCode=$code;timestamp=[DateTimeOffset]::UtcNow.ToString('o')} |
        ConvertTo-Json | Set-Content (Join-Path $roundDir "$Stage-result.json") -Encoding UTF8
    if ($code -ne 0) { throw "Compose $Stage failed with exit code $code. See $stdout and $stderr" }
}
function Save-ComposeState {
    # Only inspect state for this invocation's project; do not export container environments.
    try {
        $ErrorActionPreference = 'Continue'
        & docker @compose ps -a --format json 1> (Join-Path $roundDir 'containers-before-cleanup.json') 2> (Join-Path $roundDir 'containers-before-cleanup-stderr.log')
        $ids = @(& docker @compose ps -a -q 2>> (Join-Path $roundDir 'containers-before-cleanup-stderr.log'))
        foreach ($id in $ids) {
            if ($id -match '^[a-f0-9]{12,64}$') {
                & docker inspect --format '{{json .State}}' $id 2>> (Join-Path $roundDir 'containers-before-cleanup-stderr.log') |
                    Add-Content (Join-Path $roundDir 'container-states-before-cleanup.jsonl') -Encoding UTF8
            }
        }
    } finally { $ErrorActionPreference = 'Stop' }
}
function Assert-DockerEngine([string]$EvidenceDirectory) {
    $errorLog = Join-Path $EvidenceDirectory 'docker-preflight-stderr.log'
    try {
        $ErrorActionPreference = 'Continue'
        $reply = @(& docker info --format '{{.ServerVersion}} {{.OSType}}' 2> $errorLog)
        $exitCode = $LASTEXITCODE
    } finally { $ErrorActionPreference = 'Stop' }
    $reply | Set-Content (Join-Path $EvidenceDirectory 'docker-preflight.txt') -Encoding UTF8
    $fields = (($reply -join ' ').Trim() -split '\s+')
    if ($exitCode -ne 0 -or $fields.Count -ne 2 -or $fields[1] -ne 'linux') {
        $message = "Docker Linux engine is not ready. Start Docker Desktop, select Linux containers, and wait until 'docker info' succeeds. See $errorLog"
        $message | Set-Content (Join-Path $EvidenceDirectory 'failure-error.log') -Encoding UTF8
        throw $message
    }
    @{serverVersion=$fields[0];osType=$fields[1];checkedAt=[DateTimeOffset]::UtcNow.ToString('o')} |
        ConvertTo-Json | Set-Content (Join-Path $EvidenceDirectory 'docker-preflight.json') -Encoding UTF8
}
function Open-PerfPortProbe([int]$Port) {
    $listener = New-Object System.Net.Sockets.TcpListener([Net.IPAddress]::Loopback, $Port)
    $listener.ExclusiveAddressUse = $true
    try {
        $listener.Start()
        $listener
    } catch {
        $listener.Stop()
        throw
    }
}
function Assert-PerfHostPorts([hashtable]$Ports, [string]$EvidenceDirectory) {
    # Hold all successful probes until the check ends, then release every socket.
    # This is an early check, not a reservation across Docker startup.
    $listeners = @(); $checks = @()
    try {
        foreach ($service in @($Ports.Keys | Sort-Object)) {
            $port = [int]$Ports[$service]
            try {
                if (@($Ports.Values | Where-Object { [int]$_ -eq $port }).Count -gt 1) {
                    throw "Port $port is assigned to more than one service."
                }
                $listeners += Open-PerfPortProbe $port
                $checks += @{service=$service;port=$port;available=$true;error=$null}
            } catch {
                $socketFailure = $_.Exception
                while ($socketFailure -and $socketFailure -isnot [Net.Sockets.SocketException]) { $socketFailure = $socketFailure.InnerException }
                $checks += @{service=$service;port=$port;available=$false;error=$_.Exception.Message;
                    socketErrorCode=$(if($socketFailure){[string]$socketFailure.SocketErrorCode}else{$null});
                    nativeErrorCode=$(if($socketFailure){$socketFailure.NativeErrorCode}else{$null})}
            }
        }
    } finally {
        foreach ($listener in $listeners) { $listener.Stop() }
    }
    $checks | ConvertTo-Json -Depth 4 | Set-Content (Join-Path $EvidenceDirectory 'host-port-preflight.json') -Encoding UTF8
    $blocked = @($checks | Where-Object { !$_.available })
    if ($blocked.Count) {
        $details = ($blocked | ForEach-Object { "$($_.service)=$($_.port): $($_.error)" }) -join '; '
        $hints = @()
        if (@($blocked | Where-Object { $_.service -eq 'user-service' }).Count) { $hints += 'For user-service, select another port with -UserPort.' }
        if (@($blocked | Where-Object { $_.service -eq 'marketing-service' }).Count) { $hints += 'For marketing-service, select another port with -MarketingPort.' }
        if (@($blocked | Where-Object { $_.socketErrorCode -eq 'AccessDenied' }).Count) { $hints += 'Windows denied the bind; check exclusive listeners, TCP port exclusions and local policy.' }
        $message = "Host port preflight failed before build or container startup: $details. $($hints -join ' ') See host-port-preflight.json."
        $message | Set-Content (Join-Path $EvidenceDirectory 'failure-error.log') -Encoding UTF8
        throw $message
    }
}
function Get-PerfAccessToken([string]$UserName, [string]$Password) {
    $url = "http://127.0.0.1:$($appPorts['user-service'])/auth/login"
    (Api $url '' @{username=$UserName;password=$Password}).accessToken
}
function Test-PerfRound($Scenario, $DataOk, $OutboxDrained, $Warm, $Measurement, $CacheMode, $HitRatio, [bool]$Smoke, [bool]$IsStress=$false) {
    $measurementOk = if ($IsStress) { $Measurement.functional_passed } else { $Measurement.passed }
    $pass = $DataOk -and $OutboxDrained -and $Warm.checks.complete_workload -and $measurementOk
    if($Scenario -eq 'P01' -or $Smoke){$pass=$pass -and $Warm.checks.all_requests_successful}
    if($Scenario -eq 'P03' -and $CacheMode -eq 'on' -and !$Smoke){$pass=$pass -and $HitRatio -ge .90}
    [bool]$pass
}
function Get-PerfLoadSpec([string]$Scenario, [bool]$IsSmoke, [bool]$IsDiagnostic, [int]$RampSeconds, [bool]$IsStress=$false, [ValidateRange(0,1000)][int]$RequestedThreads=0) {
    if ($IsStress -and ($Scenario -ne 'P01' -or $IsSmoke -or $IsDiagnostic)) { throw 'Invalid stress profile' }
    if($RequestedThreads -gt 0 -and $RequestedThreads -lt 10){throw 'JMeterThreads must be 0 (profile default) or between 10 and 1000.'}
    $warm = if ($IsDiagnostic) { 10 } elseif ($IsSmoke) { 2 } else { 60 }
    $measure = if ($IsDiagnostic) { 30 } elseif ($IsSmoke) { 10 } else { 180 }
    $qps = if ($IsDiagnostic -or $IsStress) { 200 } elseif ($Scenario -eq 'P01') { if ($IsSmoke) { 5 } else { 150 } } else { if ($IsSmoke) { 20 } else { 500 } }
    $profile = if ($IsDiagnostic) { 'diagnostic' } elseif ($IsStress) { 'stress' } else { 'acceptance' }
    $criteria = if ($Scenario -eq 'P03') { 'phase8-v2-p03-steady-dates' } elseif ($IsDiagnostic) { 'phase8-v3-p01-diagnostic' } elseif ($IsStress) { 'phase8-v3-p01-stress' } elseif ($IsSmoke) { 'phase8-v3-p01-smoke' } else { 'phase8-v3-p01-150qps-1500ms' }
    $threads = if($RequestedThreads -gt 0){$RequestedThreads}elseif($IsSmoke -and !$IsDiagnostic){10}else{200}
    @{qps=$qps;warmSeconds=$warm;measureSeconds=$measure;warmCount=($qps*$warm);measureCount=($qps*$measure);profile=$profile;criteriaVersion=$criteria;pacingMode=$(if($qps -eq 150){'fractional-shared'}else{'native-shared'});p99LimitMs=$(if($Scenario -eq 'P01'){1500}else{$null});threads=$threads;rampSeconds=[Math]::Min($RampSeconds,[int]($warm/2))}
}
function Get-PerfOutcome([bool]$IsSmoke, [bool]$IsDiagnostic, [bool]$CandidatePassed, [bool]$IsStress=$false) {
    @{passed=($CandidatePassed -and !$IsDiagnostic -and !$IsStress);formalAcceptanceEligible=(!$IsSmoke -and !$IsDiagnostic -and !$IsStress)}
}
function Get-P01AcceptanceSummary([array]$Outcomes, [string]$CriteriaVersion) {
    $passedRounds = @($Outcomes | Where-Object { $_.passed -and $_.formalAcceptanceEligible -and $_.criteriaVersion -eq $CriteriaVersion }).Count
    @{formalPerformanceAccepted=($Outcomes.Count -eq 3 -and $passedRounds -eq 3);criteriaVersion=$CriteriaVersion;targetQps=150;p99LimitMs=1500;requiredRounds=3;completedRounds=$Outcomes.Count;passedRounds=$passedRounds}
}
function Test-StopAfterPerfRound([string]$Scenario, [bool]$IsSmoke, [bool]$IsDiagnostic, [bool]$IsStress, [bool]$CandidatePassed) {
    [bool]($Scenario -eq 'P01' -and !$IsSmoke -and !$IsDiagnostic -and !$IsStress -and !$CandidatePassed)
}
function Initialize-DiagnosticInstrumentation {
    # Only called in the isolated diagnostic environment, never in formal performance runs.
    $consumers = "'global_instrumentation','thread_instrumentation','events_statements_current','events_waits_current','statements_digest'"
    $instruments = "NAME LIKE 'wait/synch/cond/sql/%' OR NAME LIKE 'wait/synch/cond/innodb/%' OR NAME LIKE 'wait/io/file/sql/%' OR NAME LIKE 'wait/io/file/innodb/%'"
    $null = Sql "UPDATE performance_schema.setup_consumers SET ENABLED='YES' WHERE NAME IN ($consumers); UPDATE performance_schema.setup_instruments SET ENABLED='YES',TIMED='YES' WHERE $instruments;"
    $rows = @(Sql "SELECT NAME,ENABLED FROM performance_schema.setup_consumers WHERE NAME IN ($consumers) ORDER BY NAME;")
    $rows | Set-Content (Join-Path $roundDir 'diagnostic-consumers.tsv') -Encoding UTF8
    if ($rows.Count -ne 5 -or @($rows | Where-Object { $_ -notmatch "`tYES$" }).Count) { throw 'Diagnostic current-event consumers are not enabled' }
    $rows = @(Sql "SELECT NAME,ENABLED,TIMED FROM performance_schema.setup_instruments WHERE $instruments ORDER BY NAME;")
    $rows | Set-Content (Join-Path $roundDir 'diagnostic-instruments.tsv') -Encoding UTF8
    if (!$rows.Count -or @($rows | Where-Object { $_ -notmatch "`tYES`tYES$" }).Count) { throw 'Diagnostic wait instruments are not enabled' }
}
function Save-DiagnosticFrame([int]$Frame) {
    $directory = Join-Path $roundDir 'diagnostic'
    New-Item -ItemType Directory -Force $directory | Out-Null
    $sqlFile = Join-Path $directory ('{0:D3}-mysql.tsv' -f $Frame)
    # Capture normalized statement digests, not SQL literals or credentials.
    $rows = @(Sql "SELECT NOW(3),t.PROCESSLIST_ID,t.PROCESSLIST_DB,COALESCE(t.PROCESSLIST_STATE,''),COALESCE(s.DIGEST_TEXT,''),COALESCE(s.TIMER_WAIT,0),COALESCE(w.EVENT_NAME,''),COALESCE(w.OPERATION,'') FROM performance_schema.threads t LEFT JOIN performance_schema.events_statements_current s ON s.THREAD_ID=t.THREAD_ID AND s.END_EVENT_ID IS NULL LEFT JOIN performance_schema.events_waits_current w ON w.THREAD_ID=t.THREAD_ID AND w.END_EVENT_ID IS NULL WHERE t.PROCESSLIST_DB IN ('user_db','hotel_db','reserve_db','pay_db','marketing_db','task_db') AND t.PROCESSLIST_COMMAND<>'Sleep' ORDER BY t.PROCESSLIST_DB,t.PROCESSLIST_ID;")
    [IO.File]::WriteAllLines($sqlFile, [string[]]$rows)
    # The owned reserve container runs HotSpot Java as PID 1. SIGQUIT prints a thread dump to its logs.
    Checked docker ($compose + @('exec','-T','reserve-service','sh','-c','kill -3 1'))
    @{frame=$Frame;timestamp=[DateTimeOffset]::UtcNow.ToString('o');mysqlRows=$rows.Count;sqlFile=(Split-Path $sqlFile -Leaf);javaDumpSignalSent=$true} |
        ConvertTo-Json -Compress | Add-Content (Join-Path $directory 'captures.jsonl') -Encoding UTF8
}
function Test-DiagnosticArtifacts([string]$Directory) {
    $sqlFiles = @(Get-ChildItem (Join-Path $Directory 'diagnostic') -Filter '*-mysql.tsv' -File -ErrorAction SilentlyContinue)
    $log = Join-Path $Directory 'services.log'
    $dumpCount = if (Test-Path $log) { @(Select-String -LiteralPath $log -Pattern 'reserve-service.*Full thread dump').Count } else { 0 }
    @{valid=($sqlFiles.Count -gt 0 -and $dumpCount -gt 0);sqlSnapshots=$sqlFiles.Count;javaThreadDumps=$dumpCount}
}
function Sql([string]$Statement) {
    $rows = @($Statement | & docker @compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --protocol=socket -uroot -N -B')
    if ($LASTEXITCODE -ne 0) { throw 'SQL failed' }
    $rows
}
function Api([string]$Url, [string]$Token = '', $Body = $null) {
    $options = @{Uri=$Url;UseBasicParsing=$true;TimeoutSec=60;Headers=@{}}
    if ($Token) { $options.Headers.Authorization = "Bearer $Token" }
    if ($null -ne $Body) { $options.Method='POST'; $options.ContentType='application/json'; $options.Body=($Body | ConvertTo-Json -Compress) }
    $response = Invoke-WebRequest @options
    $content = $response.Content
    if ($content -is [byte[]]) { $content = [Text.Encoding]::UTF8.GetString($content) }
    if ($content) { ConvertFrom-Json -InputObject $content }
}
function New-PerfCompose($Apps, $Pools, [int]$BufferMiB, [int]$MemoryMiB, [int]$HeapMiB = 0, [string]$MemoryProbePath = '', [int]$HttpThreads = 0, [int]$CommitDelayMicros = 0, [string]$ProfileJar = '', [string]$ProfileDirectory = '', [string]$TransactionJar = '', [string]$TransactionDirectory = '') {
    $commitOption = if ($CommitDelayMicros -gt 0) { ",'--binlog-group-commit-sync-delay=$CommitDelayMicros'" } else { '' }
    $config="services:`n  mysql:`n    command: ['--default-time-zone=+00:00','--innodb-buffer-pool-size=$($BufferMiB)M'$commitOption]`n    mem_limit: '$($MemoryMiB)m'`n"
    $mount = ($MemoryProbePath -replace '\\','/').Replace("'", "''") + ':/stayora/container-memory.sh:ro'
    if ($MemoryProbePath) { $config += "    volumes:`n      - '$mount'`n" }
    foreach($app in $Apps){
        $config += "  ${app}:`n    environment:`n      MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE: health,metrics`n      SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE: '$($Pools[$app])'`n"
        if ($app -eq 'reserve-service') {
            $config += "      SERVER_TOMCAT_MBEANREGISTRY_ENABLED: 'true'`n      STAYORA_BOOKING_TIMINGS_ENABLED: 'true'`n"
            if ($HeapMiB -gt 0 -or $ProfileJar -or $TransactionJar) {
                $javaOptions = '-Dcsp.sentinel.log.dir=/tmp/stayora-sentinel'
                if ($HeapMiB -gt 0) { $javaOptions += " -Xmx$($HeapMiB)m" }
                if ($ProfileJar) { $javaOptions += ' -javaagent:/stayora/flight-probe.jar=/profile/reserve.jfr' }
                if ($TransactionJar) { $javaOptions += ' -javaagent:/stayora/transaction-probe.jar=/transaction-profile/probe.jsonl' }
                $config += "      JAVA_TOOL_OPTIONS: '$javaOptions'`n"
            }
            if ($HttpThreads -gt 0) { $config += "      SERVER_TOMCAT_THREADS_MAX: '$HttpThreads'`n" }
            if ($MemoryProbePath -or $ProfileJar -or $TransactionJar) {
                $config += "    volumes:`n"
                if ($MemoryProbePath) { $config += "      - '$mount'`n" }
                if ($ProfileJar) {
                    $jarMount = ($ProfileJar -replace '\\','/').Replace("'", "''")
                    $profileMount = ($ProfileDirectory -replace '\\','/').Replace("'", "''")
                    $config += "      - '${jarMount}:/stayora/flight-probe.jar:ro'`n      - '${profileMount}:/profile'`n"
                }
                if ($TransactionJar) {
                    $jarMount = ($TransactionJar -replace '\\','/').Replace("'", "''")
                    $transactionMount = ($TransactionDirectory -replace '\\','/').Replace("'", "''")
                    $config += "      - '${jarMount}:/stayora/transaction-probe.jar:ro'`n      - '${transactionMount}:/transaction-profile'`n"
                }
            }
        }
    }
    $config
}
function Save-MySqlCommitPolicy {
    $rows = @(Sql 'SELECT @@GLOBAL.innodb_flush_log_at_trx_commit,@@GLOBAL.sync_binlog,@@GLOBAL.log_bin,@@GLOBAL.binlog_group_commit_sync_delay,@@GLOBAL.binlog_group_commit_sync_no_delay_count;')
    if ($rows.Count -ne 1) { throw 'Expected one MySQL commit policy row' }
    $fields = $rows[0] -split "`t"
    if ($fields.Count -ne 5 -or @($fields | Where-Object { $_ -notmatch '^\d+$' }).Count) { throw 'Invalid MySQL commit policy row' }
    $policy = @{innodbFlushLogAtTrxCommit=[long]$fields[0];syncBinlog=[long]$fields[1];binaryLogEnabled=[long]$fields[2];
        groupCommitDelayMicros=[long]$fields[3];groupCommitNoDelayCount=[long]$fields[4]}
    $policy | ConvertTo-Json | Set-Content (Join-Path $roundDir 'mysql-commit-policy.json') -Encoding UTF8
    if ($policy.innodbFlushLogAtTrxCommit -ne 1 -or $policy.syncBinlog -ne 1 -or $policy.binaryLogEnabled -ne 1) {
        throw 'Performance environment must preserve durable InnoDB and binary log commits (1/1, log_bin enabled)'
    }
    if ($policy.groupCommitDelayMicros -ne $MySqlCommitDelayMicros -or $policy.groupCommitNoDelayCount -ne 0) {
        throw 'MySQL group commit policy differs from the requested single-variable experiment'
    }
}
function Save-ContainerMemory([string]$Stage) {
    foreach ($service in @('reserve-service','mysql')) {
        try {
            try {
                $ErrorActionPreference = 'Continue'
                $lines = @(& docker @compose exec -T $service sh /stayora/container-memory.sh 2>> (Join-Path $roundDir 'container-memory-stderr.log'))
                $code = $LASTEXITCODE
            } finally { $ErrorActionPreference = 'Stop' }
            if ($code -ne 0) { throw "Memory counters unavailable for $service (exit $code)" }
            @{timestamp=[DateTimeOffset]::UtcNow.ToString('o');stage=$Stage;service=$service;data=$lines} |
                ConvertTo-Json -Compress | Add-Content (Join-Path $roundDir 'container-memory.jsonl') -Encoding UTF8
        } catch {
            $_ | Out-String | Add-Content (Join-Path $roundDir 'container-memory-error.log')
        }
    }
}
function Save-HttpThreadBudget([string]$Token) {
    $url = 'http://127.0.0.1:58083/actuator/metrics/tomcat.threads.config.max'
    $metric = Api $url $Token
    $metric | ConvertTo-Json -Depth 8 | Set-Content (Join-Path $roundDir 'reserve-http-threads-metric.json') -Encoding UTF8
    # MetricsEndpoint sums gauges across connector names. Reserve also has internal port 18183.
    $names = @($metric.availableTags | Where-Object { $_.tag -eq 'name' } | ForEach-Object { $_.values } | Sort-Object -Unique)
    if (!$names.Count) { throw 'Missing Tomcat connector name tags in thread metric' }
    $connectors = @(foreach ($name in $names) {
        $tag = [Uri]::EscapeDataString("name:$name")
        $scoped = Api "${url}?tag=$tag" $Token
        $values = @($scoped.measurements | Where-Object { $_.statistic -eq 'VALUE' })
        if ($values.Count -ne 1) { throw "Invalid thread metric for connector $name" }
        @{name=$name;maxThreads=[int]$values[0].value}
    })
    $business = @($connectors | Where-Object { $_.name.Trim('"') -match '-18083$' })
    if ($business.Count -ne 1) { throw 'Expected exactly one business connector on reserve port 18083' }
    $actualThreads = $business[0].maxThreads
    $script:reserveHttpConnector = $business[0].name
    @{configuredMax=$ReserveHttpThreads;actualMax=$actualThreads;connector=$script:reserveHttpConnector;
        aggregateMax=$metric.measurements[0].value;connectors=$connectors} | ConvertTo-Json -Depth 5 |
        Set-Content (Join-Path $roundDir 'reserve-http-threads.json') -Encoding UTF8
    if ($ReserveHttpThreads -gt 0 -and $actualThreads -ne $ReserveHttpThreads) { throw "Business HTTP thread limit did not take effect: $actualThreads" }
}
function Save-JvmBudget([string]$Token) {
    $heap = Api 'http://127.0.0.1:58083/actuator/metrics/jvm.memory.max?tag=area:heap' $Token
    $heapMax = [long]$heap.measurements[0].value
    @{configuredHeapMiB=$ReserveHeapMiB;heapMaxBytes=$heapMax;containerLimitMiB=448;
        cpuCount=(Api 'http://127.0.0.1:58083/actuator/metrics/system.cpu.count' $Token).measurements[0].value} |
        ConvertTo-Json | Set-Content (Join-Path $roundDir 'reserve-jvm-budget.json') -Encoding UTF8
    # Allow pool accounting/alignment below -Xmx, while rejecting an ignored or substantially smaller cap.
    if ($ReserveHeapMiB -gt 0 -and ($heapMax -gt [long]$ReserveHeapMiB*1024*1024 -or $heapMax -lt [long]$ReserveHeapMiB*1024*1024*.80)) {
        throw "Configured reserve heap budget did not take effect: $heapMax bytes"
    }
    Save-HttpThreadBudget $Token
}
function Save-CacheAdmission([string]$Stage, [string]$Token) {
    if($Scenario -ne 'P03'){return}
    try {
        $counts=@{timestamp=[DateTimeOffset]::UtcNow.ToString('o')}
        foreach($name in @('stayora.hotel.cache.source.rejected','stayora.hotel.cache.snapshot.unavailable')){
            $metric=Api "http://127.0.0.1:58082/actuator/metrics/$name" $Token
            $counts[$name]=$metric.measurements[0].value
        }
        $counts | ConvertTo-Json | Set-Content (Join-Path $roundDir "cache-admission-$Stage.json")
    } catch {
        $_ | Out-String | Set-Content (Join-Path $roundDir "cache-admission-$Stage-error.log")
    }
}
function Save-PublicationMetrics([string]$Stage, [string]$Token) {
    if ($Scenario -ne 'P01') { return }
    $values = @{timestamp=[DateTimeOffset]::UtcNow.ToString('o')}
    foreach ($name in @('stayora.outbox.publish.requests','stayora.outbox.published.messages')) {
        $metric = Api "http://127.0.0.1:58083/actuator/metrics/$name" $Token
        $counts = @($metric.measurements | Where-Object { $_.statistic -eq 'COUNT' })
        if ($counts.Count -ne 1 -or $counts[0].value -lt 0) { throw "Invalid outbox publication counter: $name" }
        $values[$name] = $counts[0].value
    }
    $values | ConvertTo-Json | Set-Content (Join-Path $roundDir "outbox-publication-$Stage.json") -Encoding UTF8
}
function Save-ClaimPlans {
    $nowMs=[DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    $conditions=@{legacy="status IN ('PENDING','SENDING')";pending="status='PENDING'";expired="status='SENDING'"}
    foreach($name in $conditions.Keys){
        @(Sql "EXPLAIN SELECT * FROM reserve_db.outbox_event WHERE $($conditions[$name]) AND next_retry_ms<=$nowMs AND (lease_until_ms IS NULL OR lease_until_ms<=$nowMs) ORDER BY next_retry_ms,event_id LIMIT 8 FOR UPDATE SKIP LOCKED;") |
            Set-Content (Join-Path $roundDir "outbox-$name-explain.tsv")
    }
}
function Save-SqlProfile([string]$Stage) {
    # Read cumulative counters without resetting performance_schema or changing instrumentation.
    try {
        $schemas="'user_db','hotel_db','reserve_db','pay_db','marketing_db','task_db'"
        @(Sql "SELECT SCHEMA_NAME,DIGEST,DIGEST_TEXT,COUNT_STAR,SUM_TIMER_WAIT,SUM_LOCK_TIME,SUM_ROWS_EXAMINED,SUM_ROWS_SENT,SUM_CREATED_TMP_DISK_TABLES,SUM_NO_INDEX_USED FROM performance_schema.events_statements_summary_by_digest WHERE SCHEMA_NAME IN ($schemas) AND DIGEST IS NOT NULL;") |
            Set-Content (Join-Path $roundDir "sql-digest-$Stage.tsv") -Encoding UTF8
        @(Sql "SELECT OBJECT_SCHEMA,OBJECT_NAME,COUNT_READ,SUM_TIMER_READ,COUNT_WRITE,SUM_TIMER_WRITE FROM performance_schema.table_io_waits_summary_by_table WHERE OBJECT_SCHEMA IN ($schemas);") |
            Set-Content (Join-Path $roundDir "table-io-$Stage.tsv") -Encoding UTF8
        @(Sql "SELECT EVENT_NAME,COUNT_READ,SUM_TIMER_READ,COUNT_WRITE,SUM_TIMER_WRITE,COUNT_MISC,SUM_TIMER_MISC,SUM_NUMBER_OF_BYTES_READ,SUM_NUMBER_OF_BYTES_WRITE FROM performance_schema.file_summary_by_event_name WHERE EVENT_NAME LIKE 'wait/io/file/innodb/%' OR EVENT_NAME LIKE 'wait/io/file/sql/%';") |
            Set-Content (Join-Path $roundDir "file-io-$Stage.tsv") -Encoding UTF8
        @(Sql "SHOW GLOBAL VARIABLES WHERE Variable_name IN ('innodb_buffer_pool_size','innodb_flush_log_at_trx_commit','sync_binlog','log_bin','binlog_group_commit_sync_delay','binlog_group_commit_sync_no_delay_count','max_connections','performance_schema','innodb_redo_log_capacity','innodb_io_capacity','innodb_io_capacity_max'); SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_log_waits','Innodb_data_fsyncs','Innodb_buffer_pool_reads','Innodb_buffer_pool_read_requests','Innodb_buffer_pool_wait_free','Innodb_buffer_pool_pages_dirty','Innodb_row_lock_waits','Innodb_row_lock_time','Threads_running');") |
            Set-Content (Join-Path $roundDir "mysql-state-$Stage.tsv") -Encoding UTF8
        @(Sql "SELECT NAME,COUNT,STATUS FROM information_schema.INNODB_METRICS WHERE NAME IN ('lock_deadlocks','lock_timeouts');") |
            Set-Content (Join-Path $roundDir "mysql-lock-metrics-$Stage.tsv") -Encoding UTF8
        @(Sql 'SHOW ENGINE INNODB STATUS;') |
            Set-Content (Join-Path $roundDir "innodb-status-$Stage.tsv") -Encoding UTF8
        if ($TransactionProfile) {
            @(Sql "SELECT EVENT_NAME,COUNT_STAR,SUM_TIMER_WAIT,MAX_TIMER_WAIT FROM performance_schema.events_waits_summary_global_by_event_name WHERE EVENT_NAME LIKE 'wait/synch/cond/sql/%' OR EVENT_NAME LIKE 'wait/synch/cond/innodb/%' OR EVENT_NAME LIKE 'wait/io/file/sql/%' OR EVENT_NAME LIKE 'wait/io/file/innodb/%';") |
                Set-Content (Join-Path $roundDir "commit-waits-$Stage.tsv") -Encoding UTF8
        }
    } catch {
        $_ | Out-String | Set-Content (Join-Path $roundDir "sql-profile-$Stage-error.log")
        Write-Warning "SQL profile snapshot $Stage unavailable; workload acceptance remains unchanged."
    }
}
function Save-TransactionSnapshot([string]$Stage) {
    if (!$TransactionProfile) { return }
    $path = Join-Path $transactionDirectory 'probe.jsonl'
    $notBefore = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    $deadline = (Get-Date).AddSeconds(6)
    do {
        $parsed = $null
        try {
            $snapshot = Get-Content -LiteralPath $path -Encoding UTF8 | Select-Object -Last 1
            $parsed = $snapshot | ConvertFrom-Json
        } catch { } # A concurrent line write may be incomplete; wait for the next flushed record.
        if ($parsed -and $parsed.errors -ne 0) { throw 'Transaction probe reported instrumentation errors' }
        if ($parsed -and $parsed.timestampMs -ge $notBefore) {
            $snapshot | Set-Content (Join-Path $roundDir "transaction-$Stage.json") -Encoding UTF8
            return
        }
        Start-Sleep -Milliseconds 200
    } while ((Get-Date) -lt $deadline)
    throw 'Transaction probe did not produce a fresh flushed snapshot'
}
function Read-PerfContainerStats([string[]]$Ids, [string]$DriverId, $DriverProcess, [string]$Project, [string]$Directory) {
    if (!$Ids.Count -or @($Ids | Where-Object { $_ -notmatch '^[a-f0-9]{12,64}$' }).Count) {
        throw 'Refusing an empty or invalid performance container list'
    }
    $previousPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        $stats = @(& docker stats --no-stream --format '{{json .}}' @Ids 2>> (Join-Path $Directory 'docker-stats-stderr.log'))
        $code = $LASTEXITCODE
    } finally { $ErrorActionPreference = $previousPreference }
    if ($code -eq 0) { return $stats }
    # A --rm driver may disappear between discovery and stats; EOF is preserved in stderr.
    # Retry only after this known driver exited successfully and is no longer inspectable.
    if ($DriverId -and $Ids -contains $DriverId -and $DriverProcess.HasExited -and $DriverProcess.ExitCode -eq 0 -and
        !(Get-ContainerLoadId $Project $Directory)) {
        $remainingIds = @($Ids | Where-Object { $_ -ne $DriverId })
        if (!$remainingIds.Count) { throw 'No owned application containers remain for statistics' }
        try {
            $ErrorActionPreference = 'Continue'
            $stats = @(& docker stats --no-stream --format '{{json .}}' @remainingIds 2>> (Join-Path $Directory 'docker-stats-stderr.log'))
            $retryCode = $LASTEXITCODE
        } finally { $ErrorActionPreference = $previousPreference }
        @{timestamp=[DateTimeOffset]::UtcNow.ToString('o');firstExitCode=$code;retryExitCode=$retryCode;
          excludedDriver=$DriverId;reason='known driver exited successfully and disappeared after discovery'} |
            ConvertTo-Json -Compress | Add-Content (Join-Path $Directory 'docker-stats-retries.jsonl') -Encoding UTF8
        if ($retryCode -eq 0) { return $stats }
    }
    throw 'Cannot collect container resource statistics; see docker-stats-stderr.log'
}
function RunLoad($Qps, $WarmSeconds, $MeasureSeconds, $WarmCount, $MeasureCount, $Token) {
    $Part='load'
    $Seconds=$WarmSeconds+$MeasureSeconds
    $csvPath = (Join-Path $roundDir "$Part.csv").Replace('\','/')
    $jtl = Join-Path $roundDir "$Part.jtl"
    $threadCount = $loadSpec.threads
    $rampSeconds = $loadSpec.rampSeconds
    $propertiesFile = Join-Path $roundDir "$Part.properties"
    $driverRound = '/evidence/' + (Split-Path $roundDir -Leaf)
    $driverCsv = if ($ContainerLoad) { "$driverRound/$Part.csv" } else { $csvPath }
    $driverPhaseDir = if ($ContainerLoad) { $driverRound } else { $roundDir.Replace('\','/') }
    $prepareScript = if ($ContainerLoad) { '/perf/prepare-request.groovy' } else { (Join-Path $root 'tests/perf/prepare-request.groovy').Replace('\','/') }
    $finishScript = if ($ContainerLoad) { '/perf/finish-request.groovy' } else { (Join-Path $root 'tests/perf/finish-request.groovy').Replace('\','/') }
    $pacingScript = if ($ContainerLoad) { '/perf/shared-pacing.groovy' } else { (Join-Path $root 'tests/perf/shared-pacing.groovy').Replace('\','/') }
    Write-JMeterProperties @{
        csv=$driverCsv;scenario=$Scenario;qpm=($Qps*60);host=$(if($ContainerLoad){'reserve-service'}else{'127.0.0.1'});port=$(if($ContainerLoad){18083}elseif($Scenario -eq 'P01'){58083}else{58082});threads=$threadCount;rampSeconds=$rampSeconds
        'httpclient4.retrycount'='0';'sampleresult.timestamp.start'='true';'jmeter.save.saveservice.output_format'='csv'
        'jmeter.save.saveservice.print_field_names'='true';'jmeter.save.saveservice.timestamp_format'='ms'
        'jmeter.save.saveservice.response_data'='false';'jmeter.save.saveservice.requestHeaders'='false'
        'jmeter.save.saveservice.responseHeaders'='false';'jmeter.save.saveservice.assertion_results_failure_message'='true'
        sample_variables='requestKey'
        warmupCount=$WarmCount;measurementCount=$MeasureCount;phaseDir=$driverPhaseDir
        prepareScript=$prepareScript
        finishScript=$finishScript
        pacingScript=$pacingScript;pacingMode=$loadSpec.pacingMode
        cacheMetricsEnabled=([string]($Scenario -eq 'P03')).ToLowerInvariant()
        hotelMetricsUrl='http://127.0.0.1:58082/actuator/metrics/stayora.hotel.cache.requests'
    } $propertiesFile
    $argsForJMeter = @('-n','-t',(Join-Path $root 'tests/perf/stayora.jmx'),'-l',$jtl,
        '-j',(Join-Path $roundDir "$Part-jmeter.log"),'-q',$propertiesFile)
    $exitFile = Join-Path $roundDir "$Part-exit-code.txt"
    $consoleFile = Join-Path $roundDir "$Part-console.log"
    $jvmArgs = @('-Xms128m','-Xmx512m','-XX:+UseParallelGC','-Djava.awt.headless=true','-Dfile.encoding=UTF-8',
        "-XX:ErrorFile=$($roundDir.Replace('\','/'))/hs_err_pid%p.log",'-jar',$jmeterJar) + $argsForJMeter
    $executable = $jmeterJava; $processArguments = $jvmArgs
    if ($ContainerLoad) {
        $executable = (Get-Command docker.exe -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
        $processArguments = $compose + @('run','--rm','--no-deps','-T','--name',"$project-load-driver",'perf-driver',
            '-Xms128m','-Xmx512m','-XX:+UseParallelGC','-Djava.awt.headless=true','-Dfile.encoding=UTF-8','-Duser.home=/tmp',
            "-XX:ErrorFile=$driverRound/hs_err_pid%p.log",'-jar','/jmeter/bin/ApacheJMeter.jar',
            '-n','-t','/perf/stayora.jmx','-l',"$driverRound/$Part.jtl",'-j',"$driverRound/$Part-jmeter.log",'-q',"$driverRound/$Part.properties")
    }
    @{executable=$executable;java=$(if($ContainerLoad){'Java from pinned reserve-service image'}else{$jmeterJava});containerLoad=[bool]$ContainerLoad;arguments=$processArguments;timestamp=[DateTimeOffset]::UtcNow.ToString('o')} |
        ConvertTo-Json -Depth 4 | Set-Content (Join-Path $roundDir "$Part-launch.json") -Encoding UTF8
    $errorFile = Join-Path $roundDir "$Part-stderr.log"
    $script:loadProcess = Start-JMeterProcess $executable $processArguments $root $consoleFile $errorFile
    $diagnosticFrames = 0
    try {
        $deadline = (Get-Date).AddSeconds([Math]::Max(90,$Seconds+60))
        while (!$loadProcess.HasExited) {
            if ((Get-Date) -ge $deadline) { throw "JMeter exceeded its execution deadline. See $consoleFile" }
            $ids = @(& docker @compose ps -q)
            if ($LASTEXITCODE -ne 0) { throw 'Cannot discover performance containers' }
            $driverId = $null
            if ($ContainerLoad) {
                $driverId = Get-ContainerLoadId $project $roundDir
                if ($driverId) { $ids = @((@($ids) + @($driverId)) | Select-Object -Unique) }
            }
            $stats = @(Read-PerfContainerStats $ids $driverId $loadProcess $project $roundDir)
            @{timestamp=[DateTimeOffset]::UtcNow.ToString('o');part=$Part;containers=@($stats | ForEach-Object {$_ | ConvertFrom-Json})} |
                ConvertTo-Json -Depth 5 -Compress | Add-Content (Join-Path $roundDir 'docker-stats.jsonl')
            $snapshot = @{timestamp=[DateTimeOffset]::UtcNow.ToString('o');part=$Part}
            $metricNames = @('jvm.memory.used','jvm.gc.pause','jvm.threads.live','tomcat.threads.busy','tomcat.threads.current','hikaricp.connections.active','hikaricp.connections.pending','hikaricp.connections.acquire','stayora.worker.queued','stayora.worker.active',
                'stayora.booking.redis.pool.enabled','stayora.booking.redis.connections.active','stayora.booking.redis.connections.idle','stayora.booking.redis.connections.waiting')
            if ($TransactionProfile) { $metricNames += 'hikaricp.connections.usage' }
            foreach ($metric in $metricNames) {
                try {
                    $metricUrl = "http://127.0.0.1:58083/actuator/metrics/$metric"
                    if ($metric.StartsWith('tomcat.threads.')) { $metricUrl += '?tag=' + [Uri]::EscapeDataString("name:$script:reserveHttpConnector") }
                    $snapshot[$metric] = Api $metricUrl $Token
                } catch { $snapshot[$metric] = $_.Exception.Message }
            }
            $snapshot.tomcatConnector = $script:reserveHttpConnector
            $snapshot.backlog = @(Sql "SELECT 'reserve_outbox',COUNT(*) FROM reserve_db.outbox_event WHERE status<>'SENT' UNION ALL SELECT 'hotel_outbox',COUNT(*) FROM hotel_db.outbox_event WHERE status<>'SENT' UNION ALL SELECT 'payment_outbox',COUNT(*) FROM pay_db.outbox_event WHERE status<>'SENT' UNION ALL SELECT 'pending_order_effect',COUNT(*) FROM reserve_db.order_effect WHERE done=FALSE;")
            $snapshot.database = @(Sql "SHOW GLOBAL STATUS WHERE Variable_name IN ('Threads_running','Innodb_row_lock_waits','Innodb_row_lock_time','Innodb_log_waits','Innodb_buffer_pool_pages_dirty','Slow_queries','Innodb_buffer_pool_reads','Innodb_buffer_pool_read_requests','Innodb_data_fsyncs');")
            $snapshot.databaseLocks = @(Sql "SELECT NAME,COUNT,STATUS FROM information_schema.INNODB_METRICS WHERE NAME IN ('lock_deadlocks','lock_timeouts');")
            $snapshot.lockWaits = @(Sql "SELECT l.OBJECT_SCHEMA,l.OBJECT_NAME,COALESCE(l.INDEX_NAME,''),l.LOCK_TYPE,l.LOCK_MODE,COUNT(*) FROM performance_schema.data_lock_waits w JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID GROUP BY l.OBJECT_SCHEMA,l.OBJECT_NAME,l.INDEX_NAME,l.LOCK_TYPE,l.LOCK_MODE ORDER BY COUNT(*) DESC LIMIT 10;")
            $snapshot | ConvertTo-Json -Depth 8 -Compress | Add-Content (Join-Path $roundDir 'metrics.jsonl')
            Save-ContainerMemory 'load'
            if ($Diagnostic -and $diagnosticFrames -lt 6) { $diagnosticFrames++; Save-DiagnosticFrame $diagnosticFrames }
            Start-Sleep -Seconds 3
        }
        $loadProcess.WaitForExit()
        $loadProcess.ExitCode | Set-Content -LiteralPath $exitFile
            if ($loadProcess.ExitCode -ne 0) {
            if (!$ContainerLoad) {
                & (Join-Path $PSScriptRoot 'diagnose-phase8-jmeter.ps1') -EvidenceDirectory (Join-Path $roundDir 'jvm-diagnostics')
            }
            throw "JMeter driver exited with $($loadProcess.ExitCode). See $consoleFile, $errorFile and load-jmeter.log."
        }
        if (!(Test-Path -LiteralPath $exitFile) -or (Get-Content -LiteralPath $exitFile -Raw).Trim() -ne '0') {
            throw "JMeter did not exit successfully. See $consoleFile"
        }
        if (!(Test-Path -LiteralPath $jtl) -or (Get-Item -LiteralPath $jtl).Length -eq 0) {
            throw "JMeter produced no result file. See $consoleFile"
        }
    } finally {
        try {
            if ($ContainerLoad -and !$loadProcess.HasExited) {
                Stop-ContainerLoad $project $roundDir
                $null = $loadProcess.WaitForExit(5000)
            }
        } finally {
            if (!$loadProcess.HasExited) { $loadProcess.Kill(); $loadProcess.WaitForExit() }
            $loadProcess.Dispose()
            $script:loadProcess = $null
        }
    }
    foreach($phase in @('warmup','measurement')){
        $phaseSeconds=if($phase -eq 'warmup'){$WarmSeconds}else{$MeasureSeconds}
        $phaseCount=if($phase -eq 'warmup'){$WarmCount}else{$MeasureCount}
        $reportArgs = @('tests/perf/workload.py','report','--scenario',$Scenario,'--jtl',$jtl,
            '--qps',"$Qps",'--seconds',"$phaseSeconds",'--total',"$phaseCount",'--label',"Stayora $phase",
            '--profile',$loadSpec.profile,
            '--output',(Join-Path $roundDir "$phase-summary.json"))
        if ($Smoke) { $reportArgs += '--smoke' }
        Checked $Python $reportArgs
    }
    foreach($phase in @('before','after')){
        if(!(Test-Path (Join-Path $roundDir "cache-$phase.json"))){throw "Missing phase boundary snapshot: $phase"}
    }
    if(Test-Path (Join-Path $roundDir 'phase-error.txt')){throw 'JMeter phase coordination or snapshot failed. See phase-error.txt'}
}
try {
    $loadSpec = Get-PerfLoadSpec $Scenario ([bool]$Smoke) ([bool]$Diagnostic) $WarmupRampSeconds ([bool]$Stress) $JMeterThreads
    $jmeterJar = Join-Path (Resolve-Path -LiteralPath $JMeterHome) 'bin/ApacheJMeter.jar'
    if (!(Test-Path -LiteralPath $jmeterJar)) { throw 'JMeterHome must contain bin/ApacheJMeter.jar (Apache JMeter 5.6.3).' }
    Checked $Python @('--version')
    if (Test-Path '.tools/temurin8/jdk-8.0.512.9-hotspot/bin/javac.exe') { . ./use-stayora-tools.ps1 }
    $engineJavaHome = if ($JMeterJavaHome) { (Resolve-Path -LiteralPath $JMeterJavaHome).Path } else { $env:JAVA_HOME }
    $jmeterJava = Join-Path $engineJavaHome 'bin/java.exe'
    if (!(Test-Path -LiteralPath $jmeterJava)) { throw "JMeter Java executable not found: $jmeterJava" }
    $stamp = Get-Date -Format 'yyyyMMdd-HHmmss-fff'
    $prefix = if ($Diagnostic) { 'diagnostic' } elseif ($Stress) { 'stress' } else { 'perf' }
    $report = Join-Path $root "evidence/phase8/$prefix-$Scenario-$stamp"
    New-Item -ItemType Directory -Force $report | Out-Null
    $appPorts = @{'user-service'=$UserPort;'hotel-service'=58082;'reserve-service'=58083;'pay-service'=58084;'marketing-service'=$MarketingPort;'task-service'=58086}
    $hostPorts = @{'mysql'=53306;'redis-state'=56379;'redis-cache'=56380}
    foreach ($app in $appPorts.Keys) { $hostPorts[$app] = $appPorts[$app] }
    Assert-PerfHostPorts $hostPorts $report
    Assert-DockerEngine $report
    & (Join-Path $PSScriptRoot 'check-phase8-jmeter.ps1') -JMeterHome $JMeterHome -JMeterJavaHome $engineJavaHome -EvidenceDirectory (Join-Path $report 'engine-probe')
    if($VerifyReliability){
        $previousRuns=@(Get-ChildItem 'evidence/phase8' -Directory -ErrorAction SilentlyContinue | ForEach-Object Name)
        try {
            & (Join-Path $PSScriptRoot 'verify-phase8.ps1') -Verbose
            $newRuns=@(Get-ChildItem 'evidence/phase8' -Directory | Where-Object {$_.Name -notin $previousRuns})
            if($newRuns.Count -ne 1 -or (Test-Path (Join-Path $newRuns[0].FullName 'failure-error.log'))){throw 'Reliability regression evidence is incomplete'}
            $suites=@(Get-Content (Join-Path $newRuns[0].FullName 'functional-results.jsonl') | ForEach-Object {$_ | ConvertFrom-Json})
            if($suites.Count -ne 2 -or @($suites | Where-Object {$_.stage -eq 'Phase3' -and $_.passed -gt 0}).Count -ne 1 -or @($suites | Where-Object {$_.stage -eq 'Phase7' -and $_.passed -gt 0}).Count -ne 1){throw 'Both booking/payment and comprehensive reliability suites must pass'}
            $newRuns[0].FullName | Set-Content (Join-Path $report 'reliability-evidence.txt')
            Write-Host 'Booking/payment and comprehensive reliability regressions passed; reusing verified application jars.'
        } catch {
            $_ | Out-String | Set-Content (Join-Path $report 'failure-error.log')
            throw
        }
    } else {
        Checked './mvnw.cmd' @('-B','-ntp','verify')
    }
    Checked $Python @('tests/perf/verify-artifacts.py','--report',(Join-Path $report 'application-artifacts.json'))
    $flightJar = ''; $flightDirectory = ''
    if ($JvmProfile) {
        $flightJar = Compile-FlightProbe $root (Join-Path $report 'profile-tools')
        $flightDirectory = Join-Path $report 'flight-profile'
        New-Item -ItemType Directory -Force $flightDirectory | Out-Null
    }
    $transactionJar = ''; $transactionDirectory = ''
    if ($TransactionProfile) {
        $transactionJar = Compile-TransactionProbe $root (Join-Path $report 'transaction-tools')
        $transactionDirectory = Join-Path $report 'transaction-profile'
        New-Item -ItemType Directory -Force $transactionDirectory | Out-Null
    }
    @{enabled=[bool]$TransactionProfile;diagnosticOnly=$true;intervalSeconds=2;format='aggregate count/total/max/histogram';
      applicationCodeChanged=$false;capturesSqlArgumentsOrEnvironment=$false;
      scope='Reserve JVM only. Live snapshots are non-atomic; shutdown snapshot can overlap application shutdown hooks.'} |
        ConvertTo-Json | Set-Content (Join-Path $report 'transaction-profile-configuration.json') -Encoding UTF8
    @{enabled=[bool]$JvmProfile;diagnosticOnly=$true;maxRecordingMiB=64;maxAgeMinutes=5;environmentAndSystemPropertiesRecorded=$false} |
        ConvertTo-Json | Set-Content (Join-Path $report 'jvm-profile-configuration.json') -Encoding UTF8
    @{mode=$BookingRedisMode;maxTotal=32;maxWaitMs=250;socketTimeoutMs=1500} |
        ConvertTo-Json | Set-Content (Join-Path $report 'booking-redis-configuration.json') -Encoding UTF8
    $settings = @{
        STAYORA_BOOKING_REDIS_POOL_ENABLED=($BookingRedisMode -eq 'pooled').ToString().ToLowerInvariant()
        STAYORA_BOOKING_REDIS_MAX_TOTAL='32'; STAYORA_BOOKING_REDIS_WAIT_MS='250'
        STAYORA_PROFILE='test,demo'; STAYORA_JWT_SECRET=([Guid]::NewGuid().ToString('N')+[Guid]::NewGuid().ToString('N'))
        STAYORA_CATALOG_SECRET=([Guid]::NewGuid().ToString('N')+[Guid]::NewGuid().ToString('N'))
        STAYORA_PAYMENT_SECRET=([Guid]::NewGuid().ToString('N')+[Guid]::NewGuid().ToString('N'))
        STAYORA_PROVIDER_SECRET=([Guid]::NewGuid().ToString('N')+[Guid]::NewGuid().ToString('N'))
        STAYORA_DEMO_PASSWORD=[Guid]::NewGuid().ToString('N')
        STAYORA_MYSQL_PORT='53306'; STAYORA_REDIS_STATE_PORT='56379'; STAYORA_REDIS_CACHE_PORT='56380'
        STAYORA_USER_PORT=[string]$UserPort; STAYORA_HOTEL_PORT='58082'; STAYORA_RESERVE_PORT='58083'
        STAYORA_PAY_PORT='58084'; STAYORA_MARKETING_PORT=[string]$MarketingPort; STAYORA_TASK_PORT='58086'
        STAYORA_ES_PORT='59200'; STAYORA_MQ_ENABLED='true'; STAYORA_TRAFFIC_ENABLED='false'
        STAYORA_ES_SEARCH_ENABLED='false'; STAYORA_ARCHIVE_ENABLED='false'; STAYORA_PAYMENT_WINDOW_MS='18000000'
        STAYORA_HOTEL_CACHE_ENABLED='false'; STAYORA_DELAY_CONSUMER_ENABLED='true'
    }
    foreach ($name in $settings.Keys) { $saved[$name]=[Environment]::GetEnvironmentVariable($name,'Process'); [Environment]::SetEnvironmentVariable($name,$settings[$name],'Process') }
    $apps = @('user-service','hotel-service','reserve-service','pay-service','marketing-service','task-service')
    $databasePools = @{'user-service'=4;'hotel-service'=8;'reserve-service'=$ReservePoolSize;'pay-service'=4;'marketing-service'=4;'task-service'=2}
    $override = Join-Path $report 'metrics.compose.yml'
    $config = New-PerfCompose $apps $databasePools $MySqlBufferPoolMiB $MySqlMemoryMiB $ReserveHeapMiB (Join-Path $root 'tests/perf/container-memory.sh') $ReserveHttpThreads $MySqlCommitDelayMicros $flightJar $flightDirectory $transactionJar $transactionDirectory
    if ($ContainerLoad) {
        $config += New-ContainerLoadService $JMeterHome (Join-Path $root 'tests/perf') $report
    }
    [IO.File]::WriteAllText($override,$config)
    @{location=$(if($ContainerLoad){'container-network'}else{'windows-host'});diagnosticOnly=[bool]$ContainerLoad;
      heap='128m/512m';threads=$loadSpec.threads;threadBudgetSource=$(if($JMeterThreads -gt 0){'explicit'}else{'profile-default'});nativeProbeJava=$jmeterJava;
      imageSource=$(if($ContainerLoad){'reserve-service image ID is recorded after app startup in container-driver-image.json'}else{$null});containerMemoryMiB=$(if($ContainerLoad){1024}else{$null});
      target=$(if($ContainerLoad){'reserve-service:18083'}elseif($Scenario -eq 'P01'){'127.0.0.1:58083'}else{'127.0.0.1:58082'});
      note='Driver location changes its network path and CPU/memory placement; a difference cannot be attributed solely to port forwarding.'} |
        ConvertTo-Json | Set-Content (Join-Path $report 'driver-configuration.json') -Encoding UTF8
    & git rev-parse HEAD | Set-Content (Join-Path $report 'git-revision.txt')
    & git diff --binary | Set-Content (Join-Path $report 'working-tree.patch') -Encoding UTF8
    & git status --short | Set-Content (Join-Path $report 'working-tree.txt') -Encoding UTF8
    $sourceDir = Join-Path $report 'source'
    New-Item -ItemType Directory -Force $sourceDir | Out-Null
    foreach ($file in @('pom.xml','compose.yml','infra/rocketmq/broker.conf','scripts/verify-phase8-perf.ps1','scripts/verify-phase8.ps1','scripts/jmeter-process.ps1','scripts/check-phase8-jmeter.ps1','scripts/diagnose-phase8-jmeter.ps1','tests/perf/verify-artifacts.py','tests/perf/engine-probe.jmx','tests/perf/workload.py','tests/perf/stayora.jmx','tests/perf/prepare-request.groovy','tests/perf/finish-request.groovy','tests/perf/PhaseBoundaryProbe.java','tests/perf/ConnectorMetricProbe.java','tests/perf/container-memory.sh','tests/perf/tail-profile.py','tests/sql/invariants.sql',
            'stayora-common/src/main/java/com/stayora/common/messaging/EventHandler.java',
            'stayora-common/src/main/java/com/stayora/common/messaging/Outbox.java',
            'stayora-common/src/main/java/com/stayora/common/messaging/RocketEvents.java',
            'stayora-common/src/test/java/com/stayora/common/messaging/OutboxBatchTest.java',
            'stayora-common/src/test/java/com/stayora/common/messaging/ConsumerBatchTest.java',
            'stayora-common/src/test/java/com/stayora/common/messaging/PublicationBatchTest.java',
            'tests/perf/FlightProbe.java','tests/perf/flight-probe.ps1','tests/perf/flight-profile.py','tests/perf/check-host-ports.ps1','tests/perf/container-load.ps1','tests/perf/LoadPlanHostProbe.java','tests/perf/check-container-load.ps1',
            'tests/perf/TransactionProbe.java','tests/perf/transaction-probe.ps1','tests/perf/check-transaction-probe.ps1','tests/perf/transaction-profile.py',
            'tests/perf/check-stats-race.ps1','tests/perf/check-perf-policy.ps1','tests/perf/test_workload_policy.py','tests/perf/shared-pacing.groovy','tests/perf/RatePacingProbe.java','docs/P01-stage-policy.md',
              'reserve-service/src/main/java/com/stayora/reserve/booking/BookingService.java',
              'reserve-service/src/main/java/com/stayora/reserve/booking/BookingPlacement.java',
              'reserve-service/src/main/java/com/stayora/reserve/booking/BookingHold.java',
              'reserve-service/src/main/java/com/stayora/reserve/booking/BookingRedis.java',
              'reserve-service/src/main/java/com/stayora/reserve/booking/RoomGate.java',
              'reserve-service/src/main/java/com/stayora/reserve/booking/BookingStore.java',
              'reserve-service/src/test/java/com/stayora/reserve/booking/BookingPreparationTest.java',
              'reserve-service/src/test/java/com/stayora/reserve/booking/BookingRedisTest.java',
              'scripts/check-phase2-booking.ps1','scripts/check-phase4-reliability.ps1',
            'marketing-service/src/main/java/com/stayora/marketing/DrawService.java',
            'marketing-service/src/test/java/com/stayora/marketing/DrawOrderLockTest.java','tests/perf/sql-profile.py',
            'hotel-service/src/main/java/com/stayora/hotel/CalendarEvents.java',
            'hotel-service/src/test/java/com/stayora/hotel/CalendarBatchOrderTest.java',
            'hotel-service/src/main/java/com/stayora/hotel/HotelCache.java',
            'hotel-service/src/main/java/com/stayora/hotel/SourceBulkhead.java',
            'hotel-service/src/test/java/com/stayora/hotel/SourceBulkheadTest.java')) {
        Copy-Item -LiteralPath (Join-Path $root $file) -Destination (Join-Path $sourceDir (Split-Path $file -Leaf))
        Get-StayoraFileHash -LiteralPath $file -Algorithm SHA256 | Select-Object @{n='file';e={$file}},Hash |
            ConvertTo-Json -Compress | Add-Content (Join-Path $report 'source-sha256.jsonl')
    }
    Checked docker @('version','--format','{{json .}}') | Set-Content (Join-Path $report 'docker-version.json')
    Checked $jmeterJava @('-Djava.awt.headless=true','-jar',$jmeterJar,'-v') | Out-File (Join-Path $report 'jmeter-version.txt')
    $baseDate = [TimeZoneInfo]::ConvertTimeBySystemTimeZoneId([DateTimeOffset]::UtcNow,'China Standard Time').ToString('yyyy-MM-dd')
    @{mode=$loadSpec.pacingMode;targetQps=$loadSpec.qps;version='phase8-pacing-v2';nativeImplementation='JMeter 5.6.3 ConstantThroughputTimer calcMode=4';fractionalImplementation='shared monotonic schedule with carried nanosecond remainder; per-phase baseline'} |
        ConvertTo-Json | Set-Content (Join-Path $report 'pacing-configuration.json') -Encoding UTF8
    @{scenario=$Scenario;smoke=[bool]$Smoke;diagnostic=[bool]$Diagnostic;stress=[bool]$Stress;testProfile=$loadSpec.profile;criteriaVersion=$loadSpec.criteriaVersion;p99LimitMs=$loadSpec.p99LimitMs;warmCount=$loadSpec.warmCount;measureCount=$loadSpec.measureCount;baseDate=$baseDate;seed=42;rounds=$(if($Smoke){1}else{$Rounds});profiles='test,demo';trafficEnabled=$false;appHostPorts=$appPorts;databasePools=$databasePools;reserveHeapMiB=$ReserveHeapMiB;reserveHttpThreads=$ReserveHttpThreads;bookingTimingsEnabled=$true;reserveContainerMiB=448;mysqlBufferPoolMiB=$MySqlBufferPoolMiB;mysqlMemoryMiB=$MySqlMemoryMiB;mysqlCommitDelayMicros=$MySqlCommitDelayMicros;jmeterJava=$jmeterJava;jmeterHeap='128m/512m';jmeterThreads=$loadSpec.threads;jmeterRampSeconds=$loadSpec.rampSeconds;warmSeconds=$loadSpec.warmSeconds;measureSeconds=$loadSpec.measureSeconds;targetQps=$loadSpec.qps;jmeterGc='ParallelGC';sourceRevision=(& git rev-parse HEAD)} |
        ConvertTo-Json | Set-Content (Join-Path $report 'environment.json')
    $modes = if ($Scenario -eq 'P03') { @('off','on') } else { @('off') }
    $roundCount = if ($Smoke) {1} else {$Rounds}
    foreach ($mode in $modes) {
        for ($round=1; $round -le $roundCount; $round++) {
            $roundDir = Join-Path $report "$mode-$round"
            New-Item -ItemType Directory -Force $roundDir | Out-Null
            $env:STAYORA_HOTEL_CACHE_ENABLED = if($mode -eq 'on') {'true'} else {'false'}
            $project = "stayora-perf-$stamp-$mode-$round"
            $compose = @('compose','--env-file','.env.test.example','-p',$project,'-f','compose.yml','-f',$override,'--profile','apps')
            try {
                Invoke-ComposeStep 'infra-startup' @('up','-d','--wait','--wait-timeout','240','mysql','redis-state','redis-cache','rocketmq-broker')
                Save-MySqlCommitPolicy
                Checked docker ($compose+@('exec','-T','rocketmq-broker','sh','/stayora/create-event-topics.sh'))
                Invoke-ComposeStep 'apps-startup' (@('up','-d','--build')+$apps)
                if ($ContainerLoad) {
                    $null = Set-ContainerLoadImage $compose $override $roundDir
                }
                foreach ($app in $apps) {
                    $port = $appPorts[$app]
                    $deadline = (Get-Date).AddSeconds(150)
                    $lastHealthError = 'No health response received'
                    do {
                        try {
                            $health = Api "http://127.0.0.1:$port/actuator/health"
                            $healthy = $health.status -eq 'UP'
                            if (!$healthy) { $lastHealthError = $health | ConvertTo-Json -Depth 8 -Compress }
                        } catch { $healthy=$false; $lastHealthError=$_.Exception.Message }
                        if (!$healthy) { Start-Sleep -Seconds 2 }
                    } until ($healthy -or (Get-Date) -ge $deadline)
                    if (!$healthy) { throw "Service not ready on ${port}: $lastHealthError" }
                }
                $password=$env:STAYORA_DEMO_PASSWORD
                $operator=Get-PerfAccessToken 'demo-operator' $password
                Save-JvmBudget $operator
                Save-ContainerMemory 'before-load'
                $actualPools = @()
                for ($index=0; $index -lt $apps.Count; $index++) {
                    $app=$apps[$index]
                    # The service list puts marketing before task; resolve their HTTP ports explicitly.
                    $port = $appPorts[$app]
                    $poolMetric = Api "http://127.0.0.1:$port/actuator/metrics/hikaricp.connections.max" $operator
                    $actual = [int]$poolMetric.measurements[0].value
                    $actualPools += @{service=$app;configured=$databasePools[$app];actual=$actual}
                    if($actual -ne $databasePools[$app]){throw "Unexpected database pool size for ${app}: $actual"}
                }
                $actualPools | ConvertTo-Json | Set-Content (Join-Path $roundDir 'database-pools.json')
                Checked $Python @('tests/perf/workload.py','seed',(Join-Path $roundDir 'seed.sql'))
                $null = Sql (Get-Content (Join-Path $roundDir 'seed.sql') -Raw)
                $null = Api 'http://127.0.0.1:58082/operator/catalog/sync' $operator @{}
                $baseline = (Sql 'SELECT (SELECT COUNT(*) FROM hotel_db.hotel WHERE enabled=TRUE),(SELECT COUNT(*) FROM reserve_db.room_type_directory WHERE enabled=TRUE),(SELECT COUNT(*) FROM reserve_db.room_directory WHERE enabled=TRUE),(SELECT COUNT(*) FROM reserve_db.room_occupancy WHERE active=TRUE);') -join ''
                $baseline | Set-Content (Join-Path $roundDir 'baseline.tsv')
                if (($baseline -replace '\s+',',') -ne '30,120,1200,0') { throw "Invalid perf baseline: $baseline" }
                $tokens = @(foreach ($u in 0..119) { Get-PerfAccessToken "perf-$u" $password })
                $tokens | ConvertTo-Json | Set-Content (Join-Path $roundDir 'tokens.json') -Encoding UTF8
                Checked $Python @('tests/perf/workload.py','workload','--scenario',$Scenario,'--tokens',(Join-Path $roundDir 'tokens.json'),'--date',$baseDate,'--run',"$stamp-$round",'--limit',"$($loadSpec.warmCount+$loadSpec.measureCount)",'--output',(Join-Path $roundDir 'all.csv'))
                $qps = $loadSpec.qps
                $warmSeconds = $loadSpec.warmSeconds; $sampleSeconds = $loadSpec.measureSeconds
                $warmCount=$qps*$warmSeconds; $sampleCount=$qps*$sampleSeconds
                $rows = @(Get-Content (Join-Path $roundDir 'all.csv'))
                if ($rows.Count -ne ($warmCount+$sampleCount)) { throw 'Generated workload count differs from the selected performance profile' }
                $loadRows=@($rows[0..($warmCount-1)] | ForEach-Object {"$_,warmup"}) +
                    @($rows[$warmCount..($warmCount+$sampleCount-1)] | ForEach-Object {"$_,measurement"})
                $loadRows | Set-Content (Join-Path $roundDir 'load.csv') -Encoding ASCII
                if ($Diagnostic) { Initialize-DiagnosticInstrumentation }
                Save-SqlProfile 'before-load'
                $actualBuffer=[long]((Sql 'SELECT @@GLOBAL.innodb_buffer_pool_size;') -join '')
                if($actualBuffer -ne ([long]$MySqlBufferPoolMiB*1024*1024)){throw "Unexpected MySQL Buffer Pool size: $actualBuffer"}
                Save-CacheAdmission 'before-load' $operator
                Save-PublicationMetrics 'before-load' $operator
                Save-TransactionSnapshot 'before-load'
                RunLoad $qps $warmSeconds $sampleSeconds $warmCount $sampleCount $operator
                Save-TransactionSnapshot 'after-load'
                Save-PublicationMetrics 'after-load' $operator
                Save-CacheAdmission 'after-load' $operator
                Save-SqlProfile 'after-load'
                Save-ContainerMemory 'after-load'
                if((Test-Path (Join-Path $roundDir 'sql-digest-before-load.tsv')) -and (Test-Path (Join-Path $roundDir 'sql-digest-after-load.tsv'))){
                    try {
                        Checked $Python @('tests/perf/sql-profile.py','--before',(Join-Path $roundDir 'sql-digest-before-load.tsv'),
                            '--after',(Join-Path $roundDir 'sql-digest-after-load.tsv'),'--output',(Join-Path $roundDir 'sql-profile.json'))
                    } catch {
                        $_ | Out-String | Set-Content (Join-Path $roundDir 'sql-profile-analysis-error.log')
                        Write-Warning 'SQL profile comparison failed; raw snapshots preserved.'
                    }
                }
                try {
                    Checked $Python @('tests/perf/tail-profile.py',$roundDir,'--output',(Join-Path $roundDir 'tail-profile.json'))
                } catch {
                    $_ | Out-String | Set-Content (Join-Path $roundDir 'tail-profile-error.log')
                }
                $before = (Get-Content (Join-Path $roundDir 'cache-before.json') -Raw | ConvertFrom-Json).counts
                $after = (Get-Content (Join-Path $roundDir 'cache-after.json') -Raw | ConvertFrom-Json).counts
                $delta=@{}; foreach($property in $before.PSObject.Properties){$key=$property.Name;$delta[$key]=$after.$key-$before.$key}
                $queries=$delta.l1+$delta.l2+$delta.source+$delta.empty+$delta.stale
                $ratio=if($queries -gt 0){($delta.l1+$delta.l2)/$queries}else{0}
                @{counts=$delta;hitRatio=$ratio;window='measurement';cache=$mode} | ConvertTo-Json | Set-Content (Join-Path $roundDir 'cache.json')
                $outboxDrained=$true
                if($Scenario -eq 'P01'){
                    Save-ClaimPlans
                    $drainClock=[Diagnostics.Stopwatch]::StartNew()
                    $pendingSql="SELECT (SELECT COUNT(*) FROM reserve_db.outbox_event WHERE status<>'SENT')+(SELECT COUNT(*) FROM hotel_db.outbox_event WHERE status<>'SENT')+(SELECT COUNT(*) FROM pay_db.outbox_event WHERE status<>'SENT');"
                    $pending=[long]((Sql $pendingSql)-join '')
                    $initialPending=$pending
                    $drainLimitSeconds = if ($Diagnostic) { 0 } else { 90 }
                    Write-Host "Post-load outbox pending=$pending; drain observation limit=$drainLimitSeconds seconds."
                    while($pending -gt 0 -and $drainClock.Elapsed.TotalSeconds -lt $drainLimitSeconds){
                        Start-Sleep -Seconds 2
                        $pending=[long]((Sql $pendingSql)-join '')
                    }
                    $drainClock.Stop()
                    $outboxDrained=$pending -eq 0
                    @{initialPending=$initialPending;remaining=$pending;waitSeconds=$drainClock.Elapsed.TotalSeconds;drained=$outboxDrained;limitSeconds=$drainLimitSeconds;diagnostic=[bool]$Diagnostic} |
                        ConvertTo-Json | Set-Content (Join-Path $roundDir 'outbox-drain.json')
                }
                $invariants = @(Sql (Get-Content 'tests/sql/invariants.sql' -Raw))
                $invariants | Set-Content (Join-Path $roundDir 'invariants.tsv')
                $invariantsPassed = $invariants.Count -eq 10 -and @($invariants | Where-Object {$_ -notmatch "`t0$"}).Count -eq 0
                $linksComplete = $true
                if ($Scenario -eq 'P01') {
                    @(Sql "SELECT id,user_id,request_id,status,COALESCE(failure_code,''),COALESCE(room_id,0),COALESCE(attempt_token,''),processing_deadline_ms,COALESCE(attempt_deadline_ms,0),release_pending FROM reserve_db.booking_request WHERE user_id BETWEEN 1001 AND 1120 AND status<>'SUCCEEDED' ORDER BY id;") |
                        Set-Content (Join-Path $roundDir 'incomplete-request-details.tsv') -Encoding UTF8
                    $linked = (Sql 'SELECT COUNT(*) FROM reserve_db.booking_request b JOIN reserve_db.orders o ON o.booking_request_id=b.id AND o.order_no=b.order_no JOIN reserve_db.room_occupancy r ON r.order_id=o.id AND r.active=TRUE WHERE b.status=''SUCCEEDED'' AND b.user_id BETWEEN 1001 AND 1120;') -join ''
                    $linked | Set-Content (Join-Path $roundDir 'linked-orders.txt')
                    @(Sql "SELECT user_id,request_id,status,COALESCE(order_no,''),COALESCE(failure_code,'') FROM reserve_db.booking_request WHERE user_id BETWEEN 1001 AND 1120 ORDER BY id;") |
                        Set-Content (Join-Path $roundDir 'request-outcomes.tsv')
                    $linksComplete = [long]$linked -eq ($warmCount+$sampleCount)
                }
                $dataOk = $invariantsPassed -and $linksComplete
                $warm = Get-Content (Join-Path $roundDir 'warmup-summary.json') -Raw | ConvertFrom-Json
                $measurement = Get-Content (Join-Path $roundDir 'measurement-summary.json') -Raw | ConvertFrom-Json
                $pass = Test-PerfRound $Scenario $dataOk $outboxDrained $warm $measurement $mode $ratio ([bool]$Smoke) ([bool]$Stress)
                $diagnosticWorkloadOk = $Diagnostic -and $dataOk -and $warm.checks.complete_workload -and $warm.checks.all_requests_successful -and $measurement.functional_passed
                $stressWorkloadOk = $Stress -and $pass
                $classification = Get-PerfOutcome ([bool]$Smoke) ([bool]$Diagnostic) ([bool]$pass) ([bool]$Stress)
                $pass = $classification.passed
                @{round=$round;cache=$mode;smoke=[bool]$Smoke;diagnostic=[bool]$Diagnostic;stress=[bool]$Stress;stressWorkloadSucceeded=[bool]$stressWorkloadOk;diagnosticWorkloadSucceeded=[bool]$diagnosticWorkloadOk;formalAcceptanceEligible=$classification.formalAcceptanceEligible;passed=[bool]$pass;dataConsistent=$dataOk;invariantsPassed=$invariantsPassed;requestOrderLinksComplete=$linksComplete;outboxDrained=$outboxDrained;criteriaVersion=$loadSpec.criteriaVersion;warmupAllSuccessful=$warm.checks.all_requests_successful;warmup=$warm;measurement=$measurement} | ConvertTo-Json -Depth 8 -Compress | Add-Content (Join-Path $report 'results.jsonl')
                if ($Diagnostic) { Write-Host "Diagnostic workload captured=$diagnosticWorkloadOk (not performance acceptance). Evidence: $roundDir" }
                elseif ($Stress) { Write-Host "Stress workload captured=$stressWorkloadOk (not formal performance acceptance). Evidence: $roundDir" }
                else { Write-Host "Perf round $mode-$round passed=$pass. Evidence: $roundDir" }
            } catch {
                $runFailure = $_
                $_ | Out-String | Set-Content (Join-Path $roundDir 'failure-error.log')
                # Preserve server-side state even when the client workload is interrupted.
                try {
                    @(Sql (Get-Content 'tests/sql/invariants.sql' -Raw)) | Set-Content (Join-Path $roundDir 'failure-invariants.tsv')
                    @(Sql "SELECT status,COUNT(*) FROM reserve_db.booking_request WHERE user_id BETWEEN 1001 AND 1120 GROUP BY status;") |
                        Set-Content (Join-Path $roundDir 'failure-request-states.tsv')
                } catch { $_ | Out-String | Set-Content (Join-Path $roundDir 'failure-snapshot-error.log') }
                throw $runFailure
            } finally {
                if ($ContainerLoad) {
                    try { Stop-ContainerLoad $project $roundDir }
                    catch { $_ | Out-String | Set-Content (Join-Path $roundDir 'container-driver-cleanup-error.log'); Write-Warning 'Owned diagnostic driver cleanup failed; see container-driver-cleanup-error.log.' }
                }
                Save-ComposeState
                Save-SqlProfile 'before-cleanup'
                Save-ContainerMemory 'before-cleanup'
                if ($JvmProfile) {
                    # Finish the recording while MySQL and the broker remain available to shutdown hooks.
                    try { Invoke-ComposeStep 'flight-stop' @('stop','-t','30','reserve-service') }
                    catch { $_ | Out-String | Set-Content (Join-Path $roundDir 'flight-stop-error.log'); Write-Warning 'Reserve shutdown failed; the flight recording may be incomplete.' }
                }
                if ($TransactionProfile) {
                    try { Invoke-ComposeStep 'transaction-stop' @('stop','-t','30','reserve-service') }
                    catch { $_ | Out-String | Set-Content (Join-Path $roundDir 'transaction-stop-error.log'); Write-Warning 'Reserve shutdown failed; transaction probe may be incomplete.' }
                }
                try {
                    $ErrorActionPreference = 'Continue'
                    & docker @compose logs --no-color --timestamps 1> (Join-Path $roundDir 'services.log') 2> (Join-Path $roundDir 'services-stderr.log')
                } finally { $ErrorActionPreference = 'Stop' }
                if (Test-Path (Join-Path $roundDir 'services-stderr.log')) {
                    Get-Content (Join-Path $roundDir 'services-stderr.log') | Add-Content (Join-Path $roundDir 'services.log') -Encoding UTF8
                }
                try { Invoke-ComposeStep 'cleanup' @('down','--volumes') }
                catch { Write-Warning "Cleanup failed for isolated project $project; see cleanup-stderr.log" }
                $compose=$null
                foreach($name in @('tokens.json','all.csv','warmup.csv','measurement.csv','load.csv')){Remove-Item -LiteralPath (Join-Path $roundDir $name) -ErrorAction SilentlyContinue}
            }
            if (Test-StopAfterPerfRound $Scenario ([bool]$Smoke) ([bool]$Diagnostic) ([bool]$Stress) ([bool]$pass)) {
                Write-Host "Stopped after failed P01 round $round; measurements and cleanup evidence are preserved. Three successful rounds are still required."
                break
            }
        }
    }
    $outcomes = @(Get-Content (Join-Path $report 'results.jsonl') | ForEach-Object { $_ | ConvertFrom-Json })
    if ($Diagnostic) {
        if ($TransactionProfile) {
            Checked $Python @('tests/perf/transaction-profile.py',$report,'--output',(Join-Path $transactionDirectory 'summary.json'))
        }
        if ($JvmProfile) {
            $recording = Join-Path $flightDirectory 'reserve.jfr'
            if (!(Test-Path -LiteralPath $recording)) { throw "Missing flight recording after reserve shutdown: $recording" }
            $jtlRows = @(Import-Csv (Join-Path $report 'off-1/load.jtl'))
            $first = [long]($jtlRows | ForEach-Object { [long]$_.timeStamp } | Measure-Object -Minimum).Minimum
            $last = [long]($jtlRows | ForEach-Object { [long]$_.timeStamp + [long]$_.elapsed } | Measure-Object -Maximum).Maximum
            Checked (Join-Path $env:JAVA_HOME 'bin/java.exe') @('-cp',$flightJar,'com.stayora.perf.FlightProbe','--read',$recording,"$first","$last") |
                Out-File (Join-Path $flightDirectory 'events.tsv') -Encoding UTF8
            Checked $Python @('tests/perf/flight-profile.py',(Join-Path $flightDirectory 'events.tsv'),'--output',(Join-Path $flightDirectory 'summary.json'))
        }
        $artifacts = Test-DiagnosticArtifacts (Join-Path $report 'off-1')
        $captureOk = $artifacts.valid -and @($outcomes | Where-Object { !$_.diagnosticWorkloadSucceeded }).Count -eq 0
        @{captureSucceeded=$captureOk;formalPerformanceAccepted=$false;javaThreadDumps=$artifacts.javaThreadDumps;sqlSnapshots=$artifacts.sqlSnapshots} |
            ConvertTo-Json | Set-Content (Join-Path $report 'diagnostic-summary.json') -Encoding UTF8
        if (!$captureOk) { throw "Diagnostic capture incomplete. Review workload, SQL snapshots and Java logs: $report" }
        Write-Host "Diagnostic capture completed (not formal performance acceptance). Evidence: $report"
    } elseif ($Stress) {
        $stressOk = $outcomes.Count -eq $Rounds -and @($outcomes | Where-Object { !$_.stressWorkloadSucceeded }).Count -eq 0
        @{captureSucceeded=$stressOk;formalPerformanceAccepted=$false;criteriaVersion=$loadSpec.criteriaVersion;targetQps=200;rounds=$outcomes.Count} |
            ConvertTo-Json | Set-Content (Join-Path $report 'stress-summary.json') -Encoding UTF8
        if (!$stressOk) { throw "Stress workload correctness or drain checks failed. Measurements preserved: $report" }
        Write-Host "200 QPS stress observations completed; this is not formal performance acceptance. Evidence: $report"
    } else {
        if ($Scenario -eq 'P01' -and !$Smoke) {
            $acceptance = Get-P01AcceptanceSummary $outcomes $loadSpec.criteriaVersion
            $passedRounds=$acceptance.passedRounds
            $acceptance |
                ConvertTo-Json | Set-Content (Join-Path $report 'acceptance-summary.json') -Encoding UTF8
            if (!$acceptance.formalPerformanceAccepted -and $passedRounds -eq $outcomes.Count) { Write-Host "Per-round checks passed; P01 phase acceptance still requires three rounds in one fixed configuration ($passedRounds/3)." }
        }
        if (@($outcomes | Where-Object { !$_.passed }).Count -gt 0) { throw "Performance checks did not pass. Measurements preserved: $report" }
        Write-Host "Performance run completed. Review results.jsonl (smoke results are not formal acceptance): $report"
    }
} catch {
    $fatalFailure = $_
    if ($report -and (Test-Path -LiteralPath $report -PathType Container)) {
        try { $fatalFailure | Out-String | Set-Content (Join-Path $report 'failure-error.log') -Encoding UTF8 }
        catch { Write-Warning 'Could not save the top-level performance failure; the original error follows.' }
    }
    throw $fatalFailure
} finally {
    if ($loadProcess) { if (!$loadProcess.HasExited) { $loadProcess.Kill(); $loadProcess.WaitForExit() }; $loadProcess.Dispose() }
    foreach ($name in $saved.Keys) { [Environment]::SetEnvironmentVariable($name,$saved[$name],'Process') }
    Pop-Location
}
