[CmdletBinding()]
param()
$ErrorActionPreference='Stop'
$root=Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$tokens=$null; $errors=$null
$ast=[Management.Automation.Language.Parser]::ParseFile((Join-Path $root 'scripts/verify-phase8-perf.ps1'),[ref]$tokens,[ref]$errors)
if($errors.Count){throw ($errors | Out-String)}
foreach($name in @('Get-PerfLoadSpec','Get-PerfOutcome','Test-PerfRound','Get-P01AcceptanceSummary','Test-StopAfterPerfRound')) {
    $node=$ast.Find({param($n) $n -is [Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq $name},$true)
    if(!$node){throw "Missing policy function: $name"}
    . ([scriptblock]::Create($node.Extent.Text))
}
function Assert($Value,[string]$Message){if(!$Value){throw $Message}}
$normal=Get-PerfLoadSpec 'P01' $false $false 5
Assert ($normal.qps -eq 150 -and $normal.p99LimitMs -eq 1500) 'Wrong acceptance target'
Assert ($normal.warmCount -eq 9000 -and $normal.measureCount -eq 27000) 'Wrong acceptance phase sizes'
Assert ($normal.warmSeconds -eq 60 -and $normal.measureSeconds -eq 180 -and $normal.threads -eq 200) 'Duration or thread budget changed'
Assert ($normal.criteriaVersion -eq 'phase8-v3-p01-150qps-1500ms') 'Missing criterion version'
Assert ($normal.pacingMode -eq 'fractional-shared') '150 QPS must retain fractional pacing'
$stress=Get-PerfLoadSpec 'P01' $false $false 5 $true
Assert ($stress.qps -eq 200 -and $stress.warmCount -eq 12000 -and $stress.measureCount -eq 36000 -and $stress.profile -eq 'stress') 'Wrong stress workload'
Assert ($stress.pacingMode -eq 'native-shared') '200 QPS stress pacing changed'
$diagnostic=Get-PerfLoadSpec 'P01' $true $true 5
Assert ($diagnostic.qps -eq 200 -and $diagnostic.warmCount -eq 2000 -and $diagnostic.measureCount -eq 6000 -and $diagnostic.profile -eq 'diagnostic') 'Historical short diagnostic changed'
$cache=Get-PerfLoadSpec 'P03' $false $false 5
Assert ($cache.qps -eq 500 -and $cache.warmCount -eq 30000 -and $cache.measureCount -eq 90000) 'P03 workload changed'
Assert ($cache.pacingMode -eq 'native-shared' -and $diagnostic.pacingMode -eq 'native-shared') 'P03 or historical diagnostic pacing changed'
Write-Output 'PASS 150 QPS acceptance / 200 QPS stress / diagnostic / P03 phase sizes and profiles'
$largerDriver=Get-PerfLoadSpec 'P01' $false $false 5 $false 400
Assert ($largerDriver.threads -eq 400 -and $largerDriver.qps -eq 150 -and $largerDriver.p99LimitMs -eq 1500 -and $largerDriver.warmCount -eq 9000 -and $largerDriver.measureCount -eq 27000 -and $largerDriver.criteriaVersion -eq $normal.criteriaVersion) 'Driver capacity override changed the workload or acceptance criteria'
$binding=[scriptblock]::Create($ast.ParamBlock.Extent.Text + '; $JMeterThreads')
Assert ((& $binding -JMeterHome '.' -JMeterThreads 400) -eq 400) 'Public driver thread override missing'
Assert ((& $binding -JMeterHome '.') -eq 0) 'Profile-default thread selection changed'
$rejected=$false
try { & (Join-Path $root 'scripts/verify-phase8-perf.ps1') -JMeterHome 'not-used' -JMeterThreads 1 }
catch { $rejected=$_.Exception.Message -match 'JMeterThreads must be' }
Assert $rejected 'Invalid driver size must fail before environment mutation'
Write-Output 'PASS explicit driver capacity preserves 150 QPS, duration, request counts and latency gate; invalid sizes fail early'

$warm=[pscustomobject]@{checks=[pscustomobject]@{complete_workload=$true;all_requests_successful=$true}}
$measurement=[pscustomobject]@{passed=$false;functional_passed=$true}
Assert (Test-PerfRound 'P01' $true $true $warm $measurement 'off' 0 $false $true) 'Stress must retain valid observations when reference latency fails'
Assert (!(Test-PerfRound 'P01' $false $true $warm $measurement 'off' 0 $false $true)) 'Stress cannot hide inconsistent orders'
Assert (!(Test-PerfRound 'P01' $true $false $warm $measurement 'off' 0 $false $true)) 'Stress cannot hide undrained Outbox'
$warm.checks.all_requests_successful=$false
Assert (!(Test-PerfRound 'P01' $true $true $warm $measurement 'off' 0 $false $true)) 'Stress cannot hide warmup failures'
$result=Get-PerfOutcome $false $false $true $true
Assert (!$result.passed -and !$result.formalAcceptanceEligible) 'Stress was promoted to formal acceptance'
$result=Get-PerfOutcome $false $false $true
Assert ($result.passed -and $result.formalAcceptanceEligible) 'Acceptance round lost its eligibility'
Write-Output 'PASS stress observations retain correctness/drain gates and can never count as formal acceptance'

$eligible=[pscustomobject]@{passed=$true;formalAcceptanceEligible=$true;criteriaVersion=$normal.criteriaVersion}
Assert (!(Get-P01AcceptanceSummary @($eligible) $normal.criteriaVersion).formalPerformanceAccepted) 'One round cannot complete phase acceptance'
Assert (Get-P01AcceptanceSummary @($eligible,$eligible,$eligible) $normal.criteriaVersion).formalPerformanceAccepted 'Three successful rounds must complete phase acceptance'
$ineligible=[pscustomobject]@{passed=$true;formalAcceptanceEligible=$false;criteriaVersion=$normal.criteriaVersion}
Assert (!(Get-P01AcceptanceSummary @($eligible,$eligible,$ineligible) $normal.criteriaVersion).formalPerformanceAccepted) 'An ineligible observation cannot complete acceptance'
$legacy=[pscustomobject]@{passed=$true;formalAcceptanceEligible=$true;criteriaVersion='phase8-v2-p03-steady-dates'}
Assert (!(Get-P01AcceptanceSummary @($eligible,$eligible,$legacy) $normal.criteriaVersion).formalPerformanceAccepted) 'Historical criteria cannot count toward new acceptance'
Write-Output 'PASS one round remains incomplete; three eligible rounds pass; stress and historical criteria cannot be promoted'
Assert (Test-StopAfterPerfRound 'P01' $false $false $false $false) 'A failed acceptance round must stop the batch'
Assert (!(Test-StopAfterPerfRound 'P01' $false $false $false $true)) 'Successful acceptance rounds must continue'
Assert (!(Test-StopAfterPerfRound 'P01' $false $false $true $false)) 'Stress observation must retain its requested rounds'
Assert (!(Test-StopAfterPerfRound 'P01' $true $true $false $false)) 'Diagnostic behavior changed'
Assert (!(Test-StopAfterPerfRound 'P03' $false $false $false $false)) 'P03 behavior changed'
Write-Output 'PASS failed P01 acceptance stops after cleanup; successful rounds, stress, diagnostics and P03 keep their behavior'

foreach($arguments in @(@{Stress=$true;Smoke=$true},@{Stress=$true;Diagnostic=$true},@{Stress=$true;Scenario='P03'})) {
    $rejected=$false
    try { & (Join-Path $root 'scripts/verify-phase8-perf.ps1') -JMeterHome 'not-used' @arguments }
    catch { $rejected=$_.Exception.Message -match 'Stress is P01-only' }
    Assert $rejected 'Conflicting stress switches must fail before build or Docker'
}
Write-Output 'PASS incompatible stress flags fail before any environment mutation'
