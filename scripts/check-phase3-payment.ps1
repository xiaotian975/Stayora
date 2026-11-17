# Runs after phase 2 checks on the isolated Compose project.
function PaymentSql([string]$Query) {
    $output = $Query | & docker @compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --protocol=socket -uroot -N -B'
    if ($LASTEXITCODE -ne 0) { throw 'Payment SQL check failed' }
    $output
}
function New-PaymentOrder([string]$Key, [int]$Day, [string]$Coupon) {
    $body = @{hotelId=1; roomTypeId=101; checkInDate=$today.AddDays($Day).ToString('yyyy-MM-dd')
        checkOutDate=$today.AddDays($Day+1).ToString('yyyy-MM-dd')}
    if ($Coupon) { $body.couponCode = $Coupon }
    $argsForWeb = @{Uri="$reserve/reservations"; Method='POST'; ContentType='application/json'; UseBasicParsing=$true
        TimeoutSec=10; Headers=@{Authorization="Bearer $a"; 'Idempotency-Key'=$Key; Accept='application/json'}
        Body=(ConvertTo-Json -InputObject $body -Compress)}
    $response = Invoke-WebRequest @argsForWeb
    Require ($response.StatusCode -eq 201) "created test order $Key"
    $content = $response.Content
    if ($content -is [byte[]]) { $content = [Text.Encoding]::UTF8.GetString($content) }
    ConvertFrom-Json -InputObject $content
}
function Send-TestCapture($Notice, [int]$Expected, [switch]$Forged) {
    $message = @($Notice.orderNo,$Notice.tradeNo,$Notice.amountMinor,$Notice.currency,$Notice.capturedMs,$Notice.outcome) -join [char]10
    $hmac = [Security.Cryptography.HMACSHA256]::new([Text.Encoding]::UTF8.GetBytes($env:STAYORA_PROVIDER_SECRET))
    try { $signature = Base64Url ($hmac.ComputeHash([Text.Encoding]::UTF8.GetBytes($message))) }
    finally { $hmac.Dispose() }
    if ($Forged) { $signature = 'forged' }
    $argsForWeb = @{Uri="$pay/provider/callback"; Method='POST'; ContentType='application/json'; UseBasicParsing=$true
        TimeoutSec=10; Headers=@{'X-Provider-Signature'=$signature}
        Body=(ConvertTo-Json -InputObject $Notice -Compress)}
    try { $response = Invoke-WebRequest @argsForWeb }
    catch {
        if ($_.Exception.Response -and [int]$_.Exception.Response.StatusCode -eq $Expected) { return }
        throw
    }
    if ([int]$response.StatusCode -ne $Expected) { throw "Expected callback HTTP $Expected" }
}
function Deliver-OrderEffects([string]$Number) {
    Request "$reserve/operator/orders/$Number/deliver-effects" -Method POST -Token $operator -Expected 204
}

