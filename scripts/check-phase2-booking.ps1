# Runs inside verify-phase1.ps1 -Phase2 after login and catalog setup.
Add-Type -AssemblyName System.Net.Http
[Net.ServicePointManager]::DefaultConnectionLimit = 128
$handler = [Net.Http.HttpClientHandler]::new()
$handler.UseProxy = $false
$http = [Net.Http.HttpClient]::new($handler)
$http.Timeout = [TimeSpan]::FromSeconds(45)

function New-Booking($Type, $Offset, $Coupon = $null) {
    $input = @{
        hotelId = if ($Type -ge 200) { 2 } else { 1 }
        roomTypeId = $Type
        checkInDate = $today.AddDays($Offset).ToString('yyyy-MM-dd')
        checkOutDate = $today.AddDays($Offset + 1).ToString('yyyy-MM-dd')
    }
    if ($Coupon) { $input.couponCode = $Coupon }
    $input
}

function Start-Booking($Key, $InputData, $Token) {
    $request = [Net.Http.HttpRequestMessage]::new([Net.Http.HttpMethod]::Post, "$reserve/reservations")
    $request.Headers.Add('Authorization', "Bearer $Token")
    $request.Headers.Add('Idempotency-Key', $Key)
    $request.Content = [Net.Http.StringContent]::new((ConvertTo-Json -InputObject $InputData -Compress), [Text.Encoding]::UTF8, 'application/json')
    [pscustomobject]@{ Key = $Key; Request = $request; Task = $http.SendAsync($request) }
}

function Complete-Booking($Job) {
    try {
        $response = $Job.Task.GetAwaiter().GetResult()
        try {
            $status = [int]$response.StatusCode
            $body = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult() | ConvertFrom-Json
            [pscustomobject]@{ Key = $Job.Key; Status = $status; Body = $body }
        } finally { $response.Dispose() }
    } finally { $Job.Request.Dispose() }
}

function Book($Key, $InputData, $Token) {
    Complete-Booking (Start-Booking $Key $InputData $Token)
}

function Batch-Booking($Count, $KeyPrefix, $InputData, $Token, [switch]$SameKey) {
    $jobs = foreach ($i in 1..$Count) {
        $key = if ($SameKey) { $KeyPrefix } else { "$KeyPrefix-$i" }
        Start-Booking $key $InputData $Token
    }
    foreach ($job in $jobs) { Complete-Booking $job }
}

function Read-Sql($Query) {
    $outcome = $Query | & docker @compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --protocol=socket -uroot -N -B reserve_db'
    if ($LASTEXITCODE -ne 0) { throw 'MySQL assertion query failed' }
    $outcome
}

function Redis {
    $reply = & docker @compose exec -T redis-state redis-cli --raw @args
    if ($LASTEXITCODE -ne 0 -or ($reply -match '^ERR ')) { throw "Redis test command failed: $reply" }
    $reply
}

function Require-Competition($Results, [int]$Successes, [string]$Label) {
    $saved = @($Results | Where-Object { $_.Status -eq 201 })
    $unavailable = @($Results | Where-Object { $_.Status -eq 409 -and $_.Body.code -eq 'NO_AVAILABILITY' })
    if ($saved.Count -ne $Successes -or $saved.Count + $unavailable.Count -ne $Results.Count) {
        $Results | Group-Object { "$($_.Status):$($_.Body.code)" } | Select-Object Count,Name | Out-Host
    }
    Require ($saved.Count -eq $Successes -and $saved.Count + $unavailable.Count -eq $Results.Count) $Label
}

