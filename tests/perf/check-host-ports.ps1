[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$path = Join-Path $root 'scripts/verify-phase8-perf.ps1'
$tokens = $null; $errors = $null
$ast = [Management.Automation.Language.Parser]::ParseFile($path, [ref]$tokens, [ref]$errors)
if ($errors.Count) { throw ($errors | Out-String) }
foreach ($name in @('Open-PerfPortProbe','Assert-PerfHostPorts')) {
    $node = $ast.Find({ param($n) $n -is [Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq $name }, $true)
    if (!$node) { throw "Missing $name" }
    . ([scriptblock]::Create($node.Extent.Text))
}
$nativeProbe = ${function:Open-PerfPortProbe}
$temporary = Join-Path ([IO.Path]::GetTempPath()) ('stayora-port-check-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $temporary | Out-Null
function Assert($Condition, [string]$Message) { if (!$Condition) { throw $Message } }
function Reset-Probes {
    $script:opened = @(); $script:stopped = @(); $script:blocked = @()
}
function Open-PerfPortProbe([int]$Port) {
    if ($Port -in $script:blocked) { throw "Simulated host bind denial on $Port" }
    $script:opened += $Port
    $probe = [pscustomobject]@{Port=$Port}
    $probe | Add-Member -MemberType ScriptMethod -Name Stop -Value { $script:stopped += $this.Port }
    $probe
}
try {
    Reset-Probes
    Assert-PerfHostPorts @{'marketing-service'=48085;'reserve-service'=58083} $temporary
    $rows = Get-Content (Join-Path $temporary 'host-port-preflight.json') -Raw | ConvertFrom-Json
    Assert ($rows.Count -eq 2 -and !@($rows | Where-Object { !$_.available }).Count) 'Successful port evidence missing'
    Assert (($script:opened -join ',') -eq ($script:stopped -join ',')) 'Successful probes leaked sockets'
    Write-Host 'PASS available ports recorded and all probes released'

    Reset-Probes; $script:blocked = @(58085)
    $caught = ''
    try { Assert-PerfHostPorts @{'a-service'=58081;'marketing-service'=58085;'z-service'=58086} $temporary }
    catch { $caught = $_.Exception.Message }
    Assert ($caught -match 'marketing-service=58085' -and $caught -match '-MarketingPort') 'Bind failure must identify port and override'
    Assert (($script:opened -join ',') -eq '58081,58086') 'Check must inspect every port'
    Assert (($script:opened -join ',') -eq ($script:stopped -join ',')) 'Failure path leaked successful probes'
    $rows = Get-Content (Join-Path $temporary 'host-port-preflight.json') -Raw | ConvertFrom-Json
    Assert (@($rows | Where-Object { !$_.available -and $_.port -eq 58085 }).Count -eq 1) 'Bind error evidence missing'
    Assert (Test-Path (Join-Path $temporary 'failure-error.log')) 'Failure summary missing'
    Write-Host 'PASS bind denial recorded, other ports inspected and every socket released'

    Reset-Probes; $caught = ''
    try { Assert-PerfHostPorts @{'marketing-service'=58083;'reserve-service'=58083} $temporary }
    catch { $caught = $_.Exception.Message }
    Assert ($caught -match 'more than one service' -and !$script:opened.Count) 'Duplicate mapping must fail before binding'
    Write-Host 'PASS duplicate mapping rejected before binding'

    $entry = $ast.EndBlock.Statements | Where-Object { $_ -is [Management.Automation.Language.TryStatementAst] } | Select-Object -Last 1
    $body = $entry.Body.Extent.Text
    Assert ($body.IndexOf('Assert-PerfHostPorts $hostPorts $report') -lt $body.IndexOf('Assert-DockerEngine $report')) 'Port check must precede Docker and build'
    Assert ($body.Contains('STAYORA_MARKETING_PORT=[string]$MarketingPort')) 'Compose environment must use selected port'
    Assert ($body.Contains('$port = $appPorts[$app]') -and !$body.Contains('foreach ($port in 58081..58086)')) 'Health and metrics must use selected port'
    Assert ($body.Contains('appHostPorts=$appPorts')) 'Selected ports must be archived'
    $binding = [scriptblock]::Create($ast.ParamBlock.Extent.Text + '; $MarketingPort')
    Assert ((& $binding -JMeterHome '.' -MarketingPort 48085) -eq 48085) 'Alternate mapping not accepted'
    Assert ((& $binding -JMeterHome '.') -eq 58085) 'Default mapping changed'
    $rejected = $false
    try { & $binding -JMeterHome '.' -MarketingPort 0 | Out-Null } catch { $rejected = $true }
    Assert $rejected 'Invalid host port accepted'
    Write-Host 'PASS early placement, Compose/health/metrics/evidence mapping, defaults and range validation'

    ${function:Open-PerfPortProbe} = $nativeProbe
    $rejected = $false
    try { Open-PerfPortProbe -1 | Out-Null } catch { $rejected = $true }
    Assert $rejected 'Native listener must reject an invalid port'
    Write-Host 'PASS native listener argument validation; successful live binds require the user terminal'
} finally {
    # Only files created in this unique temporary directory are removed.
    foreach ($file in @('host-port-preflight.json','failure-error.log')) {
        $target = Join-Path $temporary $file
        if (Test-Path -LiteralPath $target) { Remove-Item -LiteralPath $target }
    }
    Remove-Item -LiteralPath $temporary
}
