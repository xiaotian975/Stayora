# Runs after the stage 6 checks inside verify-phase1.ps1 -Phase7.
$archiveUrl = "$reserve/operator/orders/archive"
Invoke-Checked docker ($compose + @('stop','task-service'))
$env:STAYORA_ARCHIVE_ENABLED = 'true'
Invoke-Checked docker ($compose + @('up','-d','--force-recreate','--no-deps','reserve-service'))
Wait-Phase4 {
    try { (Request "$reserve/actuator/health").status -eq 'UP' } catch { $false }
} 60 'reserve ready for archive verification'
try {
    $rows = @(1..600 | ForEach-Object {
        $n = $_
        "(1,'p7-archive-$n','$('a'*64)',UUID(),'SUCCEEDED',1,101,1,2,1,UUID())"
    })
    $null = Phase4Sql ("INSERT INTO reserve_db.booking_request(user_id,request_id,request_digest,owner_token,status,hotel_id,room_type_id,start_ms,end_ms,processing_deadline_ms,order_no) VALUES " + ($rows -join ','))
    $null = Phase4Sql @"
INSERT INTO reserve_db.orders(order_no,booking_request_id,user_id,hotel_id,room_type_id,room_id,checkin_ms,checkout_ms,created_ms,expires_ms,original_amount_minor,discount_minor,payable_amount_minor,currency,status,refund_status,terminal_ms)
SELECT b.order_no,b.id,1,1,101,1011,(UNIX_TIMESTAMP()-10540800)*1000,(UNIX_TIMESTAMP()-10454400)*1000,(UNIX_TIMESTAMP()-10627200)*1000,1,39900,0,39900,'CNY','CLOSED_TIMEOUT',
IF(CAST(SUBSTRING_INDEX(b.request_id,'-',-1) AS UNSIGNED)>500,'PENDING','NONE'),(UNIX_TIMESTAMP()-10368000)*1000
FROM reserve_db.booking_request b WHERE b.request_id LIKE 'p7-archive-%';
INSERT INTO reserve_db.order_identity(id,order_no)
SELECT o.id,o.order_no FROM reserve_db.orders o JOIN reserve_db.booking_request b ON b.id=o.booking_request_id WHERE b.request_id LIKE 'p7-archive-%';
"@
    Phase4Sql "EXPLAIN SELECT * FROM reserve_db.orders WHERE user_id=1 ORDER BY created_ms DESC,id DESC LIMIT 20" |
        Out-File (Join-Path $evidence 'archive-explain-before.log')
    $third = Phase4Sql "SELECT o.id FROM reserve_db.orders o JOIN reserve_db.booking_request b ON b.id=o.booking_request_id WHERE b.request_id LIKE 'p7-archive-%' ORDER BY o.id LIMIT 2,1"
    $null = Phase4Sql "CREATE TABLE reserve_db.archive_failure_probe(id BIGINT PRIMARY KEY) ENGINE=InnoDB; INSERT INTO reserve_db.archive_failure_probe VALUES($third); CREATE TRIGGER reserve_db.fail_archive BEFORE INSERT ON reserve_db.orders_history FOR EACH ROW INSERT INTO reserve_db.archive_failure_probe(id) VALUES(NEW.id)"
    try {
        Request $archiveUrl -Token $operator -Method POST -Expected 500
        Require ((Phase4Sql "SELECT COUNT(*) FROM reserve_db.orders_history") -eq '0') 'failure after partial archive copy rolls back the batch'
    } finally {
        $null = Phase4Sql "DROP TRIGGER reserve_db.fail_archive; DROP TABLE reserve_db.archive_failure_probe"
    }
    $moved = 0
    for ($cycle = 0; $cycle -lt 3 -and $moved -lt 500; $cycle++) {
        $before = [int](Phase4Sql "SELECT COUNT(*) FROM reserve_db.orders_history")
        $result = Request $archiveUrl -Token $operator -Method POST
        $after = [int](Phase4Sql "SELECT COUNT(*) FROM reserve_db.orders_history")
        Require ($result.archived -eq ($after-$before) -and $result.archived -gt 0 -and $after -le 500) "archive cycle $cycle reports its actual committed multi-batch progress"
        $moved += $result.archived
    }
    Require ($moved -eq 500) 'archive drains five hundred eligible orders within three owner cycles'
    Require ((Phase4Sql "SELECT COUNT(*) FROM reserve_db.orders_history") -eq '500') 'five hundred historical orders are archived'
    Require ((Phase4Sql "SELECT COUNT(*) FROM reserve_db.orders o JOIN reserve_db.booking_request b ON b.id=o.booking_request_id WHERE b.request_id LIKE 'p7-archive-%'") -eq '100') 'one hundred pending-refund orders remain active'
    Require ((Request $archiveUrl -Token $operator -Method POST).archived -eq 0) 'repeated archive creates no duplicate history'
    $archivedNo = Phase4Sql "SELECT order_no FROM reserve_db.orders_history ORDER BY id LIMIT 1"
    Require ((Request "$reserve/orders/$archivedNo" -Token $a).status -eq 'CLOSED_TIMEOUT') 'owner reads archived order by its original number'
    Request "$reserve/orders/$archivedNo" -Token $b -Expected 404
    Require ((Request "$reserve/reservation-requests/p7-archive-1" -Token $a).orderNo -match '^[a-f0-9-]{36}$') 'booking request replay still resolves the archived order'
    Phase4Sql "EXPLAIN SELECT * FROM reserve_db.orders WHERE user_id=1 ORDER BY created_ms DESC,id DESC LIMIT 20" |
        Out-File (Join-Path $evidence 'archive-explain-after.log')

    $lateOrder = (New-ReliabilityOrder 'p7-archive-late' 87).orderNo
    $null = Phase4Sql "UPDATE reserve_db.orders SET expires_ms=(UNIX_TIMESTAMP()+180)*1000 WHERE order_no='$lateOrder'"
    $null = Request "$pay/orders/$lateOrder/payment" -Token $a -Method POST
    $null = Request "$pay/operator/simulated-payments/$lateOrder/charge" -Token $operator -Method POST
    Wait-Phase4 { (Request "$reserve/orders/$lateOrder" -Token $a).status -eq 'PAID' } 35 'late-charge archive fixture is paid'
    $null = Request "$reserve/orders/$lateOrder/cancel" -Token $a -Method POST
    $null = Request "$reserve/operator/orders/$lateOrder/deliver-effects" -Token $operator -Method POST -Expected 204
    $null = Phase4Sql "UPDATE reserve_db.orders SET terminal_ms=(UNIX_TIMESTAMP()-10368000)*1000,checkin_ms=(UNIX_TIMESTAMP()-10540800)*1000,checkout_ms=(UNIX_TIMESTAMP()-10454400)*1000 WHERE order_no='$lateOrder'"
    Wait-Phase4 {
        $null = Request $archiveUrl -Token $operator -Method POST
        (Phase4Sql "SELECT archived FROM reserve_db.order_identity WHERE order_no='$lateOrder'") -eq '1'
    } 40 'settled cancellation moves to history'
    $extra = Request "$pay/operator/simulated-payments/$lateOrder/charge?extra=true" -Token $operator -Method POST
    Wait-Phase4 {
        (Phase4Sql "SELECT COUNT(*) FROM reserve_db.order_capture_receipt r JOIN reserve_db.order_identity i ON i.id=r.order_id WHERE i.order_no='$lateOrder' AND r.trade_no='$($extra.tradeNo)' AND r.disposition='REFUND'") -eq '1'
    } 40 'archived order records late capture for refund'
    $null = Request "$reserve/operator/orders/$lateOrder/deliver-effects" -Token $operator -Method POST -Expected 204
    Require ((Phase4Sql "SELECT COUNT(*) FROM pay_db.payment_refund WHERE trade_no='$($extra.tradeNo)'") -eq '1') 'archived order late charge is refunded once'
    Require ((Request "$reserve/orders/$lateOrder" -Token $a).refundStatus -eq 'REFUNDED') 'archived refund state remains queryable'
} finally {
    Invoke-Checked docker ($compose + @('start','task-service'))
}

