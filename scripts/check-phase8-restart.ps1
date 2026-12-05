# Runs only in a new verification project. Never removes data volumes.
. (Join-Path $PSScriptRoot 'file-hash.ps1')
if ($project -notmatch '^stayora-(phase7|delivery)-[0-9-]+$') {
    throw 'Container recreation requires an owned, temporary verification project'
}
function Restart-Sql([string]$Query) {
    $rows = @($Query | & docker @compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --protocol=socket -uroot -N -B')
    if ($LASTEXITCODE -ne 0) { throw 'Persistence snapshot query failed' }
    $rows
}
function Restart-Identity([string]$Service) {
    $id = (& docker @compose ps -q $Service) -join ''
    if ($LASTEXITCODE -ne 0 -or !$id) { throw "Cannot identify $Service container" }
    $inspection = (& docker inspect $id) -join "`n"
    if ($LASTEXITCODE -ne 0) { throw 'Cannot inspect container ownership' }
    $owner = @($inspection | ConvertFrom-Json)[0].Config.Labels.'com.docker.compose.project'
    if ($owner -cne $project) { throw 'Container project ownership mismatch' }
    $id
}
$snapshotSql = Get-Content -Raw (Join-Path $PSScriptRoot '../tests/sql/persistence.sql')
$oldMysql = Restart-Identity 'mysql'
$volumeNames = @('mysql-data', 'redis-state-data', 'rocketmq-data', 'elasticsearch-data') |
    ForEach-Object { "${project}_$_" }
$beforeVolumes = @(& docker volume inspect --format '{{.Name}} {{.CreatedAt}}' @volumeNames)
if ($LASTEXITCODE -ne 0 -or $beforeVolumes.Count -ne 4) { throw 'Expected four owned persistent volumes' }
Wait-Phase4 {
    (Restart-Sql "SELECT (SELECT COUNT(*) FROM reserve_db.outbox_event WHERE status<>'SENT')+(SELECT COUNT(*) FROM pay_db.outbox_event WHERE status<>'SENT')+(SELECT COUNT(*) FROM marketing_db.outbox_event WHERE status<>'SENT')+(SELECT COUNT(*) FROM marketing_db.draw_attempt WHERE result='PROCESSING');") -eq '0'
} 90 'outbox and draw processing drained before container recreation'
$probeKey = 'acceptance:persistence:' + [Guid]::NewGuid().ToString('N')
$probeValue = [Guid]::NewGuid().ToString('N')
Invoke-Checked docker ($compose + @('exec','-T','redis-state','redis-cli','SET',$probeKey,$probeValue))
Invoke-Checked docker ($compose + @('stop') + $apps)
$before = @(Restart-Sql $snapshotSql)
[IO.File]::WriteAllLines((Join-Path $evidence 'persistence-before.jsonl'), $before, [Text.UTF8Encoding]::new($false))
Invoke-Checked docker ($compose + @('down'))
$services = @('mysql','redis-state','redis-cache','rocketmq-broker','elasticsearch') + $apps
Invoke-Checked docker ($compose + @('up','-d','--no-build','--wait','--wait-timeout','240') + $services)
foreach ($node in $healthUrls) {
    Wait-Phase4 {
        try { (Request "$node/actuator/health").status -eq 'UP' } catch { $false }
    } 120 'service healthy after container recreation with existing volumes'
}
$newMysql = Restart-Identity 'mysql'
$afterVolumes = @(& docker volume inspect --format '{{.Name}} {{.CreatedAt}}' @volumeNames)
if ($LASTEXITCODE -ne 0) { throw 'Cannot inspect preserved volumes' }
$after = @(Restart-Sql $snapshotSql)
[IO.File]::WriteAllLines((Join-Path $evidence 'persistence-after.jsonl'), $after, [Text.UTF8Encoding]::new($false))
$redisValue = (& docker @compose exec -T redis-state redis-cli --raw GET $probeKey) -join ''
if ($LASTEXITCODE -ne 0) { throw 'Cannot read Redis persistence marker' }
$result = [ordered]@{
    mode = 'compose-down-up-preserve-volumes'; oldMysql = $oldMysql; newMysql = $newMysql
    containerRecreated = $oldMysql -cne $newMysql
    sameVolumes = ($beforeVolumes -join "`n") -ceq ($afterVolumes -join "`n")
    sameBusinessRecords = ($before -join "`n") -ceq ($after -join "`n"); recordCount = $before.Count
    redisAofMarkerPreserved = $redisValue -ceq $probeValue
    beforeSha256 = (Get-StayoraFileHash (Join-Path $evidence 'persistence-before.jsonl') -Algorithm SHA256).Hash
    afterSha256 = (Get-StayoraFileHash (Join-Path $evidence 'persistence-after.jsonl') -Algorithm SHA256).Hash
}
$result | ConvertTo-Json | Set-Content (Join-Path $evidence 'persistence-result.json')
Require $result.containerRecreated 'MySQL container identity changes after down and up'
Require $result.sameVolumes 'four persistent volumes retain their creation identities'
Require $result.sameBusinessRecords 'exact order identities, amounts, charge/refund/settlement and draw rows survive recreation'
Require $result.redisAofMarkerPreserved 'Redis state AOF marker survives container recreation'
Invoke-Checked docker ($compose + @('exec','-T','redis-state','redis-cli','DEL',$probeKey))
