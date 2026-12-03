# Dot-sourced after the common catalog/auth checks in -Delivery's NEW project.
function Phase4Sql([string]$Query) {
    $rows = @($Query | & docker @compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --protocol=socket -uroot -N -B')
    if ($LASTEXITCODE -ne 0) { throw 'Delivery SQL failed' }
    $rows
}
function Wait-Phase4([scriptblock]$Check, [int]$Seconds, [string]$Label) {
    $deadline = (Get-Date).AddSeconds($Seconds)
    do {
        $satisfied = & $Check
        if ($satisfied) { Require $true $Label; return }
        Start-Sleep -Milliseconds 500
    } while ((Get-Date) -lt $deadline)
    throw "FAIL $Label (timeout ${Seconds}s)"
}
function Run-DeliveryPostman([string]$Name, [string]$Collection, [hashtable]$Variables) {
    # Official multi-platform 6.1.3 image, pinned by Docker Hub index digest.
    $image = 'postman/newman@sha256:d9b5e780ead0026bbb37f3759cd7b10fc8a88cd4030c8266a7c5e343d75a5198'
    $mount = (Join-Path (Get-Location) 'tests/postman').Replace('\','/') + ':/postman:ro'
    $config = @{ collection = $Collection; variables = $Variables } | ConvertTo-Json -Depth 5 -Compress
    $oldPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        $reply = @($config | & docker run --rm -i --network "${project}_default" --entrypoint node `
            -e 'NODE_PATH=/usr/local/lib/node_modules' -v $mount $image /postman/run-newman.js `
            2> (Join-Path $evidence "postman-$Name-engine.log"))
        $exitCode = $LASTEXITCODE
    } finally { $ErrorActionPreference = $oldPreference }
    $reportPath = Join-Path $evidence "postman-$Name.json"
    [IO.File]::WriteAllText($reportPath, ($reply -join "`n"), [Text.UTF8Encoding]::new($false))
    $report = Get-Content -Raw $reportPath | ConvertFrom-Json
    if ($exitCode -ne 0 -or !$report.passed -or !$report.fixtureValid) { throw "Official Newman assertions or runtime fixture for $Name failed. See $reportPath" }
    # Record only the runner image identity; never save the stdin configuration.
    & docker image inspect --format '{{.Id}} {{json .RepoDigests}}' $image |
        Set-Content (Join-Path $evidence 'postman-runner-image.txt')
    if ($LASTEXITCODE -ne 0) { throw 'Cannot record Newman image identity' }
    Require $true "official Newman flow $Name passes every assertion"
    $report.variables
}
function Assert-DeliveryState {
    $numberA = $deliveryA.orderNo; $numberB = $deliveryB.orderNo
    $expectedA = "SELECT COUNT(*) FROM reserve_db.order_record o JOIN reserve_db.user_coupon c ON c.id=o.coupon_id WHERE o.order_no='$numberA' AND o.status='CANCELLED' AND o.refund_status='REFUNDED' AND o.settlement_status='NONE' AND o.discount_minor=5000 AND c.status='AVAILABLE';"
    Require ((Phase4Sql $expectedA) -eq '1') 'cancelled demo order returns its valid coupon and retains refunded state'
    Require ((Phase4Sql "SELECT COUNT(*) FROM pay_db.payment_refund r JOIN pay_db.provider_charge c ON c.trade_no=r.trade_no WHERE c.order_no='$numberA' AND r.amount_minor=c.amount_minor;") -eq '1') 'cancelled demo charge has exactly one full actual refund'
    Require ((Phase4Sql "SELECT COUNT(*) FROM pay_db.payment_settlement WHERE order_no='$numberA';") -eq '0') 'refunded demo charge has no settlement'
    Require ((Phase4Sql "SELECT COUNT(*) FROM marketing_db.draw_attempt WHERE order_no='$numberA' AND result='REVOKED';") -eq '1') 'cancelled demo reward remains revoked'
    Require ((Phase4Sql "SELECT COUNT(*) FROM reserve_db.order_record WHERE order_no='$numberB' AND status='COMPLETED' AND settlement_status='SETTLED' AND refund_status='NONE';") -eq '1') 'eligible checkout reaches completed and settled state'
    Require ((Phase4Sql "SELECT COUNT(*) FROM pay_db.payment_settlement s JOIN pay_db.provider_charge c ON c.trade_no=s.trade_no WHERE s.order_no='$numberB' AND s.amount_minor=c.amount_minor;") -eq '1') 'repeated checkout creates exactly one actual settlement'
    Require ((Phase4Sql "SELECT COUNT(*) FROM pay_db.payment_refund r JOIN pay_db.provider_charge c ON c.trade_no=r.trade_no WHERE c.order_no='$numberB';") -eq '0') 'settled demo charge has no refund'
    Require ((Phase4Sql "SELECT COUNT(*) FROM marketing_db.draw_attempt WHERE order_no='$numberB' AND result='ACTIVE';") -eq '1') 'completed demo order retains its active reward'
}
$commonVariables = @{
    userUrl = 'http://user-service:18081'; hotelUrl = 'http://hotel-service:18082'
    reserveUrl = 'http://reserve-service:18083'; payUrl = 'http://pay-service:18084'
    marketingUrl = 'http://marketing-service:18085'; demoPassword = $env:STAYORA_DEMO_PASSWORD
    drawMustWin = 'true'; flowMode = 'cancel'; checkInOffsetDays = '60'
}
$deliveryA = Run-DeliveryPostman 'cancel-refund' 'stayora' $commonVariables
$commonVariables.flowMode = 'checkout'; $commonVariables.checkInOffsetDays = '65'
$deliveryB = Run-DeliveryPostman 'paid-checkout-fixture' 'stayora' $commonVariables
foreach ($fixture in @($deliveryA, $deliveryB)) {
    if ($fixture.orderNo -notmatch '^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$') { throw 'Missing valid Newman fixture order identity' }
}
# Only the owned fixture B moves to an eligible checkout time. All booking,
# coupon, payment, draw, checkout and settlement transitions use the real APIs.
$numberB = $deliveryB.orderNo
$null = Phase4Sql "UPDATE reserve_db.orders SET checkin_ms=(UNIX_TIMESTAMP()-86400)*1000,checkout_ms=(UNIX_TIMESTAMP()-1)*1000 WHERE order_no='$numberB' AND status='PAID';"
$commonVariables.checkoutOrderNo = $numberB
$commonVariables.expectedPrizeCode = $deliveryB.prizeCode
$null = Run-DeliveryPostman 'checkout-settlement' 'operator' $commonVariables
Assert-DeliveryState
@{ cancelled = $deliveryA; completed = $deliveryB; eligibilityFixture = 'B-only SQL checkout time, no clock change' } |
    ConvertTo-Json -Depth 5 | Set-Content (Join-Path $evidence 'demo-fixtures.json')
