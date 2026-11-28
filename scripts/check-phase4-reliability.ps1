# Run through verify-phase1.ps1 -Phase4, which owns the temporary Compose project.
function Phase4Sql([string]$Query) {
    $value = $Query | & docker @compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --protocol=socket -uroot -N -B'
    if ($LASTEXITCODE -ne 0) { throw 'Phase 4 SQL check failed' }
    $value
}
function Phase4Redis {
    $value = & docker @compose exec -T redis-state redis-cli --raw @args
    if ($LASTEXITCODE -ne 0 -or ($value -match '^ERR ')) { throw "Redis check failed: $value" }
    $value
}
function Wait-Phase4([scriptblock]$Check, [int]$Seconds, [string]$Label) {
    $end = (Get-Date).AddSeconds($Seconds)
    do {
        if (& $Check) {
            Require $true $Label
            return
        }
        Start-Sleep -Seconds 1
    } until ((Get-Date) -ge $end)
    Require $false $Label
}
function New-ReliabilityOrder([string]$Key, [int]$Day) {
    $body = @{hotelId=1; roomTypeId=101; checkInDate=$today.AddDays($Day).ToString('yyyy-MM-dd')
        checkOutDate=$today.AddDays($Day+1).ToString('yyyy-MM-dd')}
    $params = @{Uri="$reserve/reservations"; Method='POST'; ContentType='application/json'; UseBasicParsing=$true
        TimeoutSec=10; Headers=@{Authorization="Bearer $a"; 'Idempotency-Key'=$Key; Accept='application/json'}
        Body=(ConvertTo-Json -InputObject $body -Compress)}
    $response = Invoke-WebRequest @params
    Require ($response.StatusCode -eq 201) "created $Key"
    $body = $response.Content
    if ($body -is [byte[]]) { $body = [Text.Encoding]::UTF8.GetString($body) }
    ConvertFrom-Json -InputObject $body
}

Invoke-Checked docker ($compose + @('stop', 'task-service'))
$delayed = (New-ReliabilityOrder 'p4-delayed' 42).orderNo
Wait-Phase4 {
    (Phase4Sql "SELECT status FROM reserve_db.orders WHERE order_no='$delayed'") -eq 'CLOSED_TIMEOUT'
} 45 'ten-second order closes automatically'
Wait-Phase4 {
    (Phase4Sql "SELECT COUNT(*) FROM reserve_db.event_consumption WHERE aggregate_id='$delayed' AND consumer_name='stayora-reserve-close'") -eq '1'
} 30 'RocketMQ delay event acknowledged'
Invoke-Checked docker ($compose + @('start', 'task-service'))
Wait-Phase4 {
    (Phase4Sql "SELECT COUNT(*) FROM hotel_db.event_consumption c JOIN reserve_db.outbox_event e ON e.event_id=c.event_id WHERE c.aggregate_id='$delayed' AND e.event_type='ROOM_RELEASED'") -eq '1'
} 55 'hotel records released-room invalidation'

Invoke-Checked docker ($compose + @('stop', 'rocketmq-broker'))
$held = New-ReliabilityOrder 'p4-broker-offline' 44
$number = $held.orderNo
# Give this payment a separate window while the broker is unavailable.
$null = Phase4Sql "UPDATE reserve_db.orders SET expires_ms=(UNIX_TIMESTAMP()+180)*1000 WHERE order_no='$number'"
$null = Request "$pay/orders/$number/payment" -Token $a -Method POST
$capture = Request "$pay/operator/simulated-payments/$number/charge" -Token $operator -Method POST
Require ((Phase4Sql "SELECT COUNT(*) FROM pay_db.payment_capture WHERE trade_no='$($capture.tradeNo)'") -eq '1') 'capture commits while broker is stopped'
$eventId = Phase4Sql "SELECT outbox_event_id FROM pay_db.payment_capture WHERE trade_no='$($capture.tradeNo)'"
Require ($eventId -match '^[0-9a-f-]{36}$') 'capture and outbox committed together'
Require ((Phase4Sql "SELECT status FROM reserve_db.orders WHERE order_no='$number'") -eq 'PENDING_PAYMENT') 'capture awaits delivery'
Invoke-Checked docker ($compose + @('up','-d','--wait','--wait-timeout','120','rocketmq-broker'))
Wait-Phase4 {
    (Phase4Sql "SELECT status FROM reserve_db.orders WHERE order_no='$number'") -eq 'PAID'
} 75 'broker recovery delivers the durable payment event'
Wait-Phase4 { (Phase4Sql "SELECT status FROM pay_db.outbox_event WHERE event_id='$eventId'") -eq 'SENT' } 20 'broker acknowledgment marks outbox sent'
Request "$pay/operator/events/$eventId/replay" -Token $operator -Method POST -Expected 204
Wait-Phase4 { (Phase4Sql "SELECT status FROM pay_db.outbox_event WHERE event_id='$eventId'") -eq 'SENT' } 20 'replay keeps business event ID'
Require ((Phase4Sql "SELECT COUNT(*) FROM reserve_db.order_capture_receipt WHERE trade_no='$($capture.tradeNo)'") -eq '1') 'capture replay retains one receipt'