try {
    # Observe actual session isolation and the per-room guard held by successful occupancy writers.
    $null = Read-Sql @'
CREATE TABLE p2_booking_lock_probe(order_id BIGINT PRIMARY KEY, isolation_name VARCHAR(64), guard_held BOOLEAN);
DELIMITER //
CREATE TRIGGER p2_probe_occupancy_lock AFTER INSERT ON room_occupancy FOR EACH ROW
BEGIN
  IF NEW.order_id IS NOT NULL THEN
    INSERT INTO p2_booking_lock_probe(order_id,isolation_name,guard_held)
    SELECT NEW.order_id,@@transaction_isolation,EXISTS(
      SELECT 1 FROM performance_schema.data_locks l
      JOIN performance_schema.threads t ON t.THREAD_ID=l.THREAD_ID
      WHERE t.PROCESSLIST_ID=CONNECTION_ID() AND l.OBJECT_SCHEMA=DATABASE()
        AND l.OBJECT_NAME='room_guard' AND l.INDEX_NAME='PRIMARY'
        AND l.LOCK_TYPE='RECORD' AND l.LOCK_STATUS='GRANTED' AND l.LOCK_MODE LIKE 'X%'
        AND l.LOCK_DATA=CAST(NEW.room_id AS CHAR)
    );
  END IF;
END//
DELIMITER ;
'@
    Request "$reserve/orders/00000000-0000-0000-0000-000000000000" -Expected 401
    $one = @(Batch-Booking 100 'p2-single' (New-Booking 102 20) $a)
    Require-Competition $one 1 '100 different requests compete for one physical room'
    $two = @(Batch-Booking 100 'p2-double' (New-Booking 201 23) $a)
    Require-Competition $two 2 '100 different requests compete for two physical rooms'
    Require (@($two | Where-Object { $_.Status -eq 201 } | ForEach-Object { $_.Body.roomId } | Sort-Object -Unique).Count -eq 2) 'different orders use different physical rooms'
    Require ((Book 'p2-later' (New-Booking 102 21) $a).Status -eq 201) 'non-overlapping booking in the same room'

    $sameInput = New-Booking 201 26
    $same = @(Batch-Booking 50 'p2-idempotency' $sameInput $a -SameKey)
    $created = @($same | Where-Object { $_.Status -eq 201 })
    Require ($created.Count -eq 1 -and @($same | Where-Object { $_.Status -notin 200,201,202 }).Count -eq 0) '50 identical requests have exactly one creator'
    $original = $created[0].Body
    $replayed = Book 'p2-idempotency' $sameInput $a
    Require ($replayed.Status -eq 200 -and $replayed.Body.orderNo -eq $original.orderNo) 'same key replays the original order'
    $different = Book 'p2-idempotency' (New-Booking 201 27) $a
    Require ($different.Status -eq 409 -and $different.Body.code -eq 'IDEMPOTENCY_KEY_REUSED') 'same key with different payload rejected'
    Request "$reserve/reservation-requests/p2-idempotency" -Token $b -Expected 404
    Request "$reserve/orders/$($original.orderNo)" -Token $b -Expected 404
    Require ((Request "$reserve/orders/$($original.orderNo)" -Token $a).orderNo -eq $original.orderNo) 'only the order owner reads the order'
    Require ((Book 'p2-idempotency' $sameInput $b).Status -eq 201) 'idempotency keys scoped to the JWT user'

    # The first attempt must commit atomically with its registration, before Redis is called.
    $null = Read-Sql @'
DELIMITER //
CREATE TRIGGER p2_fail_preparation BEFORE UPDATE ON booking_request FOR EACH ROW
BEGIN
  IF NEW.request_id='p2-prepare-rollback' AND NEW.attempt_token IS NOT NULL THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Injected first attempt failure';
  END IF;
END//
DELIMITER ;
'@
    $prepareInput = New-Booking 102 32
    try {
        $failedPrepare = Book 'p2-prepare-rollback' $prepareInput $a
        Require ($failedPrepare.Status -eq 503 -and $failedPrepare.Body.code -eq 'DEPENDENCY_UNAVAILABLE') 'first-attempt database failure is explicitly unavailable'
        Require ((Read-Sql "SELECT COUNT(*) FROM booking_request WHERE request_id='p2-prepare-rollback'") -eq '0') 'failed first attempt rolls back its registration too'
        $prepareDate = $today.AddDays(32).ToString('yyyyMMdd')
        Require ((Redis ZCARD "booking:{1:102}:room:1021:$prepareDate") -eq '0') 'failed preparation never creates a Redis hold'
    } finally {
        $null = Read-Sql 'DROP TRIGGER p2_fail_preparation'
    }
    Require ((Book 'p2-prepare-rollback' $prepareInput $a).Status -eq 201) 'same request can succeed after rolled-back preparation recovers'

    $dbFallback = New-Booking 201 30
    $dbOrder = Book 'p2-db-fallback-first' $dbFallback $a
    Require ($dbOrder.Status -eq 201 -and $dbOrder.Body.roomId -eq 2011) 'database fallback setup'
    $d = $today.AddDays(30).ToString('yyyyMMdd')
    $next = $today.AddDays(31).ToString('yyyyMMdd')
    $null = Redis DEL "booking:{2:201}:room:2011:$d" "booking:{2:201}:room:2011:$next"
    $fallback = Book 'p2-db-fallback-next' $dbFallback $a
    Require ($fallback.Status -eq 201 -and $fallback.Body.roomId -eq 2012) 'MySQL rejects lost Redis occupancy and picks another room'
    $again = Book 'p2-db-fallback-none' $dbFallback $a
    Require ($again.Status -eq 409 -and $again.Body.code -eq 'NO_AVAILABILITY') 'lost Redis data does not allow overbooking'

    $expired = Book 'p2-expired-coupon' (New-Booking 101 35 'DEMO-EXPIRED') $a
    Require ($expired.Status -eq 409 -and $expired.Body.code -eq 'COUPON_UNAVAILABLE') 'expired coupon rolls back order'
    Require ((Request "$reserve/reservation-requests/p2-expired-coupon" -Token $a).status -eq 'FAILED') 'failed result remains queryable'
    $foreign = Book 'p2-foreign-coupon' (New-Booking 101 35 'DEMO-AVAILABLE') $b
    Require ($foreign.Status -eq 409 -and $foreign.Body.code -eq 'COUPON_UNAVAILABLE') 'coupon ownership is enforced'
    $couponDate = $today.AddDays(35).ToString('yyyyMMdd')
    Require ((Redis ZCARD "booking:{1:101}:room:1011:$couponDate") -eq '0') 'rolled-back transaction releases its Redis hold'
    $couponResults = @(Batch-Booking 2 'p2-coupon-race' (New-Booking 101 35 'DEMO-AVAILABLE') $a)
    $paid = @($couponResults | Where-Object { $_.Status -eq 201 })
    Require ($paid.Count -eq 1 -and $paid[0].Body.amountMinor -eq 34900 -and
        @($couponResults | Where-Object { $_.Status -eq 409 -and $_.Body.code -eq 'COUPON_UNAVAILABLE' }).Count -eq 1) 'precise rollback frees the room and concurrent orders lock the coupon once'
    Require ((Read-Sql "SELECT COUNT(*) FROM user_coupon WHERE coupon_code='DEMO-AVAILABLE' AND status='LOCKED'") -eq '1') 'coupon lock persisted'
    Require ((Read-Sql "SELECT COUNT(*) FROM orders a JOIN orders b ON a.id < b.id AND a.room_id=b.room_id AND a.checkin_ms<b.checkout_ms AND a.checkout_ms>b.checkin_ms") -eq '0') 'database has zero overlapping orders'
    Require ((Read-Sql 'SELECT COUNT(*) FROM p2_booking_lock_probe') -gt 0) 'real successful bookings expose their occupancy lock context'
    Require ((Read-Sql "SELECT COUNT(*) FROM p2_booking_lock_probe WHERE isolation_name<>'READ-COMMITTED' OR guard_held=FALSE") -eq '0') 'RC occupancy inserts retain an exclusive guard on the exact physical room'

    & (Join-Path $PSScriptRoot 'check-phase2-lua.ps1')
    Read-Sql 'EXPLAIN SELECT id FROM room_occupancy WHERE room_id=2011 AND active=TRUE AND start_ms<1900000000000 AND end_ms>1800000000000 LIMIT 1 FOR UPDATE' |
        Out-File (Join-Path $evidence 'explain-occupancy.log')
} finally {
    $http.Dispose()
    $null = Read-Sql 'DROP TRIGGER IF EXISTS p2_probe_occupancy_lock; DROP TABLE IF EXISTS p2_booking_lock_probe'
}
