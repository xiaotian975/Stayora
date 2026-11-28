# Runs in the temporary Compose project and verifies persisted business identities.
$countsSql = "SELECT (SELECT COUNT(*) FROM reserve_db.order_identity), (SELECT COUNT(*) FROM pay_db.provider_charge), (SELECT COUNT(*) FROM marketing_db.draw_attempt);"
$beforeRestart = (Phase4Sql $countsSql) -join ' '
Invoke-Checked docker ($compose + @('stop'))
$services = @('mysql','redis-state','redis-cache','rocketmq-broker','elasticsearch') + $apps
Invoke-Checked docker ($compose + @('up','-d','--wait','--wait-timeout','240') + $services)
foreach ($node in $healthUrls) {
    Wait-Phase4 {
        try { (Request "$node/actuator/health").status -eq 'UP' } catch { $false }
    } 120 'service healthy after restart with existing volumes'
}
Require (((Phase4Sql $countsSql) -join ' ') -eq $beforeRestart) 'order identities, actual charges and draw results survive restart'
