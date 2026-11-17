# Runs after the phase 4 checks on the same isolated Compose project.
$templates = "$marketing/operator/coupons/templates"
$grantUrl = "$marketing/operator/coupons/grants/p5-demo-a"
$templateBody = @{roomTypeId=101; discountMinor=5000; validityHours=24}
Request $templates -Method POST -Token $a -Body $templateBody -Expected 403
$template = Request $templates -Method POST -Token $operator -Body $templateBody -Expected 201
$grantBody = @{templateId=$template.id; userId=1}
$firstGrant = Request $grantUrl -Method PUT -Token $operator -Body $grantBody -Expected 202
Wait-Phase4 { (Request $grantUrl -Token $operator).issued } 45 'marketing receives the durable coupon issue receipt'
$replayed = Request $grantUrl -Method PUT -Token $operator -Body $grantBody
Require ($firstGrant.coupon.couponCode -eq $replayed.coupon.couponCode) 'grant replay returns the same coupon'
Request $grantUrl -Method PUT -Token $operator -Body @{templateId=$template.id; userId=2} -Expected 409
Require ((Phase4Sql "SELECT COUNT(*) FROM reserve_db.user_coupon WHERE grant_no='p5-demo-a'") -eq '1') 'grant number issued one user coupon'
$coupon = $replayed.coupon.couponCode
$body = @{hotelId=1; roomTypeId=101; checkInDate=$today.AddDays(62).ToString('yyyy-MM-dd')
    checkOutDate=$today.AddDays(63).ToString('yyyy-MM-dd'); couponCode=$coupon}
$argsForWeb = @{Uri="$reserve/reservations"; Method='POST'; ContentType='application/json'; UseBasicParsing=$true
    TimeoutSec=10; Headers=@{Authorization="Bearer $a"; 'Idempotency-Key'='p5-coupon-order'}
    Body=(ConvertTo-Json -InputObject $body -Compress)}
$response = Invoke-WebRequest @argsForWeb
Require ($response.StatusCode -eq 201) 'reservation accepts issued coupon'
$content = $response.Content
if ($content -is [byte[]]) { $content = [Text.Encoding]::UTF8.GetString($content) }
$order = (ConvertFrom-Json -InputObject $content).orderNo
$null = Phase4Sql "UPDATE reserve_db.orders SET expires_ms=(UNIX_TIMESTAMP()+120)*1000 WHERE order_no='$order'"
Require ((Phase4Sql "SELECT COUNT(*) FROM reserve_db.user_coupon WHERE coupon_code='$coupon' AND status='LOCKED' AND locked_order_no='$order'") -eq '1') 'order locks issued coupon'
$payment = Request "$pay/orders/$order/payment" -Token $a -Method POST
Require ((Phase4Sql "SELECT discount_minor FROM reserve_db.orders WHERE order_no='$order'") -eq '5000') 'issued coupon discount applied'
$null = Request "$pay/operator/simulated-payments/$order/charge" -Token $operator -Method POST
Wait-Phase4 { (Phase4Sql "SELECT status FROM reserve_db.user_coupon WHERE coupon_code='$coupon'") -eq 'REDEEMED' } 45 'payment redeems issued coupon'
$null = Request "$reserve/orders/$order/cancel" -Token $a -Method POST
Require ((Phase4Sql "SELECT status FROM reserve_db.user_coupon WHERE coupon_code='$coupon'") -eq 'AVAILABLE') 'paid cancellation returns still-valid issued coupon'