$null = PaymentSql "INSERT INTO reserve_db.user_coupon(coupon_code,user_id,room_type_id,discount_minor,expires_ms,status) VALUES('DEMO-PHASE3',1,101,5000,(UNIX_TIMESTAMP()+86400)*1000,'AVAILABLE')"
$order = (New-PaymentOrder 'p3-payment' 51 'DEMO-PHASE3').orderNo
Request "$pay/orders/$order/payment" -Method POST -Token $b -Expected 404
$payment = Request "$pay/orders/$order/payment" -Method POST -Token $a
for ($i=1; $i -lt 20; $i++) {
    if ((Request "$pay/orders/$order/payment" -Method POST -Token $a).paymentNo -ne $payment.paymentNo) { throw 'Payment number changed' }
}
Require ($payment.amountMinor -eq 34900) '20 payment creations reuse the discounted amount and payment number'
$notice = Request "$pay/operator/simulated-payments/$order/charge?deliver=false" -Method POST -Token $operator
$duplicate = Request "$pay/operator/simulated-payments/$order/charge?deliver=false" -Method POST -Token $operator
Require ($notice.tradeNo -eq $duplicate.tradeNo) 'provider normal charge is idempotent'
Send-TestCapture $notice 401 -Forged
$notice.amountMinor++
Send-TestCapture $notice 409
$notice.amountMinor--
Require ((Request "$reserve/orders/$order" -Token $a).status -eq 'PENDING_PAYMENT') 'invalid callbacks leave order pending'
for ($i=0; $i -lt 20; $i++) { Send-TestCapture $notice 204 }
$notice.outcome = 'FAILED'
Send-TestCapture $notice 204
$notice.outcome = 'CAPTURED'
Require ((Request "$reserve/orders/$order" -Token $a).status -eq 'PAID') 'late failed callback leaves order paid'
Require ((PaymentSql "SELECT status FROM reserve_db.user_coupon WHERE coupon_code='DEMO-PHASE3'") -eq 'REDEEMED') 'payment redeems the locked coupon'
Require ((PaymentSql "SELECT COUNT(*) FROM pay_db.payment_capture WHERE order_no='$order'") -eq '1') 'callback replay records one capture'
Request "$reserve/operator/orders/$order/checkout" -Token $operator -Method POST -Expected 409
$extra = Request "$pay/operator/simulated-payments/$order/charge?extra=true" -Method POST -Token $operator
Deliver-OrderEffects $order
Require ((PaymentSql "SELECT COUNT(*) FROM pay_db.payment_refund WHERE trade_no='$($extra.tradeNo)'") -eq '1') 'extra charge refunded separately'
Require ((PaymentSql "SELECT COUNT(*) FROM pay_db.payment_settlement WHERE order_no='$order'") -eq '0') 'no settlement before checkout'
Request "$reserve/orders/$order/cancel" -Token $b -Method POST -Expected 404
$cancelled = Request "$reserve/orders/$order/cancel" -Token $a -Method POST
Require ($cancelled.status -eq 'CANCELLED' -and $cancelled.refundStatus -eq 'PENDING') 'paid cancellation records pending refund'
Require ((PaymentSql "SELECT status FROM reserve_db.user_coupon WHERE coupon_code='DEMO-PHASE3'") -eq 'AVAILABLE') 'cancelling paid order returns the valid coupon'
Deliver-OrderEffects $order
Deliver-OrderEffects $order
Require ((Request "$reserve/orders/$order" -Token $a).refundStatus -eq 'REFUNDED') 'refund acknowledged'
Require ((PaymentSql "SELECT COUNT(*) FROM pay_db.payment_refund WHERE trade_no='$($notice.tradeNo)'") -eq '1') 'repeated effect delivery produces one refund'
Require ((New-PaymentOrder 'p3-rebook' 51).roomId -eq $cancelled.roomId) 'cancelled room can be booked again'
Request "$reserve/operator/orders/$order/checkout" -Token $operator -Method POST -Expected 409

$lateOrder = (New-PaymentOrder 'p3-timeout' 54).orderNo
$null = Request "$pay/orders/$lateOrder/payment" -Method POST -Token $a
$late = Request "$pay/operator/simulated-payments/$lateOrder/charge?deliver=false" -Method POST -Token $operator
$null = PaymentSql "UPDATE reserve_db.orders SET expires_ms=CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED) WHERE order_no='$lateOrder'"
$closed = Request "$reserve/operator/orders/$lateOrder/close-expired" -Method POST -Token $operator
Require ($closed.status -eq 'CLOSED_TIMEOUT') 'operator closes expired order'
Deliver-OrderEffects $lateOrder
$null = Request "$pay/operator/simulated-payments/trades/$($late.tradeNo)/deliver" -Method POST -Token $operator
Deliver-OrderEffects $lateOrder
Require ((Request "$reserve/orders/$lateOrder" -Token $a).status -eq 'CLOSED_TIMEOUT') 'recovered late capture keeps order closed'
Require ((PaymentSql "SELECT COUNT(*) FROM pay_db.payment_refund WHERE trade_no='$($late.tradeNo)'") -eq '1') 'late capture refunded once'

