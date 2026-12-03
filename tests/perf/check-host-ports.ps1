[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$path = Join-Path $root 'scripts/verify-phase8-perf.ps1'
$tokens = $null; $errors = $null
$ast = [Management.Automation.Language.Parser]::ParseFile($path, [ref]$tokens, [ref]$errors)
if ($errors.Count) { throw ($errors | Out-String) }
foreach ($name in @('Open-PerfPortProbe','Assert-PerfHostPorts','Get-PerfAccessToken')) {
    $node = $ast.Find({ param($n) $n -is [Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq $name }, $true)
    if (!$node) { throw "Missing $name" }
    . ([scriptblock]::Create($node.Extent.Text))
}
$nativeProbe = ${function:Open-PerfPortProbe}
$temporary = Join-Path ([IO.Path]::GetTempPath()) ('stayora-port-check-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $temporary | Out-Null
function Assert($Condition, [string]$Message) { if (!$Condition) { throw $Message } }
function Reset-Probes {
    $script:opened = @(); $script:stopped = @(); $script:blocked = @(); $script:socketErrors = @{}
}
function Open-PerfPortProbe([int]$Port) {
    if ($script:socketErrors.ContainsKey($Port)) { throw (New-Object Net.Sockets.SocketException $script:socketErrors[$Port]) }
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

    Reset-Probes; $script:socketErrors[58081] = 10013; $caught = ''
    try { Assert-PerfHostPorts @{'user-service'=58081;'marketing-service'=48085;'reserve-service'=58083} $temporary }
    catch { $caught = $_.Exception.Message }
    Assert ($caught -match 'user-service=58081' -and $caught -match '-UserPort') 'User bind failure must identify the user override'
    Assert ($caught -notmatch '-MarketingPort') 'User bind failure must not suggest changing marketing'
    Assert (($script:opened -join ',') -eq ($script:stopped -join ',')) 'User failure path leaked successful probes'
    $rows = Get-Content (Join-Path $temporary 'host-port-preflight.json') -Raw | ConvertFrom-Json
    $userFailure = @($rows | Where-Object { $_.service -eq 'user-service' })
    Assert ($userFailure.Count -eq 1 -and !$userFailure[0].available -and $userFailure[0].nativeErrorCode -eq 10013 -and $userFailure[0].socketErrorCode -eq 'AccessDenied') 'Native socket error must be preserved through PowerShell exception wrappers'
    Write-Host 'PASS user bind denial suggests UserPort, preserves socket error and releases other probes'

    Reset-Probes; $caught = ''
    try { Assert-PerfHostPorts @{'marketing-service'=58083;'reserve-service'=58083} $temporary }
    catch { $caught = $_.Exception.Message }
    Assert ($caught -match 'more than one service' -and !$script:opened.Count) 'Duplicate mapping must fail before binding'
    Write-Host 'PASS duplicate mapping rejected before binding'

    $entry = $ast.EndBlock.Statements | Where-Object { $_ -is [Management.Automation.Language.TryStatementAst] } | Select-Object -Last 1
    $body = $entry.Body.Extent.Text
    Assert ($body.IndexOf('Assert-PerfHostPorts $hostPorts $report') -lt $body.IndexOf('Assert-DockerEngine $report')) 'Port check must precede Docker and build'
    Assert ($body.Contains('STAYORA_MARKETING_PORT=[string]$MarketingPort')) 'Compose environment must use selected port'
    Assert ($body.Contains("'user-service'=`$UserPort") -and $body.Contains('STAYORA_USER_PORT=[string]$UserPort')) 'User preflight and Compose mapping must use UserPort'
    Assert ($body.Contains('$port = $appPorts[$app]') -and !$body.Contains('foreach ($port in 58081..58086)')) 'Health and metrics must use selected port'
    Assert ($body.Contains('appHostPorts=$appPorts')) 'Selected ports must be archived'
    $binding = [scriptblock]::Create($ast.ParamBlock.Extent.Text + '; $MarketingPort')
    Assert ((& $binding -JMeterHome '.' -MarketingPort 48085) -eq 48085) 'Alternate mapping not accepted'
    Assert ((& $binding -JMeterHome '.') -eq 58085) 'Default mapping changed'
    $userBinding = [scriptblock]::Create($ast.ParamBlock.Extent.Text + '; $UserPort')
    Assert ((& $userBinding -JMeterHome '.' -UserPort 48081) -eq 48081) 'User override not accepted'
    Assert ((& $userBinding -JMeterHome '.') -eq 58081) 'Default user mapping changed'
    $rejected = $false
    try { & $userBinding -JMeterHome '.' -UserPort 0 | Out-Null } catch { $rejected = $true }
    Assert $rejected 'Invalid user port accepted'
    $rejected = $false
    try { & $binding -JMeterHome '.' -MarketingPort 0 | Out-Null } catch { $rejected = $true }
    Assert $rejected 'Invalid host port accepted'
    Write-Host 'PASS early placement, Compose/health/metrics/evidence mapping, defaults and range validation'

    $appPorts = @{'user-service'=48081}
    $script:logins = @()
    function Api([string]$Url, [string]$Token, $Body) {
        $script:logins += @{url=$Url;username=$Body.username;password=$Body.password}
        [pscustomobject]@{accessToken=('fixture-token-' + $Body.username)}
    }
    $operator = Get-PerfAccessToken 'demo-operator' 'fixture-password'
    $tokens = @(foreach ($user in 0..119) { Get-PerfAccessToken "perf-$user" 'fixture-password' })
    Assert ($operator -eq 'fixture-token-demo-operator' -and $tokens.Count -eq 120) 'Operator or workload token acquisition changed'
    Assert ($script:logins.Count -eq 121 -and !@($script:logins | Where-Object { $_.url -ne 'http://127.0.0.1:48081/auth/login' -or $_.password -ne 'fixture-password' }).Count) 'A login ignored the selected user port or request body'
    Assert ($body.Contains("Get-PerfAccessToken 'demo-operator'" ) -and $body.Contains('Get-PerfAccessToken "perf-$u"')) 'Main flow must use the verified login helper for every account'
    Assert (!$body.Contains('http://127.0.0.1:58081')) 'Main flow still contains a fixed user URL'
    $appPorts['user-service'] = 58081
    $null = Get-PerfAccessToken 'demo-operator' 'fixture-password'
    Assert ($script:logins[-1].url -eq 'http://127.0.0.1:58081/auth/login') 'Default login destination changed'
    Write-Host 'PASS operator and all 120 workload logins use selected UserPort; default endpoint preserved (mock HTTP)'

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
