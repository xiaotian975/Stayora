[CmdletBinding()]
param(
    [string]$EnvFile = '.env.test.example'
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
Push-Location -LiteralPath $projectRoot
$previousJwt = $env:STAYORA_JWT_SECRET
$previousCatalog = $env:STAYORA_CATALOG_SECRET

try {
    $env:STAYORA_JWT_SECRET = [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
    $env:STAYORA_CATALOG_SECRET = [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
    if (Test-Path -LiteralPath '.tools\temurin8\jdk-8.0.512.9-hotspot\bin\javac.exe') {
        . .\use-stayora-tools.ps1
    }
    $envFilePath = (Resolve-Path -LiteralPath $EnvFile).Path
    $evidenceRoot = Join-Path $projectRoot ('evidence\phase0\' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff'))
    New-Item -ItemType Directory -Path $evidenceRoot -Force | Out-Null
    $compose = @('compose', '--env-file', $envFilePath, '-p', 'stayora-phase0-test', '--profile', 'apps')
    $middleware = @('mysql', 'redis-state', 'redis-cache', 'rocketmq-namesrv', 'rocketmq-broker', 'elasticsearch')
    $services = [ordered]@{
        'user-service'      = 18081
        'hotel-service'     = 18082
        'reserve-service'   = 18083
        'pay-service'       = 18084
        'marketing-service' = 18085
        'task-service'      = 18086
    }

    function Invoke-Recorded {
        param([string]$Log, [string]$Command, [string[]]$Arguments)
        $ErrorActionPreference = 'Continue'
        $logPath = Join-Path $evidenceRoot $Log
        & $Command @Arguments 2>&1 | ForEach-Object { $_.ToString() } |
            Tee-Object -FilePath $logPath | Out-Host
        $exitCode = $LASTEXITCODE
        if ($exitCode -ne 0) {
            throw "$Command failed with exit code $exitCode. See $logPath"
        }
    }

    Invoke-Recorded 'java.log' 'java' @('-version')
    Invoke-Recorded 'docker.log' 'docker' @('version')
    Invoke-Recorded 'compose-version.log' 'docker' @('compose', 'version')
    Invoke-Recorded 'compose-config.log' 'docker' ($compose + @('config', '--services'))
    Invoke-Recorded 'maven-version.log' '.\mvnw.cmd' @('-version')
    Invoke-Recorded 'build-and-dependency-tree.log' '.\mvnw.cmd' @('-B', '-ntp', 'clean', 'verify', 'dependency:tree')

    Invoke-Recorded 'middleware-start.log' 'docker' ($compose + @('up', '-d', '--build', '--wait', '--wait-timeout', '240') + $middleware)
    Invoke-Recorded 'services-start.log' 'docker' ($compose + @('up', '-d', '--build') + @($services.Keys))

    $healthEvidence = foreach ($entry in $services.GetEnumerator()) {
        $binding = & docker @compose port $entry.Key $entry.Value
        if ($LASTEXITCODE -ne 0 -or $binding -notmatch '^127\.0\.0\.1:(\d+)$') {
            throw "Cannot determine the localhost port for $($entry.Key)."
        }
        $uri = ('http://127.0.0.1:{0}/actuator/health' -f $Matches[1])
        $requestId = 'phase0-' + [Guid]::NewGuid().ToString('N')
        $deadline = (Get-Date).AddSeconds(120)
        $health = $null
        $lastProbe = 'No response received.'
        do {
            try {
                $response = Invoke-WebRequest -UseBasicParsing -Uri $uri -TimeoutSec 3 -Headers @{
                    'Accept' = 'application/json'
                    'X-Request-ID' = $requestId
                }
                $content = $response.Content
                if ($content -is [byte[]]) {
                    $content = [System.Text.Encoding]::UTF8.GetString($content)
                }
                $body = ConvertFrom-Json -InputObject $content
                $returnedId = @($response.Headers['X-Request-ID']) -join ', '
                $lastProbe = "HTTP $($response.StatusCode), status=$($body.status), X-Request-ID=$returnedId"
                if ($body.status -eq 'UP' -and $returnedId -ceq $requestId) {
                    $health = $body.status
                }
            } catch {
                $lastProbe = $_.Exception.Message
            }
            Write-Verbose "Health probe for $($entry.Key): $lastProbe"
            if (-not $health) { Start-Sleep -Seconds 2 }
        } until ($health -or (Get-Date) -ge $deadline)

        if (-not $health) {
            throw "$($entry.Key) did not report UP with request ID $requestId at $uri. Last probe: $lastProbe"
        }
        $deadline = (Get-Date).AddSeconds(10)
        do {
            $serviceLogs = & docker @compose logs --no-color --no-log-prefix --tail 200 $entry.Key
            if ($LASTEXITCODE -ne 0) { throw "Could not read logs for $($entry.Key)." }
            $requests = $serviceLogs | Select-String -SimpleMatch $requestId |
                ForEach-Object { $_.Line | ConvertFrom-Json }
            $requestLog = $requests | Where-Object { $_.requestId -eq $requestId -and $_.service -eq $entry.Key }
            if (-not $requestLog) { Start-Sleep -Milliseconds 250 }
        } until ($requestLog -or (Get-Date) -ge $deadline)
        if (-not $requestLog) {
            throw "Structured request log missing for $($entry.Key) and $requestId."
        }
        "$($entry.Key) $health $requestId $uri"
    }
    $healthEvidence | Tee-Object -FilePath (Join-Path $evidenceRoot 'service-health.log') | Out-Host

    $topicArgs = $compose + @('exec', '-T', 'rocketmq-broker', 'sh', '/stayora/create-smoke-topic.sh')
    Invoke-Recorded 'rocketmq-topic.log' 'docker' $topicArgs

    $smoke = $compose + @('run', '--rm', '--no-deps', '-T', '-e', 'SPRING_PROFILES_ACTIVE=test,smoke',
        'reserve-service', '--spring.main.web-application-type=none')
    Invoke-Recorded 'middleware-smoke.log' 'docker' $smoke
    Invoke-Recorded 'middleware-smoke-repeat.log' 'docker' $smoke

    # Shut down services first so DB connections are reopened after middleware restart.
    Invoke-Recorded 'services-stop.log' 'docker' ($compose + @('stop') + @($services.Keys))
    Invoke-Recorded 'middleware-restart.log' 'docker' ($compose + @('restart') + $middleware)
    Invoke-Recorded 'middleware-ready-after-restart.log' 'docker' ($compose + @('up', '-d', '--wait', '--wait-timeout', '240') + $middleware)
    # Wait for the existing topic route to become visible through NameServer on the restarted broker.
    Invoke-Recorded 'persistence.log' 'docker' ($smoke + @('--check-persistence'))

    Invoke-Recorded 'services-resume.log' 'docker' ($compose + @('up', '-d') + @($services.Keys))
    Invoke-Recorded 'containers.log' 'docker' ($compose + @('ps'))
    $containerIds = @(& docker @compose ps -q)
    if ($LASTEXITCODE -ne 0 -or $containerIds.Count -ne 12) { throw 'Expected six running apps and six middleware containers.' }
    Invoke-Recorded 'resources.log' 'docker' (@('stats', '--no-stream') + $containerIds)
    Write-Host "Phase 0 checks passed. Evidence: $evidenceRoot"
} catch {
    $failure = $_
    $ErrorActionPreference = 'Continue'
    if ($evidenceRoot -and $compose) {
        $failure | Out-String | Out-File (Join-Path $evidenceRoot 'failure-error.log')
        & docker @compose ps -a | Out-File (Join-Path $evidenceRoot 'failure-containers.log')
        & docker @compose logs --no-color --tail 200 2>&1 |
            Out-File (Join-Path $evidenceRoot 'failure-services.log')
    }
    throw $failure
} finally {
    $env:STAYORA_JWT_SECRET = $previousJwt
    $env:STAYORA_CATALOG_SECRET = $previousCatalog
    Pop-Location
}
