[CmdletBinding()]
param([ValidateRange(1024,65535)][int]$UserPort=48081,
      [ValidateRange(1024,65535)][int]$MarketingPort=48085)
$ErrorActionPreference='Stop'
. (Join-Path $PSScriptRoot 'file-hash.ps1')
$root=Split-Path -Parent $PSScriptRoot
Push-Location $root
$saved=@{};$compose=$null;$http=$null;$evidence=$null
function Checked([string]$Executable,[string[]]$Arguments){& $Executable @Arguments;if($LASTEXITCODE -ne 0){throw "$Executable failed with exit code $LASTEXITCODE"}}
function Require($Condition,[string]$Label){if(!$Condition){throw "FAIL $Label"};"PASS $Label" | Tee-Object -FilePath (Join-Path $evidence 'results.log') -Append | Out-Host}
function Sql([string]$Query){$value=@($Query | & docker @compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --protocol=socket -uroot -N -B');if($LASTEXITCODE -ne 0){throw 'P04 SQL failed'};$value}
function Call([string]$Uri,[string]$Method='GET',[string]$Token=$a,$Body=$null,[string]$Key=''){
    $request=[Net.Http.HttpRequestMessage]::new([Net.Http.HttpMethod]::new($Method),$Uri)
    if($Token){$request.Headers.Add('Authorization',"Bearer $Token")}
    if($Key){$request.Headers.Add('Idempotency-Key',$Key)}
    if($null -ne $Body){$request.Content=[Net.Http.StringContent]::new(($Body | ConvertTo-Json -Compress),[Text.Encoding]::UTF8,'application/json')}
    $clock=[Diagnostics.Stopwatch]::StartNew();$response=$null
    try{
        $response=$http.SendAsync($request).GetAwaiter().GetResult()
        $text=$response.Content.ReadAsStringAsync().GetAwaiter().GetResult();$bodyObject=$null
        if($text){try{$bodyObject=$text | ConvertFrom-Json}catch{}}
        $clock.Stop()
        @{phase=$phase;uri=$Uri;method=$Method;status=[int]$response.StatusCode;elapsedMs=$clock.ElapsedMilliseconds;asOf=$bodyObject.asOf;stale=$bodyObject.stale;businessStatus=$bodyObject.status;code=$bodyObject.code;error=$bodyObject.error;message=$bodyObject.message} |
            ConvertTo-Json -Compress | Add-Content (Join-Path $evidence 'http-calls.jsonl')
        [pscustomobject]@{Status=[int]$response.StatusCode;Body=$bodyObject;ElapsedMs=$clock.ElapsedMilliseconds}
    }finally{if($response){$response.Dispose()};$request.Dispose()}
}
function Ready([string[]]$Nodes){foreach($node in $Nodes){$deadline=(Get-Date).AddSeconds(120);$ready=$false;do{try{$r=Call "$node/actuator/health" 'GET' ''; $ready=$r.Status -eq 200 -and $r.Body.status -eq 'UP'}catch{};if(!$ready){Start-Sleep -Seconds 1}}until($ready -or (Get-Date) -ge $deadline);Require $ready "healthy $node"}}
function Calendar([long]$Type,[int]$Day){"$hotel/room-types/$Type/calendar?startDate=$($today.AddDays($Day).ToString('yyyy-MM-dd'))&endDate=$($today.AddDays($Day+1).ToString('yyyy-MM-dd'))"}
function Wire([string]$Mode=''){
    $arguments=@('exec','-T','fault-peer','java','-Xms8m','-Xmx32m','-cp','/probe','FaultPeer')
    if($Mode){$arguments+=@('mode',$Mode)}else{$arguments+='stats'}
    $reply=(& docker @compose @arguments)-join ''
    if($LASTEXITCODE -ne 0 -or !$reply.StartsWith('200 ')){throw "Fault proxy control failed: $reply"}
    $reply.Substring(4) | ConvertFrom-Json
}
function Save-Wire([string]$Label){$stats=Wire;$stats | ConvertTo-Json -Depth 6 | Set-Content (Join-Path $evidence "wire-$Label.json");$stats}
function Wait-Proxy{
    $deadline=(Get-Date).AddSeconds(30);$ready=$false
    do{try{$stats=Wire;$ready=$stats.mode -eq 'pass' -and [bool]$stats.instanceId}catch{};if(!$ready){Start-Sleep -Milliseconds 200}}until($ready -or (Get-Date) -ge $deadline)
    Require $ready 'fault proxy ready in pass mode'
}
function Blocked([string]$HostUrl,[string]$Resource){
    $r=Call "$HostUrl/actuator/metrics/stayora.traffic.blocked?tag=$([Uri]::EscapeDataString('resource:'+$Resource))" 'GET' $operator
    if($r.Status -eq 404){return 0}
    Require ($r.Status -eq 200) "blocked metric readable for $Resource"
    [double]($r.Body.measurements | Where-Object statistic -eq 'COUNT' | Select-Object -First 1).value
}
function Write-TrafficCompose([int]$Hot,[int]$Minimum){
    $lines=@('services:', '  fault-peer:', '    build:', '      context: .', '      dockerfile: reserve-service/Dockerfile',
        "    entrypoint: ['java','-Xms16m','-Xmx64m','-cp','/probe','FaultPeer','serve','18183','http://reserve-service:18183','http://pay-service:18184']",
        "    volumes: ['$($classes.Replace('\','/')):/probe:ro']",'    mem_limit: 256m')
    foreach($service in @('hotel-service','reserve-service','pay-service')){
        $lines+=@("  ${service}:",'    environment:',"      MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE: 'health,metrics'",
            "      STAYORA_TRAFFIC_ENABLED: 'true'","      STAYORA_BOOKING_QPS: '1000'","      STAYORA_BOOKING_HOT_QPS: '$Hot'",
            "      STAYORA_CALENDAR_QPS: '1000'","      STAYORA_CALENDAR_HOT_QPS: '$Hot'","      STAYORA_CIRCUIT_MIN_REQUESTS: '$Minimum'","      STAYORA_CIRCUIT_WINDOW_SECONDS: '3'")
        if($service -eq 'reserve-service'){$lines+="      STAYORA_PAY_URL: 'http://fault-peer:18183'"}
        else{$lines+="      STAYORA_RESERVE_URL: 'http://fault-peer:18183'"}
        if($service -eq 'hotel-service'){$lines+="      STAYORA_HOTEL_CACHE_ENABLED: 'true'"}
    }
    [IO.File]::WriteAllLines($override,$lines)
    [IO.File]::WriteAllLines((Join-Path $evidence "traffic-$phase.compose.yml"),$lines)
    @{hotspotQps=$Hot;globalQps=1000;circuitMinimum=$Minimum;circuitOpenSeconds=3;maintenanceTaskRunning=$false;proxyCounterScope='per-process instanceId'} |
        ConvertTo-Json | Set-Content (Join-Path $evidence "configuration-$phase.json")
}
function New-Order([string]$Key,[int]$Day){
    $body=@{hotelId=1;roomTypeId=101;checkInDate=$today.AddDays($Day).ToString('yyyy-MM-dd');checkOutDate=$today.AddDays($Day+1).ToString('yyyy-MM-dd')}
    $r=Call "$reserve/reservations" 'POST' $a $body $Key
    Require ($r.Status -eq 201 -and $r.Body.status -eq 'PENDING_PAYMENT') "created pending order $Key"
    $r.Body
}
try{
    if(Test-Path '.tools/temurin8/jdk-8.0.512.9-hotspot/bin/javac.exe'){. ./use-stayora-tools.ps1}
    $stamp=Get-Date -Format 'yyyyMMdd-HHmmss-fff';$project="stayora-p04-$stamp"
    $evidence=Join-Path $root "evidence/phase8/p04-$stamp"
    $classes=Join-Path $evidence 'proxy-classes';New-Item -ItemType Directory -Force $classes | Out-Null
    & git rev-parse HEAD | Set-Content (Join-Path $evidence 'git-revision.txt')
    & git diff --binary | Set-Content (Join-Path $evidence 'working-tree.patch') -Encoding UTF8
    foreach($source in @('scripts/verify-phase8-traffic.ps1','tests/faults/FaultPeer.java','tests/sql/invariants.sql')){
        Copy-Item -LiteralPath $source -Destination (Join-Path $evidence (Split-Path $source -Leaf))
    }
    Checked (Join-Path $env:JAVA_HOME 'bin/javac.exe') @('-encoding','UTF-8','-d',$classes,'tests/faults/FaultPeer.java')
    try{$ErrorActionPreference='Continue';& (Join-Path $env:JAVA_HOME 'bin/java.exe') '-Djava.awt.headless=true' -cp $classes FaultPeer self-test > (Join-Path $evidence 'proxy-self-test.log') 2>&1;$probeExit=$LASTEXITCODE}finally{$ErrorActionPreference='Stop'}
    if($probeExit -ne 0){throw "Proxy self-test failed: $evidence/proxy-self-test.log"}
    try{$ErrorActionPreference='Continue';& ./mvnw.cmd -B -ntp verify > (Join-Path $evidence 'build.log') 2>&1;$buildExit=$LASTEXITCODE}finally{$ErrorActionPreference='Stop'}
    if($buildExit -ne 0){throw "Build failed: $evidence/build.log"}
    $artifacts=@('scripts/verify-phase8-traffic.ps1','tests/faults/FaultPeer.java','tests/sql/invariants.sql','compose.yml')
    $artifacts+=@('user-service','hotel-service','reserve-service','pay-service','marketing-service' | ForEach-Object {"$_/target/app.jar"})
    @($artifacts | ForEach-Object {@{path=$_;sha256=(Get-StayoraFileHash -LiteralPath $_ -Algorithm SHA256).Hash}}) | ConvertTo-Json | Set-Content (Join-Path $evidence 'source-hashes.json')
    $settings=@{
        STAYORA_PROFILE='test,demo';STAYORA_JWT_SECRET=([Guid]::NewGuid().ToString('N')+[Guid]::NewGuid().ToString('N'))
        STAYORA_CATALOG_SECRET=([Guid]::NewGuid().ToString('N')+[Guid]::NewGuid().ToString('N'))
        STAYORA_PAYMENT_SECRET=([Guid]::NewGuid().ToString('N')+[Guid]::NewGuid().ToString('N'))
        STAYORA_PROVIDER_SECRET=([Guid]::NewGuid().ToString('N')+[Guid]::NewGuid().ToString('N'))
        STAYORA_DEMO_PASSWORD=[Guid]::NewGuid().ToString('N');STAYORA_MQ_ENABLED='true';STAYORA_TRAFFIC_ENABLED='true'
        STAYORA_ES_SEARCH_ENABLED='false';STAYORA_ARCHIVE_ENABLED='false';STAYORA_PAYMENT_WINDOW_MS='300000'
        STAYORA_MYSQL_PORT='53306';STAYORA_REDIS_STATE_PORT='56379';STAYORA_REDIS_CACHE_PORT='56380'
        STAYORA_USER_PORT="$UserPort";STAYORA_HOTEL_PORT='58082';STAYORA_RESERVE_PORT='58083';STAYORA_PAY_PORT='58084';STAYORA_MARKETING_PORT="$MarketingPort";STAYORA_TASK_PORT='58086'
    }
    foreach($name in $settings.Keys){$saved[$name]=[Environment]::GetEnvironmentVariable($name,'Process');[Environment]::SetEnvironmentVariable($name,$settings[$name],'Process')}
    $override=Join-Path $evidence 'traffic.compose.yml';$phase='rate';Write-TrafficCompose 1 100
    $compose=@('compose','--env-file','.env.test.example','-p',$project,'-f','compose.yml','-f',$override,'--profile','apps')
    Checked docker ($compose+@('up','-d','--wait','--wait-timeout','240','mysql','redis-state','redis-cache','rocketmq-broker'))
    Checked docker ($compose+@('exec','-T','rocketmq-broker','sh','/stayora/create-event-topics.sh'))
    $apps=@('user-service','reserve-service','pay-service','hotel-service','marketing-service','fault-peer')
    Checked docker ($compose+@('up','-d','--build')+$apps)
    Add-Type -AssemblyName System.Net.Http
    $handler=[Net.Http.HttpClientHandler]::new();$handler.UseProxy=$false;$http=[Net.Http.HttpClient]::new($handler);$http.Timeout=[TimeSpan]::FromSeconds(12)
    $user="http://127.0.0.1:$UserPort";$hotel='http://127.0.0.1:58082';$reserve='http://127.0.0.1:58083';$pay='http://127.0.0.1:58084';$marketing="http://127.0.0.1:$MarketingPort"
    Ready @($user,$hotel,$reserve,$pay,$marketing)
    $today=[TimeZoneInfo]::ConvertTimeBySystemTimeZoneId([DateTimeOffset]::UtcNow,'China Standard Time').Date
    $a=(Call "$user/auth/login" 'POST' '' @{username='demo-user-a';password=$env:STAYORA_DEMO_PASSWORD}).Body.accessToken
    $operator=(Call "$user/auth/login" 'POST' '' @{username='demo-operator';password=$env:STAYORA_DEMO_PASSWORD}).Body.accessToken
    Require ($a -and $operator) 'demo and operator login'
    Require ((Call "$hotel/operator/catalog/sync" 'POST' $operator).Body.status -eq 'APPLIED') 'catalog reaches real reserve through proxy'
    $key="p04-$stamp-a";$first=New-Order $key 1;$number=$first.orderNo
    $blocked=0
    $body=@{hotelId=1;roomTypeId=101;checkInDate=$today.AddDays(1).ToString('yyyy-MM-dd');checkOutDate=$today.AddDays(2).ToString('yyyy-MM-dd')}
    for($i=0;$i -lt 10;$i++){$r=Call "$reserve/reservations" 'POST' $a $body $key;Require ($r.Status -in @(200,429)) 'booking replay is successful or explicitly rate limited';if($r.Status -eq 429){$blocked++}}
    Require ($blocked -gt 0 -and (Blocked $reserve 'stayora.booking') -gt 0) 'booking hotspot produces observed 429 blocks'
    Require (((Sql "SELECT COUNT(*) FROM reserve_db.orders WHERE order_no='$number'") -join '') -eq '1') 'rate-limit replay creates exactly one order'
    $uri=Calendar 101 10;$blocked=0
    for($i=0;$i -lt 10;$i++){$r=Call $uri;Require ($r.Status -in @(200,429)) 'calendar burst is successful or explicitly rate limited';if($r.Status -eq 429){$blocked++}}
    Require ($blocked -gt 0 -and (Blocked $hotel 'stayora.calendar') -gt 0) 'calendar hotspot produces observed 429 blocks'
    Require ((Call (Calendar 201 10)).Status -eq 200) 'another room type remains available'
    $phase='transport';$null=Wire 'drop';$before=Save-Wire 'drop-before'
    Require ((Call "$pay/orders/$number/payment" 'POST').Status -eq 503) 'unknown metadata response fails payment entry explicitly'
    $after=Save-Wire 'drop-after';Require ($after.instanceId -eq $before.instanceId -and ($after.readAttempts-$before.readAttempts) -eq 1) 'payment entry performs one actual outbound attempt on dropped response'
    Require (((Sql "SELECT COUNT(*) FROM pay_db.payment_order WHERE order_no='$number'") -join '') -eq '0') 'failed payment entry creates no payment intent'
    Start-Sleep -Milliseconds 1100
    $null=Wire 'slow';$before=Save-Wire 'slow-before'
    $r=Call (Calendar 201 12)
    Require ($r.Status -eq 503 -and $r.ElapsedMs -lt 4000) 'slow source respects bounded read failure'
    $after=Save-Wire 'slow-after';Require ($after.instanceId -eq $before.instanceId -and ($after.readAttempts-$before.readAttempts) -eq 2) 'idempotent calendar read retries exactly once on actual transport timeout'
    $null=Wire 'pass';$phase='circuit';Write-TrafficCompose 1000 3
    Checked docker ($compose+@('up','-d','--force-recreate','--no-deps','hotel-service','reserve-service','pay-service'))
    Ready @($hotel,$reserve,$pay)
    # Restart (not recreate) keeps the proxy address stable and drops cached upstream DNS/connections.
    $previousProxy=Save-Wire 'before-proxy-restart'
    Checked docker ($compose+@('restart','fault-peer'));Wait-Proxy
    $newProxy=Save-Wire 'after-proxy-restart'
    Require ($newProxy.instanceId -ne $previousProxy.instanceId -and $newProxy.readAttempts -eq 0 -and $newProxy.writeAttempts -eq 0) 'phase switch restarts proxy after upstream recreation with a new counter epoch'
    Checked docker ($compose+@('stop','pay-service','marketing-service'))
    $second=New-Order "p04-$stamp-b" 2
    Require (((Sql "SELECT COUNT(*) FROM pay_db.payment_order WHERE order_no='$($second.orderNo)'") -join '') -eq '0') 'booking commits locally while payment and marketing are unavailable'
    Checked docker ($compose+@('start','pay-service','marketing-service'));Ready @($pay,$marketing)
    $recentUri=Calendar 101 13;$oldUri=Calendar 101 14
    $before=Save-Wire 'fixture-before';$recent=Call $recentUri;$after=Save-Wire 'fixture-after'
    Require ($recent.Status -eq 200 -and !$recent.Body.stale -and $after.instanceId -eq $before.instanceId -and $after.readAttempts -gt $before.readAttempts) 'recent snapshot fixture is fresh and reaches recreated upstream'
    $null=Wire 'aged';$old=Call $oldUri
    Require ($old.Status -eq 200 -and [DateTimeOffset]$old.Body.asOf -lt [DateTimeOffset]::UtcNow.AddSeconds(-120)) 'expired snapshot fixture preserves source asOf'
    $null=Wire 'fail'
    Checked docker ($compose+@('exec','-T','redis-cache','redis-cli','FLUSHDB'))
    Start-Sleep -Seconds 6
    $fallback=Call $recentUri
    Require ($fallback.Status -eq 200 -and $fallback.Body.stale -and $fallback.Body.asOf -eq $recent.Body.asOf) 'outage returns bounded stale snapshot with original asOf'
    $before=Save-Wire 'circuit-before';$blockedBefore=Blocked $hotel 'catalog.read'
    for($i=20;$i -lt 28;$i++){Require ((Call (Calendar 201 $i)).Status -eq 503) 'missing snapshot cannot produce fake query success'}
    $after=Save-Wire 'circuit-after';$blockedAfter=Blocked $hotel 'catalog.read'
    Require ($after.instanceId -eq $before.instanceId -and $blockedAfter -gt $blockedBefore -and ($after.readAttempts-$before.readAttempts) -lt 8) 'open circuit blocks calls before the actual peer'
    Require ((Call $oldUri).Status -eq 503) 'snapshot older than 120 seconds cannot be used for degradation'
    $null=Wire 'pass';Start-Sleep -Seconds 4
    $before=Save-Wire 'recovery-before';$recovered=Call $recentUri;$after=Save-Wire 'recovery-after'
    Require ($recovered.Status -eq 200 -and !$recovered.Body.stale -and $recovered.Body.asOf -ne $recent.Body.asOf -and $after.instanceId -eq $before.instanceId -and $after.readAttempts -gt $before.readAttempts) 'half-open probe reaches recovered peer and restores fresh response'
    $phase='write-unknown';Require ((Call "$pay/orders/$number/payment" 'POST').Status -eq 200) 'payment intent is created after dependency recovery'
    $null=Wire 'drop-write';Require ((Call "$reserve/orders/$number/cancel" 'POST').Body.status -eq 'CANCELLED') 'cancellation commits local terminal state'
    $before=Save-Wire 'write-before';Require ((Call "$reserve/operator/orders/$number/deliver-effects" 'POST' $operator).Status -eq 503) 'lost response leaves an explicit pending effect'
    $after=Save-Wire 'write-after';Require ($after.instanceId -eq $before.instanceId -and ($after.writeAttempts-$before.writeAttempts) -eq 1) 'write RPC is not automatically retried after upstream commit and response loss'
    Require (((Sql "SELECT status FROM pay_db.payment_order WHERE order_no='$number'") -join '') -eq 'CLOSED') 'actual payment close committed despite unknown response'
    Require (((Sql "SELECT COUNT(*) FROM reserve_db.order_effect e JOIN reserve_db.orders o ON o.id=e.order_id WHERE o.order_no='$number' AND e.effect_type='CLOSE_PAYMENT' AND e.done=FALSE") -join '') -eq '1') 'unknown close remains recoverable instead of acknowledged'
    $null=Wire 'pass';Require ((Call "$reserve/operator/orders/$number/deliver-effects" 'POST' $operator).Status -eq 204) 'explicit compensation confirms the idempotent close'
    $before=Save-Wire 'replay-before';Require ((Call "$reserve/operator/orders/$number/deliver-effects" 'POST' $operator).Status -eq 204) 'completed compensation can be replayed safely'
    $after=Save-Wire 'replay-after';Require ($after.instanceId -eq $before.instanceId -and $after.writeAttempts -eq $before.writeAttempts) 'completed compensation does not call the peer again'
    $null=Call "$reserve/orders/$($second.orderNo)/cancel" 'POST'
    Require ((Call "$reserve/operator/orders/$($second.orderNo)/deliver-effects" 'POST' $operator).Status -eq 204) 'dependency-outage booking cleans up after recovery'
    $invariants=@(Sql (Get-Content tests/sql/invariants.sql -Raw));$invariants | Set-Content (Join-Path $evidence 'invariants.tsv')
    Require ($invariants.Count -eq 10 -and @($invariants | Where-Object {$_ -notmatch "`t0$"}).Count -eq 0) 'all ten cross-service invariants hold after fault recovery'
    $null=Save-Wire 'final'
    @{passed=$true;checks=@(Select-String (Join-Path $evidence 'results.log') -Pattern '^PASS ').Count;scope='P04 deterministic deployed faults; controlled maintenance; not throughput acceptance'} | ConvertTo-Json | Set-Content (Join-Path $evidence 'summary.json')
    Write-Host "P04 deployed fault checks passed. Evidence: $evidence"
}catch{if($evidence){$_ | Out-String | Set-Content (Join-Path $evidence 'failure-error.log')};throw}
finally{
    if($http){$http.Dispose()}
    if($compose){& docker @compose logs --no-color --tail 300 2>&1 | Out-File (Join-Path $evidence 'services.log');& docker @compose down --volumes}
    foreach($name in $saved.Keys){[Environment]::SetEnvironmentVariable($name,$saved[$name],'Process')}
    Pop-Location
}
