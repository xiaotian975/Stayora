[CmdletBinding()]
param([Parameter(Mandatory=$true)][string]$EvidenceDirectory, [string]$BaselineScript)
$ErrorActionPreference='Stop'
$root=Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$evidence=[IO.Path]::GetFullPath($EvidenceDirectory)
New-Item -ItemType Directory -Path $evidence -Force | Out-Null
. (Join-Path $root 'scripts/jmeter-process.ps1')
$nativeLauncher=${function:Start-JMeterProcess}
. (Join-Path $PSScriptRoot 'container-load.ps1')
$tokens=$null; $errors=$null
$ast=[Management.Automation.Language.Parser]::ParseFile((Join-Path $root 'scripts/verify-phase8-perf.ps1'),[ref]$tokens,[ref]$errors)
if($errors.Count){throw ($errors | Out-String)}
foreach($name in @('RunLoad','Get-PerfLoadSpec','Get-PerfOutcome')) {
    $node=$ast.Find({param($n) $n -is [Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq $name},$true)
    . ([scriptblock]::Create($node.Extent.Text))
}
function Assert($Condition,[string]$Message){if(!$Condition){throw $Message}}
$script:reportCalls=New-Object 'System.Collections.Generic.List[object]'
function Checked([string]$Executable,[string[]]$Arguments){
    if($Arguments.Count -ge 2 -and $Arguments[0] -eq 'tests/perf/workload.py' -and $Arguments[1] -eq 'report'){
        $script:reportCalls.Add($Arguments)
    }
}
function Start-JMeterProcess([string]$Java,[string[]]$JvmArguments,[string]$Directory,[string]$OutputFile,[string]$ErrorFile) {
    if ($ContainerLoad) {
        Assert ([IO.Path]::GetExtension($Java) -eq '.exe' -and (Test-Path -LiteralPath $Java -PathType Leaf)) 'Container driver must use one existing executable, not joined command matches'
    }
    $script:launch=@{executable=$Java;arguments=$JvmArguments}
    'fixture result' | Set-Content (Join-Path $roundDir 'load.jtl')
    '{}' | Set-Content (Join-Path $roundDir 'cache-before.json')
    '{}' | Set-Content (Join-Path $roundDir 'cache-after.json')
    $process=[pscustomobject]@{HasExited=$true;ExitCode=0}
    $process | Add-Member ScriptMethod WaitForExit { }
    $process | Add-Member ScriptMethod Dispose { }
    $process
}
$Scenario='P01'; $Diagnostic=$true; $Smoke=$true; $Python='python'
$jmeterJava='C:\fixture java\java.exe'; $jmeterJar='C:\fixture jmeter\bin\ApacheJMeter.jar'
$compose=@('compose','-p','owned-test','--profile','apps')
$project='owned-test'; $loadSpec=Get-PerfLoadSpec 'P01' $true $true 5
foreach($container in @($false,$true)) {
    $ContainerLoad=$container
    $roundDir=Join-Path $evidence $(if($container){'container-1'}else{'native-1'})
    New-Item -ItemType Directory -Path $roundDir -Force | Out-Null
    RunLoad 200 10 30 2000 6000 'fixture-token'
    $properties=Get-Content (Join-Path $roundDir 'load.properties')
    if($container) {
        Assert ($script:launch.arguments -contains 'perf-driver') 'Container service missing'
        Assert ($script:launch.arguments -contains 'owned-test-load-driver') 'Owned driver name missing'
        Assert ($script:launch.arguments -contains '/jmeter/bin/ApacheJMeter.jar') 'Container JMeter path missing'
        Assert ($script:launch.arguments -contains '/evidence/container-1/load.properties') 'Container properties path missing'
        Assert ($properties -contains 'host=reserve-service' -and $properties -contains 'port=18083') 'Wrong container target'
        Assert ($properties -contains 'csv=/evidence/container-1/load.csv') 'Wrong container CSV'
        Assert ($properties -contains 'prepareScript=/perf/prepare-request.groovy') 'Wrong Groovy mount'
        Assert ($properties -contains 'pacingScript=/perf/shared-pacing.groovy') 'Wrong pacing script mount'
    } else {
        Assert ($script:launch.executable -eq $jmeterJava) 'Native executable changed'
        Assert ($script:launch.arguments -contains $jmeterJar) 'Native jar path changed'
        Assert ($properties -contains 'host=127.0.0.1' -and $properties -contains 'port=58083') 'Native target changed'
    }
    Assert ($properties -contains 'qpm=12000' -and $properties -contains 'threads=200') 'Load shape changed'
    Assert ($properties -contains 'pacingMode=native-shared') 'Historical diagnostic pacing changed'
    Assert ($script:launch.arguments -contains '-Xmx512m') 'Load JVM budget changed'
}
Write-Host 'PASS native/container launch, paths, target, phase barrier artifacts and identical JVM/load budgets (mock process)'
$Diagnostic=$false;$Smoke=$false;$ContainerLoad=$false
$loadSpec=Get-PerfLoadSpec 'P01' $false $false 5
$roundDir=Join-Path $evidence 'acceptance-150'
New-Item -ItemType Directory -Path $roundDir -Force | Out-Null
$script:reportCalls.Clear()
RunLoad 150 60 180 9000 27000 'fixture-token'
$properties=Get-Content (Join-Path $roundDir 'load.properties')
Assert ($properties -contains 'qpm=9000' -and $properties -contains 'pacingMode=fractional-shared') 'Acceptance did not select the precise 150 QPS pacer'
Assert ($properties -contains ('pacingScript='+((Join-Path $root 'tests/perf/shared-pacing.groovy').Replace('\','/')))) 'Native pacing script path missing'
Assert ($properties -contains 'warmupCount=9000' -and $properties -contains 'measurementCount=27000') 'Acceptance phase counts changed'
Assert ($script:reportCalls.Count -eq 2) 'Expected two phase reports'
foreach($call in $script:reportCalls){
    Assert ($call -contains '--profile' -and $call -contains 'acceptance' -and $call -contains '150' -and $call -notcontains '--smoke') 'Acceptance report parameters were not preserved'
}
Write-Host 'PASS actual RunLoad selects fractional 150-QPS pacing, both phase sizes and formal report arguments (mock process)'
$loadSpec=Get-PerfLoadSpec 'P01' $false $false 5 $false 400
$roundDir=Join-Path $evidence 'acceptance-150-driver400'
New-Item -ItemType Directory -Path $roundDir -Force | Out-Null
RunLoad 150 60 180 9000 27000 'fixture-token'
$properties=Get-Content (Join-Path $roundDir 'load.properties')
Assert ($properties -contains 'threads=400' -and $properties -contains 'qpm=9000' -and $properties -contains 'warmupCount=9000' -and $properties -contains 'measurementCount=27000') 'Actual launch lost the driver override or changed request rate/counts'
Write-Host 'PASS 400 driver threads reach actual JMeter properties while 150 QPS and phase counts stay fixed (mock process)'
$Diagnostic=$true;$Smoke=$true;$loadSpec=Get-PerfLoadSpec 'P01' $true $true 5
if ($BaselineScript) {
    $baselineTokens=$null; $baselineErrors=$null
    $baselineAst=[Management.Automation.Language.Parser]::ParseFile([IO.Path]::GetFullPath($BaselineScript),[ref]$baselineTokens,[ref]$baselineErrors)
    if($baselineErrors.Count){throw 'Baseline script parse error'}
    $old=$baselineAst.Find({param($n) $n -is [Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq 'RunLoad'},$true)
    . ([scriptblock]::Create($old.Extent.Text))
    $ContainerLoad=$false; $roundDir=Join-Path $evidence 'native-equivalence'
    New-Item -ItemType Directory -Path $roundDir -Force | Out-Null
    RunLoad 200 10 30 2000 6000 'fixture-token'
    $oldLaunch=$script:launch; $oldProperties=@(Get-Content (Join-Path $roundDir 'load.properties'))
    $new=$ast.Find({param($n) $n -is [Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq 'RunLoad'},$true)
    . ([scriptblock]::Create($new.Extent.Text))
    RunLoad 200 10 30 2000 6000 'fixture-token'
    $newProperties=@(Get-Content (Join-Path $roundDir 'load.properties') | Where-Object {$_ -ne 'host=127.0.0.1'})
    Assert ($oldLaunch.executable -ceq $script:launch.executable) 'Default executable changed from baseline'
    Assert (($oldLaunch.arguments -join "`0") -ceq ($script:launch.arguments -join "`0")) 'Default arguments changed from baseline'
    Assert (($oldProperties -join "`n") -ceq ($newProperties -join "`n")) 'Default properties changed beyond explicit loopback host'
    Write-Host 'PASS default native launch arguments and properties match prior actual run (apart from explicit loopback host)'
}

$config=New-ContainerLoadService (Join-Path $root '.tools/apache-jmeter-5.6.3') $PSScriptRoot $evidence
Assert ($config.Contains('pull_policy: never') -and $config.Contains("mem_limit: '1g'")) 'Driver image/resource policy missing'
Assert (!$config.Contains('ports:') -and $config.Contains(':/jmeter:ro') -and $config.Contains(':/perf:ro')) 'Driver mount/port scope changed'
$config | Set-Content (Join-Path $evidence 'driver-service.yml') -Encoding UTF8
$rejected=$false
try { & (Join-Path $root 'scripts/verify-phase8-perf.ps1') -JMeterHome 'unused' -ContainerLoad }
catch { $rejected=$_.Exception.Message -match 'diagnostic-only' }
Assert $rejected 'Container driver must reject formal mode before doing work'
Assert (!(Get-PerfOutcome $true $true $true).formalAcceptanceEligible) 'Diagnostic became formally eligible'
Write-Host 'PASS no published driver ports, read-only tools, explicit container budget and formal-mode rejection'

$script:driverId='a'*64
$script:ownedLabels='{"com.docker.compose.project":"owned-test","com.docker.compose.service":"perf-driver"}'; $script:stops=0
$script:missing=$false; $script:badImage=$false
function docker {
    if($args[0] -eq 'compose'){
        Assert ($args -contains 'owned-test' -and $args[-1] -eq 'reserve-service') 'Driver image lookup must use the owned Compose project'
        ('b'*64); $global:LASTEXITCODE=0
    }
    elseif($args[0] -eq 'inspect'){
        if($script:missing){$global:LASTEXITCODE=1; return}
        if($args -contains '{{.Image}}'){
            if($script:badImage){'invalid-image'}else{('sha256:'+('c'*64))}
        }
        else{"$script:driverId|$script:ownedLabels"}
        $global:LASTEXITCODE=0
    }
    elseif($args[0] -eq 'stop'){
        Assert ($args[-1] -eq $script:driverId) 'Cleanup must use verified ID, not mutable name'
        $script:stops++; $global:LASTEXITCODE=0; 'stopped'
    }
    else{throw 'Unexpected Docker operation'}
}
Stop-ContainerLoad 'owned-test' $evidence
Assert ($script:stops -eq 1) 'Owned driver was not stopped'
$script:ownedLabels='{"com.docker.compose.project":"other-project","com.docker.compose.service":"perf-driver"}'; $rejected=$false
try { Stop-ContainerLoad 'owned-test' $evidence } catch {$rejected=$true}
Assert ($rejected -and $script:stops -eq 1) 'Foreign container was stopped'
$script:missing=$true
Stop-ContainerLoad 'owned-test' $evidence
Assert ($script:stops -eq 1) 'Missing driver should not trigger a stop'
$script:missing=$false
Write-Host 'PASS cleanup checks both ownership labels and refuses a foreign container (mock Docker)'
$override=Join-Path $evidence 'pinned-driver.compose.yml'
[IO.File]::WriteAllText($override,"services:`n"+$config)
$pinned=Set-ContainerLoadImage $compose $override $evidence
Assert ($pinned -eq ('sha256:'+('c'*64))) 'Wrong driver image selected'
Assert ([IO.File]::ReadAllText($override).Contains("image: $pinned")) 'Image ID not pinned in Compose'
$script:badImage=$true
$before=(Get-FileHash -LiteralPath $override).Hash; $rejected=$false
try { Set-ContainerLoadImage $compose $override $evidence | Out-Null } catch {$rejected=$true}
Assert ($rejected -and (Get-FileHash -LiteralPath $override).Hash -eq $before) 'Invalid image lookup changed the configuration'
Write-Host 'PASS driver reuses this run reserve image by immutable ID without another image pull (mock Docker)'

# Unlike the launch fixture above, exercise the real Windows native launcher.
# Docker --version does not connect to the engine or create a container.
${function:Start-JMeterProcess}=$nativeLauncher
$dockerExe=(Get-Command docker.exe -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
$stdout=Join-Path $evidence 'native-docker-version.log'
$stderr=Join-Path $evidence 'native-docker-version-stderr.log'
$process=Start-JMeterProcess $dockerExe @('--version') $root $stdout $stderr
try {
    Assert ($process.WaitForExit(10000)) 'Docker CLI native startup timed out'
    Assert ($process.ExitCode -eq 0) 'Docker CLI native startup failed'
    Assert ([IO.File]::ReadAllText($stdout).Contains('Docker version')) 'Docker CLI native output missing'
} finally { $process.Dispose() }
Write-Host 'PASS real Docker exe startup and exit-code capture through the shared launcher; no engine action'
