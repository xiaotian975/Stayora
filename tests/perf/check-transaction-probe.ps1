[CmdletBinding()]
param([Parameter(Mandatory=$true)][string]$EvidenceDirectory, [string]$BaselineScript)
$ErrorActionPreference='Stop'
$root=Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$directory=[IO.Path]::GetFullPath($EvidenceDirectory)
New-Item -ItemType Directory -Force $directory | Out-Null
. (Join-Path $root 'use-stayora-tools.ps1')
. (Join-Path $root 'scripts/jmeter-process.ps1')
. (Join-Path $PSScriptRoot 'transaction-probe.ps1')
function Checked([string]$Executable,[string[]]$Arguments) {
    & $Executable @Arguments
    if ($LASTEXITCODE -ne 0) { throw "Probe check tool exited $LASTEXITCODE" }
}
$agent=Compile-TransactionProbe $root (Join-Path $directory 'agent')
$spring=@('spring-core','spring-jcl','spring-beans','spring-aop','spring-context','spring-expression','spring-tx','spring-jdbc')
$jars=@(foreach($name in $spring){Join-Path $root ".tools/phase6-maven/org/springframework/$name/5.3.23/$name-5.3.23.jar"})
$jars+=Join-Path $root '.tools/phase6-maven/com/zaxxer/HikariCP/4.0.3/HikariCP-4.0.3.jar'
$jars+=Join-Path $root '.tools/phase6-maven/org/slf4j/slf4j-api/1.7.36/slf4j-api-1.7.36.jar'
foreach($jar in $jars){if(!(Test-Path -LiteralPath $jar)){throw "Missing existing local dependency: $jar"}}
$classes=Join-Path $directory 'fixture-classes'
New-Item -ItemType Directory -Force $classes | Out-Null
$sources=@(Get-ChildItem (Join-Path $PSScriptRoot 'transaction-fixture') -Recurse -Filter '*.java' | ForEach-Object FullName)
Checked (Join-Path $env:JAVA_HOME 'bin/javac.exe') (@('-encoding','UTF-8','-source','8','-target','8','-cp',($jars -join ';'),'-d',$classes)+$sources)
$data=Join-Path $directory 'probe.jsonl'
$fixtureClassPath = (@($classes) + $jars) -join ';'
$process=Start-JMeterProcess (Join-Path $env:JAVA_HOME 'bin/java.exe') @("-javaagent:${agent}=$data",'-cp',$fixtureClassPath,'TransactionProbeExercise') $root (Join-Path $directory 'exercise-stdout.log') (Join-Path $directory 'exercise-stderr.log')
try {
    if(!$process.WaitForExit(30000)){$process.Kill();throw 'Transaction probe fixture timed out'}
    if($process.ExitCode -ne 0){throw "Transaction probe fixture failed. See $directory/exercise-stderr.log"}
} finally {$process.Dispose()}
$last=Get-Content -LiteralPath $data -Encoding UTF8 | Select-Object -Last 1 | ConvertFrom-Json
if(!$last.final -or $last.errors -ne 0 -or $last.openLeases -ne 0){throw 'Probe failed to finish without instrumentation errors or leaked observations'}
if($last.transformed.Count -ne 5){throw 'Expected all five target classes to be instrumented'}
foreach($stage in @('booking.prepare','booking.holdAndPlace','outbox.claim','outbox.ack','outbox.consume')) {
    foreach($operation in @('scope','acquire','usage','commit')) {
        $metric=$last.metrics."${operation}:$stage"
        if(!$metric -or $metric.count -lt 1 -or $metric.totalNanos -le 0){throw "Missing $operation for $stage"}
    }
}
if($last.metrics.'commit:booking.prepare'.count -ne 3 -or $last.metrics.'commit:booking.prepare'.failed -ne 1){throw 'Post-body commit failure was not attributed to prepare'}
if($last.metrics.'rollback:booking.prepare'.count -ne 1 -or $last.metrics.'scope:booking.prepare'.failed -ne 2){throw 'Rollback/body failure attribution changed'}
if($last.metrics.'acquire:booking.prepare'.maxNanos -lt 20000000){throw 'The wait before the method body was not attributed to prepare'}
if((Get-Content -LiteralPath $data -Raw).Contains('not-recorded')){throw 'Probe unexpectedly recorded method arguments'}
Write-Host 'PASS real Hikari 4.0.3 / Spring 5.3.23, transaction boundaries, acquisition/usage/commit stages, exceptions and zero leaked observations'

$tokens=$null; $parseErrors=$null
$ast=[Management.Automation.Language.Parser]::ParseFile((Join-Path $root 'scripts/verify-phase8-perf.ps1'),[ref]$tokens,[ref]$parseErrors)
if($parseErrors.Count){throw ($parseErrors | Out-String)}
$composeNode=$ast.Find({param($node) $node -is [Management.Automation.Language.FunctionDefinitionAst] -and $node.Name -eq 'New-PerfCompose'},$true)
. ([scriptblock]::Create($composeNode.Extent.Text))
$apps=@('reserve-service'); $pools=@{'reserve-service'=24}
$defaultConfig=New-PerfCompose $apps $pools 256 1024 192 'C:/fixture/memory.sh' 32 0
if($defaultConfig.Contains('transaction-probe') -or $defaultConfig.Contains('-javaagent')){throw 'Default compose unexpectedly loads the probe'}
$profileConfig=New-PerfCompose $apps $pools 256 1024 192 'C:/fixture/memory.sh' 32 0 '' '' 'C:/fixture/agent.jar' 'C:/fixture/profile'
if(!$profileConfig.Contains('-javaagent:/stayora/transaction-probe.jar=/transaction-profile/probe.jsonl') -or !$profileConfig.Contains('C:/fixture/agent.jar:/stayora/transaction-probe.jar:ro')){throw 'Probe mounts or JVM option missing'}
if(!$profileConfig.Contains("mem_limit: '1024m'") -or !$profileConfig.Contains("SERVER_TOMCAT_THREADS_MAX: '32'") -or !$profileConfig.Contains('-Xmx192m')){throw 'Probe changed the configured resource budgets'}
if($BaselineScript){
    $oldAst=[Management.Automation.Language.Parser]::ParseFile([IO.Path]::GetFullPath($BaselineScript),[ref]$tokens,[ref]$parseErrors)
    if($parseErrors.Count){throw 'Baseline script parse failed'}
    $oldNode=$oldAst.Find({param($node) $node -is [Management.Automation.Language.FunctionDefinitionAst] -and $node.Name -eq 'New-PerfCompose'},$true)
    . ([scriptblock]::Create($oldNode.Extent.Text))
    $oldConfig=New-PerfCompose $apps $pools 256 1024 192 'C:/fixture/memory.sh' 32 0
    if($oldConfig -cne $defaultConfig){throw 'Default compose changed from the last real diagnostic'}
}
$rejected=$false
try { & (Join-Path $root 'scripts/verify-phase8-perf.ps1') -JMeterHome 'unused' -TransactionProfile }
catch {$rejected=$_.Exception.Message -match 'diagnostic-only'}
if(!$rejected){throw 'Formal mode failed to reject transaction profiling before any work'}
Write-Host 'PASS diagnostic-only guard, probe-free default compose, unchanged resource budgets and baseline compatibility'
