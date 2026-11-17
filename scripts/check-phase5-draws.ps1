# Run after phase 4 and coupon checks on the isolated Compose project.
function Publish-DrawEvents([string[]]$Numbers, [string]$Kind, [int]$Version) {
    $rows = foreach ($number in $Numbers) {
        "(UUID(),'$Kind','$number',1,JSON_OBJECT('orderNo','$number','userId',1,'orderVersion',$Version),'phase5-fixture',0,0)"
    }
    $null = Phase4Sql ("INSERT INTO reserve_db.outbox_event(event_id,event_type,aggregate_id,schema_version,payload,trace_id,created_ms,next_retry_ms) VALUES " + ($rows -join ','))
}

function Draw-Batch([string[]]$Numbers) {
    Add-Type -AssemblyName System.Net.Http
    [Net.ServicePointManager]::DefaultConnectionLimit = 128
    $handler = [Net.Http.HttpClientHandler]::new()
    $handler.UseProxy = $false
    $http = [Net.Http.HttpClient]::new($handler)
    $http.Timeout = [TimeSpan]::FromSeconds(60)
    $http.DefaultRequestHeaders.Add('Authorization', "Bearer $a")
    $requests = @()
    try {
        $requests = foreach ($number in $Numbers) {
            $message = [Net.Http.HttpRequestMessage]::new([Net.Http.HttpMethod]::Post, "$marketing/orders/$number/draw")
            [pscustomobject]@{ Message = $message; Task = $http.SendAsync($message) }
        }
        foreach ($entry in $requests) {
            $reply = $entry.Task.GetAwaiter().GetResult()
            try { [int]$reply.StatusCode } finally { $reply.Dispose() }
        }
    } finally {
        foreach ($entry in $requests) { $entry.Message.Dispose() }
        $http.Dispose()
    }
}

$drawOrder = (New-ReliabilityOrder 'p5-draw-real' 68).orderNo
$drawUrl = "$marketing/orders/$drawOrder/draw"
$null = Phase4Sql "UPDATE reserve_db.orders SET expires_ms=(UNIX_TIMESTAMP()+180)*1000 WHERE order_no='$drawOrder'"
Wait-Phase4 {
    (Phase4Sql "SELECT status FROM marketing_db.draw_order WHERE order_no='$drawOrder'") -eq 'PENDING_PAYMENT'
} 35 'marketing observes an unpaid order'
Request $drawUrl -Token $a -Method POST -Expected 409
$null = Request "$pay/orders/$drawOrder/payment" -Token $a -Method POST
$null = Request "$pay/operator/simulated-payments/$drawOrder/charge" -Token $operator -Method POST
Wait-Phase4 { (Request $drawUrl -Token $a).result -eq 'ELIGIBLE' } 45 'confirmed payment enables the draw'
Request $drawUrl -Token $b -Method POST -Expected 404

$null = Phase4Sql "CREATE TRIGGER marketing_db.fail_prize_ledger BEFORE INSERT ON marketing_db.prize_ledger FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='phase5 injected ledger failure'"
try {
    $pending = Request $drawUrl -Token $a -Method POST -Expected 202
    Require ($pending.result -eq 'PROCESSING') 'MySQL failure after Lua keeps the draw recoverable'
    Require ((Phase4Sql "SELECT available_stock FROM marketing_db.draw_activity WHERE id=1") -eq '10') 'rolled-back draw leaves MySQL stock intact'
    $attemptToken = Phase4Sql "SELECT token FROM marketing_db.draw_attempt WHERE order_no='$drawOrder'"
} finally {
    $null = Phase4Sql "DROP TRIGGER marketing_db.fail_prize_ledger"
}
$repeats = @(Draw-Batch (@($drawOrder) * 50))
Require ($repeats.Count -eq 50 -and @($repeats | Where-Object { $_ -notin 200,202 }).Count -eq 0) '50 repeats of one draw return one result or processing'
Wait-Phase4 { (Request $drawUrl -Token $a).result -eq 'PENDING_REWARD' } 60 'recovery awards the originally selected prize'
Require ((Phase4Sql "SELECT COUNT(*) FROM marketing_db.draw_attempt WHERE order_no='$drawOrder' AND token='$attemptToken'") -eq '1') 'recovery retains the original draw token'
Require ((Phase4Sql "SELECT COUNT(*) FROM marketing_db.prize_ledger WHERE order_no='$drawOrder' AND operation='RESERVED'") -eq '1') 'duplicate draw and retry reserve stock once'
$null = Request "$reserve/orders/$drawOrder/cancel" -Token $a -Method POST
Wait-Phase4 { (Request $drawUrl -Token $a).result -eq 'REVOKED' } 45 'cancellation revokes the pending reward'
Publish-DrawEvents @($drawOrder) 'ORDER_PAID' 2
Wait-Phase4 {
    (Phase4Sql "SELECT COUNT(*) FROM marketing_db.event_consumption c JOIN reserve_db.outbox_event e ON c.event_id=e.event_id WHERE c.consumer_name='stayora-marketing-draw-orders' AND c.aggregate_id='$drawOrder' AND e.trace_id='phase5-fixture'") -eq '1'
} 35 'marketing receives the replayed old payment event'
Require ((Request $drawUrl -Token $a -Method POST).result -eq 'REVOKED') 'old payment cannot reopen cancelled qualification'
Require ((Request "$marketing/operator/prizes/rebuild" -Token $operator -Method POST).available -eq 10) 'revocation restores original inventory'

