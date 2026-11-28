# Runs inside the isolated phase 7 suite after injected failures have been recovered.
$sql = Get-Content (Join-Path $PSScriptRoot '../tests/sql/invariants.sql') -Raw
$output = @($sql | & docker @compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --protocol=socket -uroot -N -B')
if ($LASTEXITCODE -ne 0) { throw 'Cross-service SQL assertions failed to execute' }
$snapshot = if (Test-Path (Join-Path $evidence 'invariants-before-restart.tsv')) { 'invariants-after-restart.tsv' } else { 'invariants-before-restart.tsv' }
$output | Set-Content (Join-Path $evidence $snapshot)
if ($output.Count -ne 10) { throw 'Expected ten invariant checks' }
foreach ($line in $output) {
    $fields = $line -split "`t"
    if ($fields.Count -ne 2 -or $fields[1] -notmatch '^\d+$') { throw "Invalid invariant row: $line" }
    Require ([long]$fields[1] -eq 0) $fields[0]
}
