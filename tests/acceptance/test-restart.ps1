# Mocks Docker and HTTP only: proves failure detection, never starts containers.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$testRoot = Join-Path $root ('.tools/restart-control-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory $testRoot | Out-Null
$cases = @()
foreach ($scenario in @('preserved','amount-changed','redis-lost','volume-replaced','container-reused','foreign-owner')) {
    $project = 'stayora-delivery-20990101-000000-000'
    $compose = @('compose','-p',$project)
    $apps = @('user-service','hotel-service','reserve-service','pay-service','marketing-service','task-service')
    $healthUrls = @('http://fixture')
    $evidence = Join-Path $testRoot $scenario
    New-Item -ItemType Directory $evidence | Out-Null
    $control = @{recreated=$false;downCount=0;probe=''}
    function docker {
        $argsList = @($args)
        $query = ($input | Out-String)
        $global:LASTEXITCODE = 0
        if ($argsList -contains '--volumes') { throw 'Restart must never delete volumes' }
        if ($argsList[0] -eq 'volume') {
            foreach ($suffix in @('mysql-data','redis-state-data','rocketmq-data','elasticsearch-data')) {
                $created = if ($control.recreated -and $scenario -eq 'volume-replaced' -and $suffix -eq 'mysql-data') { 'NEW' } else { 'ORIGINAL' }
                "${project}_${suffix} $created"
            }
        } elseif ($argsList[0] -eq 'inspect') {
            $owner = if ($scenario -eq 'foreign-owner') { 'another-project' } else { $project }
            '[{"Config":{"Labels":{"com.docker.compose.project":"' + $owner + '"}}}]'
        } elseif ($argsList -contains 'ps') {
            if ($control.recreated -and $scenario -ne 'container-reused') { 'new-mysql' } else { 'old-mysql' }
        } elseif ($argsList -contains 'down') {
            $control.downCount++
        } elseif ($argsList -contains 'up') {
            $control.recreated = $true
        } elseif ($argsList -contains 'redis-cli') {
            if ($argsList -contains 'SET') { $control.probe = $argsList[-1] }
            if ($argsList -contains 'GET') {
                if ($scenario -eq 'redis-lost') { '' } else { $control.probe }
            }
        } elseif ($argsList -contains 'mysql' -and $argsList -contains 'exec') {
            if ($query -like '*outbox_event*') { '0' }
            elseif ($control.recreated -and $scenario -eq 'amount-changed') { '["charge","same-id",34901]' }
            else { '["charge","same-id",34900]' }
        }
    }
    function Invoke-Checked([string]$Command,[string[]]$Arguments) { $null = & $Command @Arguments }
    function Request { @{status='UP'} }
    function Wait-Phase4([scriptblock]$Check,[int]$Seconds,[string]$Label) {
        if (!(& $Check)) { throw "Unexpected mock wait failure: $Label" }
    }
    function Require($Condition,[string]$Label) { if (!$Condition) { throw "FAIL $Label" } }
    $caught = ''
    try { & (Join-Path $root 'scripts/check-phase8-restart.ps1') }
    catch { $caught = $_.Exception.Message }
    $expected = switch ($scenario) {
        'preserved' { '' }
        'amount-changed' { 'exact order identities' }
        'redis-lost' { 'Redis state AOF marker' }
        'volume-replaced' { 'four persistent volumes' }
        'container-reused' { 'MySQL container identity' }
        'foreign-owner' { 'ownership mismatch' }
    }
    if (($expected -eq '' -and $caught) -or ($expected -and $caught -notlike "*$expected*")) {
        throw "Unexpected result in ${scenario}: $caught"
    }
    if ($scenario -eq 'foreign-owner' -and $control.downCount -ne 0) { throw 'Foreign project was touched' }
    if ($scenario -ne 'foreign-owner' -and $control.downCount -ne 1) { throw "Expected one container recreation in $scenario, got $($control.downCount)" }
    $cases += @{scenario=$scenario;passed=$true;expectedFailure=($expected -ne '')}
}
@{kind='offline persistence control tests';liveDockerExecuted=$false;passed=$true;cases=$cases} | ConvertTo-Json -Depth 4