$race = (New-PaymentOrder 'p3-close-race' 60).orderNo
$null = Request "$pay/orders/$race/payment" -Method POST -Token $a
$raceCharge = Request "$pay/operator/simulated-payments/$race/charge?deliver=false" -Method POST -Token $operator
$null = PaymentSql "UPDATE reserve_db.orders SET expires_ms=CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED) WHERE order_no='$race'"
Add-Type -AssemblyName System.Net.Http
$raceClient = [Net.Http.HttpClient]::new()
$raceClient.Timeout = [TimeSpan]::FromSeconds(15)
$raceClient.DefaultRequestHeaders.Authorization = [Net.Http.Headers.AuthenticationHeaderValue]::new('Bearer', $operator)
try {
    $closing = $raceClient.PostAsync("$reserve/operator/orders/$race/close-expired", $null)
    $capturing = $raceClient.PostAsync("$pay/operator/simulated-payments/trades/$($raceCharge.tradeNo)/deliver", $null)
    $closeResponse = $closing.GetAwaiter().GetResult()
    $captureResponse = $capturing.GetAwaiter().GetResult()
    try {
        Require ($closeResponse.IsSuccessStatusCode -and $captureResponse.IsSuccessStatusCode) 'concurrent close and capture both processed'
    } finally {
        $closeResponse.Dispose()
        $captureResponse.Dispose()
    }
} finally { $raceClient.Dispose() }
Deliver-OrderEffects $race
$raceView = Request "$reserve/orders/$race" -Token $a
Require ($raceView.status -eq 'CLOSED_TIMEOUT' -and $raceView.refundStatus -eq 'REFUNDED') 'concurrent capture at deadline is refunded and cannot reopen order'

$unpaid = (New-PaymentOrder 'p3-close-first' 55 'DEMO-PHASE3').orderNo
$null = Request "$reserve/orders/$unpaid/cancel" -Method POST -Token $a
Require ((PaymentSql "SELECT status FROM reserve_db.user_coupon WHERE coupon_code='DEMO-PHASE3'") -eq 'AVAILABLE') 'cancelling unpaid order unlocks the coupon'
Deliver-OrderEffects $unpaid
Request "$pay/orders/$unpaid/payment" -Method POST -Token $a -Expected 409
Require ((PaymentSql "SELECT status FROM pay_db.payment_order WHERE order_no='$unpaid'") -eq 'CLOSED') 'close before creation persists closed marker'

$stay = (New-PaymentOrder 'p3-checkout' 57).orderNo
$null = Request "$pay/orders/$stay/payment" -Method POST -Token $a
$checkoutCapture = Request "$pay/operator/simulated-payments/$stay/charge" -Method POST -Token $operator
Request "$reserve/operator/orders/$stay/checkout" -Method POST -Token $operator -Expected 409
$null = PaymentSql "UPDATE reserve_db.orders SET checkin_ms=CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED)-86400000, checkout_ms=CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED)-1000 WHERE order_no='$stay'"
Request "$reserve/orders/$stay/cancel" -Method POST -Token $a -Expected 409
$completed = Request "$reserve/operator/orders/$stay/checkout" -Method POST -Token $operator
Require ($completed.status -eq 'COMPLETED' -and $completed.settlementStatus -eq 'PENDING') 'checkout records pending settlement'
Deliver-OrderEffects $stay
$again = Request "$reserve/operator/orders/$stay/checkout" -Method POST -Token $operator
Deliver-OrderEffects $stay
Require ($again.settlementStatus -eq 'SETTLED') 'repeated checkout returns settled order'
Require ((PaymentSql "SELECT COUNT(*) FROM pay_db.payment_settlement WHERE order_no='$stay' AND trade_no='$($checkoutCapture.tradeNo)'") -eq '1') 'one settlement for the accepted capture'