$numbers = @(1..100 | ForEach-Object { [Guid]::NewGuid().ToString() })
Publish-DrawEvents $numbers 'ORDER_PAID' 2
$fixtureIds = ($numbers | ForEach-Object { "'$_'" }) -join ','
Wait-Phase4 {
    (Phase4Sql "SELECT COUNT(*) FROM marketing_db.draw_order WHERE status='PAID' AND order_no IN ($fixtureIds)") -eq '100'
} 90 '100 independent paid fixtures are eligible'
$null = Phase4Redis DEL 'marketing:prize:1'
$responses = @(Draw-Batch $numbers)
Require ($responses.Count -eq 100 -and @($responses | Where-Object { $_ -notin 200,202 }).Count -eq 0) '100 eligible orders concurrently draw after Redis stock loss'
Wait-Phase4 {
    (Phase4Sql "SELECT COUNT(*) FROM marketing_db.draw_attempt WHERE order_no IN ($fixtureIds) AND result IN ('PENDING_REWARD','NOT_WON')") -eq '100'
} 90 'all inventory contention results are persisted'
Require ((Phase4Sql "SELECT COUNT(*) FROM marketing_db.draw_attempt WHERE order_no IN ($fixtureIds) AND result='PENDING_REWARD'") -eq '10') 'exactly ten orders win the ten available prizes'
Require ((Request "$marketing/operator/prizes/rebuild" -Token $operator -Method POST).available -eq 0 -and
    (Phase4Redis HGET 'marketing:prize:1' 'available') -eq '0') 'ledger, MySQL and restored Redis agree after contention'
$winner = Phase4Sql "SELECT order_no FROM marketing_db.draw_attempt WHERE order_no IN ($fixtureIds) AND result='PENDING_REWARD' ORDER BY order_no LIMIT 1"
Publish-DrawEvents @($winner) 'ORDER_CANCELLED' 3
Wait-Phase4 {
    (Phase4Sql "SELECT available_stock FROM marketing_db.draw_activity WHERE id=1") -eq '1'
} 45 'cancellation makes the returned prize available for another order'

$stay = (New-ReliabilityOrder 'p5-draw-checkout' 70).orderNo
$stayDraw = "$marketing/orders/$stay/draw"
$null = Phase4Sql "UPDATE reserve_db.orders SET expires_ms=(UNIX_TIMESTAMP()+180)*1000 WHERE order_no='$stay'"
$null = Request "$pay/orders/$stay/payment" -Token $a -Method POST
$null = Request "$pay/operator/simulated-payments/$stay/charge" -Token $operator -Method POST
Wait-Phase4 {
    (Phase4Sql "SELECT status FROM marketing_db.draw_order WHERE order_no='$stay'") -eq 'PAID'
} 45 'checkout fixture is paid'
Require ((Request $stayDraw -Token $a -Method POST).result -eq 'PENDING_REWARD') 'reissued prize stays pending before checkout'
$null = Phase4Sql "UPDATE reserve_db.orders SET checkin_ms=(UNIX_TIMESTAMP()-86400)*1000,checkout_ms=(UNIX_TIMESTAMP()-1)*1000 WHERE order_no='$stay'"
$null = Request "$reserve/operator/orders/$stay/checkout" -Method POST -Token $operator
Wait-Phase4 { (Request $stayDraw -Token $a).result -eq 'ACTIVE' } 45 'checkout activates the existing reward'