# Enable low thresholds only after the existing regression checks have finished.
$env:STAYORA_TRAFFIC_ENABLED = 'true'
$env:STAYORA_BOOKING_QPS = '1000'
$env:STAYORA_BOOKING_HOT_QPS = '1'
$env:STAYORA_CALENDAR_QPS = '1000'
$env:STAYORA_CALENDAR_HOT_QPS = '1'
Invoke-Checked docker ($compose + @('up','-d','--force-recreate','--no-deps','hotel-service','reserve-service'))
foreach ($node in @($hotel,$reserve)) {
    Wait-Phase4 {
        try { (Request "$node/actuator/health").status -eq 'UP' } catch { $false }
    } 60 'traffic-protected service ready'
}
$uri = "$hotel/room-types/101/calendar?startDate=$($today.AddDays(82).ToString('yyyy-MM-dd'))&endDate=$($today.AddDays(83).ToString('yyyy-MM-dd'))"
$null = Request $uri -Token $a
Request $uri -Token $a -Expected 429
$other = "$hotel/room-types/201/calendar?startDate=$($today.AddDays(82).ToString('yyyy-MM-dd'))&endDate=$($today.AddDays(83).ToString('yyyy-MM-dd'))"
$null = Request $other -Token $a
Require $true 'calendar hotspot returns 429 while another room type succeeds'
