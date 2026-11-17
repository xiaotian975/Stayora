# Runs inside check-phase2-booking.ps1 against its isolated Redis instance.
function Load-Lua([string]$Path) {
    $sha = Get-Content $Path -Raw | & docker @compose exec -T redis-state redis-cli --raw -x SCRIPT LOAD
    if ($LASTEXITCODE -ne 0 -or $sha -notmatch '^[a-f0-9]{40}$') { throw "Could not load $Path" }
    $sha
}

$holdSha = Load-Lua 'reserve-service/src/main/resources/redis/hold.lua'
$releaseSha = Load-Lua 'reserve-service/src/main/resources/redis/release.lua'
$origin = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() + 86400000
$deadline = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() + 60000
$tokenOne = [Guid]::NewGuid().ToString()
$tokenTwo = [Guid]::NewGuid().ToString()
$slot = 'booking:{test:lua}:edge'
$markerOne = 'booking:{test:lua}:attempt:one'
$markerTwo = 'booking:{test:lua}:attempt:two'
$right = $origin + 200
$next = $right + 100

Require ((Redis EVALSHA $holdSha 2 $markerOne $slot $tokenOne $deadline $origin $right) -eq 'HELD') 'Lua holds interval'
Require ((Redis EVALSHA $holdSha 2 $markerOne $slot $tokenOne $deadline $origin $right) -eq 'HELD' -and
    (Redis ZCARD $slot) -eq '1') 'Lua token replay writes once'
Require ((Redis EVALSHA $holdSha 2 $markerTwo $slot $tokenTwo $deadline ($right - 1) $next) -eq 'CONFLICT') 'Lua rejects a one millisecond intersection'
Require ((Redis EVALSHA $holdSha 2 $markerTwo $slot $tokenTwo $deadline $right $next) -eq 'HELD') 'Lua accepts touching endpoints'
Require ((Redis EVALSHA $releaseSha 2 $markerOne $slot $tokenOne $deadline $origin $right) -eq 'RELEASED') 'exact release'
Require ((Redis EVALSHA $releaseSha 2 $markerOne $slot $tokenOne $deadline $origin $right) -eq 'RELEASED' -and
    (Redis ZCARD $slot) -eq '1') 'repeating old release keeps the other hold'
Require ((Redis EVALSHA $holdSha 2 $markerOne $slot $tokenOne $deadline $origin $right) -eq 'EXPIRED') 'release marker blocks delayed write'
Require ((Redis EVALSHA $holdSha 2 $markerOne $slot $tokenOne 1 $origin $right) -eq 'EXPIRED') 'Redis time rejects past deadline'

$emptySlice = 'booking:{test:lua}:empty-slice'
$third = [Guid]::NewGuid().ToString()
Require ((Redis EVALSHA $holdSha 3 'booking:{test:lua}:attempt:three' $emptySlice $slot $third $deadline $origin $right ($right + 1) $next) -eq 'CONFLICT' -and
    (Redis ZCARD $emptySlice) -eq '0') 'a conflict on the second date writes no first slice'

$random = [Random]::new(42)
for ($i = 0; $i -lt 14; $i++) {
    $testStart = $origin + $random.Next(0, 400)
    $testEnd = $testStart + $random.Next(1, 120)
    $wanted = if ($right -lt $testEnd -and $testStart -lt $next) { 'CONFLICT' } else { 'HELD' }
    $token = [Guid]::NewGuid().ToString()
    $marker = "booking:{test:lua}:random:$i"
    $received = Redis EVALSHA $holdSha 2 $marker $slot $token $deadline $testStart $testEnd
    if ($received -ne $wanted) { throw "Random interval $i expected $wanted, got $received" }
    if ($received -eq 'HELD') {
        $null = Redis EVALSHA $releaseSha 2 $marker $slot $token $deadline $testStart $testEnd
    }
}
Require $true 'Lua agrees with deterministic randomized half-open reference'

$zone = [TimeSpan]::FromHours(8)
$day = $today.AddDays(47)
$start = [DateTimeOffset]::new($day.AddHours(14), $zone).ToUnixTimeMilliseconds()
$midnight = [DateTimeOffset]::new($day.AddDays(1), $zone).ToUnixTimeMilliseconds()
$end = [DateTimeOffset]::new($day.AddDays(1).AddHours(12), $zone).ToUnixTimeMilliseconds()
$prefix = 'booking:{1:102}:room:1021:'
$firstKey = $prefix + $day.ToString('yyyyMMdd')
$secondKey = $prefix + $day.AddDays(1).ToString('yyyyMMdd')
$interruptedToken = [Guid]::NewGuid().ToString()
$interruptedMarker = $prefix + 'attempt:' + $interruptedToken
$attemptDeadline = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() + 12000
Require ((Redis EVALSHA $holdSha 3 $interruptedMarker $firstKey $secondKey $interruptedToken $attemptDeadline $start $midnight $midnight $end) -eq 'HELD') 'interrupted request hold prepared'
$null = Read-Sql "INSERT INTO booking_request(user_id, request_id, request_digest, owner_token, status, hotel_id, room_type_id, start_ms, end_ms, processing_deadline_ms, room_id, attempt_token, attempt_deadline_ms) VALUES (1,'p2-interrupted',REPEAT('a',64),'$interruptedToken','PROCESSING',1,102,$start,$end,$($attemptDeadline + 10000),1021,'$interruptedToken',$attemptDeadline)"
$limit = (Get-Date).AddSeconds(25)
do {
    $row = Read-Sql "SELECT CONCAT(status,':',release_pending) FROM booking_request WHERE user_id=1 AND request_id='p2-interrupted'"
    if ($row -eq 'ABORTED:0') { break }
    Start-Sleep -Seconds 1
} until ((Get-Date) -ge $limit)
Require ($row -eq 'ABORTED:0' -and (Redis ZCARD $firstKey) -eq '0' -and (Redis ZCARD $secondKey) -eq '0') 'expired request is aborted and both Redis pieces are released'
$recovered = Request "$reserve/reservation-requests/p2-interrupted" -Token $a
Require ($recovered.status -eq 'ABORTED' -and $recovered.code -eq 'ATTEMPT_EXPIRED') 'recovery returns a terminal result'