$key1 = "booking:{1:101}:room:$($held.roomId):$($today.AddDays(44).ToString('yyyyMMdd'))"
$key2 = "booking:{1:101}:room:$($held.roomId):$($today.AddDays(45).ToString('yyyyMMdd'))"
$null = Phase4Redis DEL $key1 $key2
Wait-Phase4 { (Phase4Redis EXISTS $key1 $key2) -eq '2' } 80 'room reconciliation rebuilds missing Redis pieces'

$missed = (New-ReliabilityOrder 'p4-callback-missed' 46).orderNo
$null = Phase4Sql "UPDATE reserve_db.orders SET expires_ms=(UNIX_TIMESTAMP()+180)*1000 WHERE order_no='$missed'"
$null = Request "$pay/orders/$missed/payment" -Token $a -Method POST
$missedCapture = Request "$pay/operator/simulated-payments/$missed/charge?deliver=false" -Token $operator -Method POST
Wait-Phase4 { (Phase4Sql "SELECT status FROM reserve_db.orders WHERE order_no='$missed'") -eq 'PAID' } 80 'funds reconciliation recovers a missing provider callback'
Wait-Phase4 {
    (Phase4Sql "SELECT reconciliation FROM pay_db.provider_charge WHERE trade_no='$($missedCapture.tradeNo)'") -eq 'CONFIRMED'
} 80 'provider charge reconciled against reserve receipt'

$env:STAYORA_DELAY_CONSUMER_ENABLED = 'false'
Invoke-Checked docker ($compose + @('up','-d','--force-recreate','--no-deps','reserve-service'))
Wait-Phase4 {
    try { (Request "$reserve/actuator/health").status -eq 'UP' } catch { $false }
} 60 'reserve ready without delay consumer'
$fallback = (New-ReliabilityOrder 'p4-scanned' 48).orderNo
Wait-Phase4 { (Phase4Sql "SELECT status FROM reserve_db.orders WHERE order_no='$fallback'") -eq 'CLOSED_TIMEOUT' } 60 'database scan closes orders without delay consumer'
Require ((Phase4Sql "SELECT COUNT(*) FROM reserve_db.event_consumption WHERE aggregate_id='$fallback' AND consumer_name='stayora-reserve-close'") -eq '0') 'scan fallback does not rely on a delayed receipt'

$null = Phase4Sql "UPDATE reserve_db.room_maintenance SET state='REBUILDING', rebuild_batch='interrupted-test' WHERE id=1"
$replayBody = @{hotelId=1; roomTypeId=101; checkInDate=$today.AddDays(44).ToString('yyyy-MM-dd')
    checkOutDate=$today.AddDays(45).ToString('yyyy-MM-dd')}
$replayParams = @{Uri="$reserve/reservations"; Method='POST'; ContentType='application/json'; UseBasicParsing=$true
    TimeoutSec=10; Headers=@{Authorization="Bearer $a"; 'Idempotency-Key'='p4-broker-offline'}
    Body=(ConvertTo-Json -InputObject $replayBody -Compress)}
$replayResponse = Invoke-WebRequest @replayParams
$replayText = $replayResponse.Content
if ($replayText -is [byte[]]) { $replayText = [Text.Encoding]::UTF8.GetString($replayText) }
$replayOrder = $replayText | ConvertFrom-Json
Require ($replayResponse.StatusCode -eq 200 -and $replayOrder.orderNo -eq $held.orderNo) 'existing reservation replays while new writes are fenced for rebuild'
$pausedBody = @{hotelId=1; roomTypeId=101; checkInDate=$today.AddDays(50).ToString('yyyy-MM-dd')
    checkOutDate=$today.AddDays(51).ToString('yyyy-MM-dd')}
$paused = @{Uri="$reserve/reservations"; Method='POST'; ContentType='application/json'; UseBasicParsing=$true
    TimeoutSec=10; Headers=@{Authorization="Bearer $a"; 'Idempotency-Key'='p4-rebuild-paused'}
    Body=(ConvertTo-Json -InputObject $pausedBody -Compress)}
try {
    $null = Invoke-WebRequest @paused
    throw 'Reservation should fail when rebuild is interrupted'
} catch {
    if (!$_.Exception.Response -or [int]$_.Exception.Response.StatusCode -ne 503) { throw }
}
Require ((Request "$reserve/reservation-requests/p4-rebuild-paused" -Token $a).code -eq 'ROOM_MAINTENANCE') 'paused write has a queryable outcome'
$rebuilt = Request "$reserve/operator/rooms/rebuild" -Token $operator -Method POST
$namespace = $rebuilt.batchId
Require ($namespace -match '^[a-f0-9-]{36}$' -and $rebuilt.occupancies -ge 2) 'room namespace restored and verified'
Require ((Phase4Sql "SELECT state FROM reserve_db.room_maintenance WHERE active_namespace='$namespace'") -eq 'RUNNING') 'failed batch is fenced out at switch'
$newKey1 = $key1.Replace('booking:', "booking:${namespace}:")
$newKey2 = $key2.Replace('booking:', "booking:${namespace}:")
Require ((Phase4Redis EXISTS $newKey1 $newKey2) -eq '2') 'active order slices present in the rebuilt namespace'
$fresh = New-ReliabilityOrder 'p4-after-rebuild' 50
Require ((Phase4Sql "SELECT b.attempt_namespace FROM reserve_db.booking_request b JOIN reserve_db.orders o ON o.booking_request_id=b.id WHERE o.order_no='$($fresh.orderNo)'") -eq $namespace) 'new reservation writes to the current namespace'

