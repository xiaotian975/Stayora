# Offline fixture checks. These execute the real regression assertions with controlled
# HTTP replies; they do not replace real MySQL/ES/HTTP integration regression.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$source = Get-Content -LiteralPath (Join-Path $root 'scripts/verify-phase1.ps1') -Encoding UTF8 -Raw
$tokens=$null; $parseErrors=$null
[void][Management.Automation.Language.Parser]::ParseInput($source,[ref]$tokens,[ref]$parseErrors)
if ($parseErrors.Count) { throw ($parseErrors | Out-String) }
$begin=$source.IndexOf('    # V2 supplies hotels 1/2;')
$end=$source.IndexOf('    $calendar = Request ', $begin)
if ($begin -lt 0 -or $end -le $begin) { throw 'Cannot locate catalog assertion block' }
$catalogAssertions=[scriptblock]::Create($source.Substring($begin,$end-$begin))
$searchAssertions=Join-Path $root 'scripts/check-phase6-search.ps1'

# Cross-check the fixed expectation against all checked-in demo migrations.
$sql = (Get-ChildItem (Join-Path $root 'hotel-service/src/main/resources/db/demo') -Filter '*.sql' | Sort-Object Name |
    ForEach-Object { Get-Content -LiteralPath $_.FullName -Raw -Encoding UTF8 }) -join "`n"
$seedIds=@{hotel=@();room_type=@();room=@()}
foreach ($block in [regex]::Matches($sql,'(?s)INSERT INTO (hotel|room_type|room)\([^;]+?\) VALUES(?<rows>.*?);')) {
    $name=$block.Groups[1].Value
    $seedIds[$name] += @([regex]::Matches($block.Groups['rows'].Value,'\(\s*(\d+)\s*,') |
        ForEach-Object { [long]$_.Groups[1].Value })
}
if (($seedIds.hotel -join ',') -ne '1,2,3,4,5' -or $seedIds.room_type.Count -ne 10 -or $seedIds.room.Count -ne 15) {
    throw 'Checked-in seed data no longer matches five hotels / ten types / fifteen rooms'
}
if ($source -notmatch "\`$normalized -eq '3,5,10,15,10,15,15,3'") { throw 'SQL row-count expectation is stale' }

$hotel='http://fixture'; $a='user'; $operator='operator'
function Require($Condition,[string]$Label) { if (!$Condition) { throw "FAIL $Label" } }
function Wait-Phase4([scriptblock]$Check,[int]$Seconds,[string]$Label) { Require (& $Check) $Label }
function Request {
    param([string]$Uri,[string]$Method='GET',[string]$Token,$Body,[int]$Expected=200)
    if ($Expected -ne 200) { return }
    if ($Method -eq 'PUT') { $global:stayoraDemoFixtureEnabled=[bool]$Body.enabled; return }
    if ($Uri -match '/operator/hotels/search/rebuild$') {
        return @{indexed=$(if ($global:stayoraDemoFixtureCase -eq 'bad-rebuild') {2} else {5})}
    }
    if ($Uri -match '/hotels/(\d+)/room-types$') {
        $id=[int]$Matches[1]
        @{id=$id*100+1}
        if (!($global:stayoraDemoFixtureCase -eq 'missing-type' -and $id -eq 3)) { @{id=$id*100+2} }
        return
    }
    if ($Uri -match '/hotels/search$') {
        $ids=if($global:stayoraDemoFixtureCase -eq 'missing-hotel'){@(1,2)}else{@(1,2,3,4,5)}
        foreach ($id in $ids) { @{id=$id} }
        return
    }
    if ($Uri -match 'no-such-tag') { return }
    if ($Uri -match 'q=west') { return @{id=2} }
    if ($Uri -match 'q=updated') { if($global:stayoraDemoFixtureEnabled){@{id=2}}; return }
    if ($Uri -match 'radiusKm=1(?:&|$)') { return @{id=1;roomTypes=@(101,102);distanceKm=0} }
    if ($Uri -match 'radiusKm=10(?:&|$)') {
        $ids=if($global:stayoraDemoFixtureCase -eq 'bad-order'){@(1,5,3,4,2)}else{@(1,3,5,4,2)}
        $distance=@{1=0.0;3=1.62;5=1.78;4=2.99;2=4.82}
        if($global:stayoraDemoFixtureCase -eq 'bad-distance'){$distance[3]=99.0}
        foreach($id in $ids){@{id=$id;distanceKm=$distance[$id]}}
        return
    }
    throw "Unexpected fixture request: $Method $Uri"
}
function Invoke-RestMethod {
    param([string]$Uri,[int]$TimeoutSec)
    if ($Uri -match '/_count$') { return @{count=$(if($global:stayoraDemoFixtureCase -eq 'bad-count'){4}else{5})} }
    return @{_source=@{enabled=$global:stayoraDemoFixtureEnabled};_version=5}
}

$cases=@{
    normal=$null
    'missing-hotel'='5 demo hotels'
    'missing-type'='demo room types for hotel 3'
    'bad-rebuild'='search rebuild indexes'
    'bad-order'='all five geo results'
    'bad-distance'='all five geo results'
    'bad-count'='repeated rebuild retains'
}
foreach($case in @('normal','missing-hotel','missing-type','bad-rebuild','bad-order','bad-distance','bad-count')) {
    $global:stayoraDemoFixtureCase=$case; $global:stayoraDemoFixtureEnabled=$true
    $failure=$null
    try { . $catalogAssertions; & $searchAssertions } catch { $failure=$_.Exception.Message }
    if ($case -eq 'normal') {
        if ($failure) { throw "Normal five-hotel fixture rejected: $failure" }
    } elseif (!$failure -or !$failure.Contains($cases[$case])) {
        throw "Fixture $case did not reject the expected mismatch: $failure"
    }
    Write-Host "PASS demo catalog fixture: $case"
}
Write-Host 'PASS seed identities/counts, catalog API assertions and ES rebuild/distance/version test flow (offline fixtures).'
Remove-Variable -Scope Global -Name stayoraDemoFixtureCase,stayoraDemoFixtureEnabled -ErrorAction SilentlyContinue
