[CmdletBinding()]
param([Parameter(Mandatory=$true)][string]$EvidenceDirectory)
$ErrorActionPreference='Stop'
$root=Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$directory=[IO.Path]::GetFullPath($EvidenceDirectory)
New-Item -ItemType Directory -Force $directory | Out-Null
$tokens=$null; $errors=$null
$ast=[Management.Automation.Language.Parser]::ParseFile((Join-Path $root 'scripts/verify-phase8-perf.ps1'),[ref]$tokens,[ref]$errors)
if($errors.Count){throw ($errors | Out-String)}
$node=$ast.Find({param($n) $n -is [Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq 'Read-PerfContainerStats'},$true)
. ([scriptblock]::Create($node.Extent.Text))
$app='a'*64; $driver='b'*64
function Get-ContainerLoadId([string]$Project,[string]$Directory) {
    if($Project -ne 'owned-project'){throw 'Unexpected project lookup'}
    if($script:present){$driver}
}
function docker {
    $script:calls++
    $script:history+=,@($args)
    if($args[0] -ne 'stats'){throw 'Unexpected Docker mutation or global operation'}
    if($script:calls -eq 1 -or $script:retryFails){Write-Error 'EOF' -ErrorAction Continue; $global:LASTEXITCODE=1}
    else {'{"Name":"owned-app"}'; $global:LASTEXITCODE=0}
}
function Exercise([string]$Name,[bool]$Exited,[int]$ExitCode,[bool]$Present,[bool]$RetryFails,[bool]$Success) {
    $folder=Join-Path $directory $Name
    New-Item -ItemType Directory -Force $folder | Out-Null
    $script:calls=0; $script:history=@(); $script:present=$Present; $script:retryFails=$RetryFails
    $process=[pscustomobject]@{HasExited=$Exited;ExitCode=$ExitCode}
    $caught=$false
    try {$rows=@(Read-PerfContainerStats @($app,$driver) $driver $process 'owned-project' $folder)}
    catch {$caught=$true}
    if($Success){
        if($caught -or $rows.Count -ne 1 -or $script:calls -ne 2){throw 'Successful exited-driver recovery did not work'}
        if($script:history[1] -contains $driver -or !($script:history[1] -contains $app)){throw 'Retry exceeded the original owned application IDs'}
    } else {
        if(!$caught){throw "Unexpected stats success: $Name"}
        $expected=if($RetryFails){2}else{1}
        if($script:calls -ne $expected){throw "Unexpected retry for $Name"}
    }
}
Exercise 'successful-exit-removed' $true 0 $false $false $true
Exercise 'driver-still-running' $false 0 $false $false $false
Exercise 'driver-failed' $true 1 $false $false $false
Exercise 'driver-still-present' $true 0 $true $false $false
Exercise 'application-stats-fail' $true 0 $false $true $false
$script:calls=0; $caught=$false
try {$null=Read-PerfContainerStats @() '' $null 'owned-project' $directory}catch{$caught=$true}
if(!$caught -or $script:calls){throw 'An empty list must never run global Docker stats'}
Write-Host 'PASS PS5.1 EOF recovery only for a successful removed driver; live/failed/present driver and remaining-app errors still fail; no global stats'
