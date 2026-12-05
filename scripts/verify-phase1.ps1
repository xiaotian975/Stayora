[CmdletBinding()]
param([switch]$Phase2, [switch]$Phase3, [switch]$Phase4, [switch]$Phase5Coupons, [switch]$Phase5, [switch]$Phase6Search, [switch]$Phase6, [switch]$Phase7, [switch]$Delivery)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'file-hash.ps1')
Push-Location (Split-Path -Parent $PSScriptRoot)
$settings = @{
    STAYORA_PROFILE = 'test,demo'
    STAYORA_JWT_SECRET = [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
    STAYORA_CATALOG_SECRET = [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
    STAYORA_DEMO_PASSWORD = [Guid]::NewGuid().ToString('N')
    STAYORA_MYSQL_PORT = '33306'
    STAYORA_USER_PORT = '38081'
    STAYORA_HOTEL_PORT = '38082'
    STAYORA_RESERVE_PORT = '38083'
}
$previous = @{}
$deliveryPassed = $false
$deliveryComposeStarted = $false
if ($Delivery) { $Phase7 = $true }
if ($Phase7) {
    $Phase6 = $true
    foreach ($setting in @('STAYORA_ARCHIVE_ENABLED','STAYORA_TRAFFIC_ENABLED','STAYORA_BOOKING_QPS',
        'STAYORA_BOOKING_HOT_QPS','STAYORA_CALENDAR_QPS','STAYORA_CALENDAR_HOT_QPS')) {
        $settings[$setting] = switch ($setting) {
            'STAYORA_BOOKING_QPS' { '200' }
            'STAYORA_BOOKING_HOT_QPS' { '30' }
            'STAYORA_CALENDAR_QPS' { '500' }
            'STAYORA_CALENDAR_HOT_QPS' { '100' }
            default { 'false' }
        }
    }
}
if ($Phase6) {
    $Phase6Search = $true
    $settings.STAYORA_HOTEL_CACHE_ENABLED = 'false'
    $settings.STAYORA_REDIS_CACHE_PORT = '46380'
}
if ($Phase6Search) {
    $Phase5 = $true
    $settings.STAYORA_ES_SEARCH_ENABLED = 'true'
    $settings.STAYORA_ES_PORT = '49200'
}
if ($Phase5) {
    $Phase5Coupons = $true
    $settings.STAYORA_DRAW_CHANCE_PERCENT = '100'
    $settings.STAYORA_DRAW_SEED = '42'
}
if ($Phase5Coupons) {
    $Phase4 = $true
    $settings.STAYORA_MARKETING_PORT = '48085'
}
if ($Phase4) {
    $Phase3 = $true
    $settings.STAYORA_MQ_ENABLED = 'true'
    $settings.STAYORA_PAYMENT_WINDOW_MS = '10000'
    $settings.STAYORA_CLOSE_DELAY_LEVEL = '3'
    $settings.STAYORA_DELAY_CONSUMER_ENABLED = 'true'
    $settings.STAYORA_TASK_PORT = '48086'
}
if ($Phase3) {
    $Phase2 = $true
    $settings.STAYORA_PAY_PORT = '48084'
    $settings.STAYORA_PAYMENT_SECRET = [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
    $settings.STAYORA_PROVIDER_SECRET = [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
}
if ($Phase2) {
    $settings.STAYORA_MYSQL_PORT = '43306'
    $settings.STAYORA_USER_PORT = '48081'
    $settings.STAYORA_HOTEL_PORT = '48082'
    $settings.STAYORA_RESERVE_PORT = '48083'
    $settings.STAYORA_REDIS_STATE_PORT = '46379'
}
if ($Delivery) {
    # Same six applications/middleware, with enough time to run an interactive flow.
    $settings.STAYORA_PAYMENT_WINDOW_MS = '1800000'
    $settings.STAYORA_CLOSE_DELAY_LEVEL = '16'
    $settings.STAYORA_USER_PORT = '48081'
    $settings.STAYORA_HOTEL_PORT = '58082'
    $settings.STAYORA_RESERVE_PORT = '58083'
    $settings.STAYORA_PAY_PORT = '58084'
    $settings.STAYORA_TASK_PORT = '58086'
}

function Invoke-Checked {
    param([string]$Command, [string[]]$Arguments, [string]$LogPath)
    if ($LogPath) {
        $ErrorActionPreference = 'Continue'
        & $Command @Arguments 2>&1 | ForEach-Object { $_.ToString() } |
            Tee-Object -FilePath $LogPath | Out-Host
    } else {
        & $Command @Arguments
    }
    $exitCode = $LASTEXITCODE
    if ($exitCode -ne 0) {
        $detail = if ($LogPath) { " See $LogPath" } else { '' }
        throw "$Command $($Arguments -join ' ') failed with exit code $exitCode.$detail"
    }
}

function Request {
    param([string]$Uri, [string]$Method = 'GET', [string]$Token, $Body, [int]$Expected = 200)
    $params = @{ Uri = $Uri; Method = $Method; UseBasicParsing = $true; TimeoutSec = 10 }
    $params.Headers = @{ Accept = 'application/json' }
    if ($Token) { $params.Headers.Authorization = "Bearer $Token" }
    if ($null -ne $Body) {
        $params.ContentType = 'application/json; charset=utf-8'
        $params.Body = [Text.Encoding]::UTF8.GetBytes((ConvertTo-Json -InputObject $Body -Compress))
    }
    try {
        $response = Invoke-WebRequest @params
    } catch {
        $errorResponse = $_.Exception.Response
        if ($errorResponse -and [int]$errorResponse.StatusCode -eq $Expected) { return }
        throw
    }
    if ([int]$response.StatusCode -ne $Expected) {
        throw "Expected HTTP $Expected for $Method $Uri, got $($response.StatusCode)"
    }
    $content = $response.Content
    if ($content -is [byte[]]) { $content = [Text.Encoding]::UTF8.GetString($content) }
    if ($content) {
        $decoded = ConvertFrom-Json -InputObject $content
        Write-Output $decoded
    }
}

function Require($Condition, [string]$Label) {
    if (!$Condition) { throw "FAIL $Label" }
    "PASS $Label" | Tee-Object -FilePath $resultLogPath -Append | Out-Host
}

function Base64Url([byte[]]$Bytes) {
    [Convert]::ToBase64String($Bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_')
}

function Sign-ProbeToken($Claims) {
    $header = Base64Url ([Text.Encoding]::UTF8.GetBytes('{"alg":"HS256"}'))
    $payload = Base64Url ([Text.Encoding]::UTF8.GetBytes((ConvertTo-Json -InputObject $Claims -Compress)))
    $mac = [Security.Cryptography.HMACSHA256]::new([Text.Encoding]::UTF8.GetBytes($env:STAYORA_JWT_SECRET))
    try {
        $data = "$header.$payload"
        $signature = Base64Url ($mac.ComputeHash([Text.Encoding]::ASCII.GetBytes($data)))
        "$data.$signature"
    } finally { $mac.Dispose() }
}

try {
    # Catch stale fixture assumptions before an expensive build or Docker startup.
    & (Join-Path $PSScriptRoot '../tests/perf/check-demo-catalog.ps1')
    foreach ($name in $settings.Keys) {
        $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
        [Environment]::SetEnvironmentVariable($name, $settings[$name], 'Process')
    }
    if (Test-Path '.tools\temurin8\jdk-8.0.512.9-hotspot\bin\javac.exe') { . .\use-stayora-tools.ps1 }

    $stamp = Get-Date -Format 'yyyyMMdd-HHmmss-fff'
    $phase = if ($Phase7) { 'phase7' } elseif ($Phase6Search) { 'phase6' } elseif ($Phase5Coupons) { 'phase5' } elseif ($Phase4) { 'phase4' } elseif ($Phase3) { 'phase3' } elseif ($Phase2) { 'phase2' } else { 'phase1' }
    $project = if ($Delivery) { "stayora-delivery-$stamp" } elseif ($Phase2) { "stayora-$phase-$stamp" } else { 'stayora-phase1-test' }
    $evidence = if ($Delivery) { Join-Path (Get-Location) "evidence\phase8\delivery-$stamp" } else { Join-Path (Get-Location) "evidence\$phase\$stamp" }
    New-Item -ItemType Directory -Path $evidence -Force | Out-Null
    $resultLogPath = Join-Path $evidence 'results.log'
    $compose = @('compose', '--env-file', '.env.test.example', '-p', $project, '--profile', 'apps')
    if ($Delivery) {
        # Fail before a build/start if the Docker pipe or any chosen bind is blocked.
        Invoke-Checked docker @('info','--format','{{.ServerVersion}}') -LogPath (Join-Path $evidence 'docker-engine.log')
        foreach ($setting in @('STAYORA_MYSQL_PORT','STAYORA_REDIS_STATE_PORT','STAYORA_REDIS_CACHE_PORT',
            'STAYORA_ES_PORT','STAYORA_USER_PORT','STAYORA_HOTEL_PORT','STAYORA_RESERVE_PORT',
            'STAYORA_PAY_PORT','STAYORA_MARKETING_PORT','STAYORA_TASK_PORT')) {
            $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, [int]$settings[$setting])
            try { $listener.Start() } catch { throw "Delivery port preflight failed: $setting=$($settings[$setting]): $($_.Exception.Message)" }
            finally { $listener.Stop() }
        }
    }
    Invoke-Checked .\mvnw.cmd @('-B', '-ntp', 'clean', 'verify') | Tee-Object -FilePath (Join-Path $evidence 'build.log') | Out-Host
    $dependencies = if ($Phase2) { @('mysql', 'redis-state') } else { @('mysql') }
    if ($Phase4) { $dependencies += 'rocketmq-broker' }
    if ($Phase6Search) { $dependencies += 'elasticsearch' }
    if ($Phase6) { $dependencies += 'redis-cache' }
    if ($Delivery) { $deliveryComposeStarted = $true }
    Invoke-Checked docker ($compose + @('up', '-d', '--wait', '--wait-timeout', '240') + @($dependencies))
    if ($Phase4) {
        Invoke-Checked docker ($compose + @('exec', '-T', 'rocketmq-broker', 'sh', '/stayora/create-event-topics.sh')) `
            -LogPath (Join-Path $evidence 'rocketmq-topics.log')
    }
    $apps = @('user-service', 'hotel-service', 'reserve-service')
    if ($Phase3) { $apps += 'pay-service' }
    if ($Phase4) { $apps += 'task-service' }
    if ($Phase5Coupons) { $apps += 'marketing-service' }
    Invoke-Checked docker ($compose + @('up', '-d', '--build') + $apps)
    $user = "http://127.0.0.1:$env:STAYORA_USER_PORT"
    $hotel = "http://127.0.0.1:$env:STAYORA_HOTEL_PORT"
    $reserve = "http://127.0.0.1:$env:STAYORA_RESERVE_PORT"

    $healthUrls = @($user, $hotel, $reserve)
    if ($Phase3) {
        $pay = "http://127.0.0.1:$env:STAYORA_PAY_PORT"
        $healthUrls += $pay
    }
    if ($Phase4) { $healthUrls += "http://127.0.0.1:$env:STAYORA_TASK_PORT" }
    if ($Phase5Coupons) {
        $marketing = "http://127.0.0.1:$env:STAYORA_MARKETING_PORT"
        $healthUrls += $marketing
    }
    foreach ($url in $healthUrls) {
        $ready = $false
        $deadline = (Get-Date).AddSeconds(120)
        do {
            try { $ready = (Request "$url/actuator/health").status -eq 'UP' }
            catch { Write-Verbose $_.Exception.Message }
            if (!$ready) { Start-Sleep -Seconds 2 }
        } until ($ready -or (Get-Date) -ge $deadline)
        Require $ready "health $url"
    }

    $tokens = @{}
    foreach ($account in 'demo-user-a', 'demo-user-b', 'demo-operator') {
        $login = @{ username = $account; password = $env:STAYORA_DEMO_PASSWORD }
        $deadline = (Get-Date).AddSeconds(20)
        do {
            try { $tokens[$account] = (Request "$user/auth/login" -Method POST -Body $login).accessToken }
            catch {
                if ((Get-Date) -ge $deadline) { throw }
                Start-Sleep -Seconds 1
            }
        } until ($tokens[$account])
    }
    $a = $tokens['demo-user-a']
    $b = $tokens['demo-user-b']
    $operator = $tokens['demo-operator']
    Require ((Request "$user/auth/me" -Token $a).userId -eq '1') 'user A JWT subject'
    Require ((Request "$user/auth/me" -Token $b).userId -eq '2') 'user B JWT subject'
    Require ((Request "$user/auth/me" -Token $operator).role -eq 'OPERATOR') 'operator JWT role'
    Request "$user/auth/login" -Method POST -Body @{username='demo-user-a';password='incorrect'} -Expected 401
    Request "$user/auth/me" -Expected 401
    Request "$hotel/operator/catalog/sync" -Method POST -Token $a -Expected 403

    $parts = $a.Split('.')
    $parts[2] = $(if ($parts[2][0] -eq 'A') { 'B' } else { 'A' }) + $parts[2].Substring(1)
    Request "$user/auth/me" -Token ($parts -join '.') -Expected 401
    $now = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
    $claims = @{ sub='1'; role='USER'; iss='https://auth.stayora.local'; aud=@('stayora-api'); iat=($now-120); exp=($now-60) }
    Request "$user/auth/me" -Token (Sign-ProbeToken $claims) -Expected 401
    $claims.exp = $now + 600
    Require ((Request "$user/auth/me" -Token (Sign-ProbeToken $claims)).userId -eq '1') 'valid test signature'
    $claims.aud = @('untrusted-api')
    Request "$user/auth/me" -Token (Sign-ProbeToken $claims) -Expected 401
    $claims.aud = @('stayora-api')
    $claims.iss = 'https://untrusted.example'
    Request "$user/auth/me" -Token (Sign-ProbeToken $claims) -Expected 401
    Require $true 'bad credentials, missing token, 403 role denial, invalid signature, expiry, audience and issuer'

    $today = [TimeZoneInfo]::ConvertTimeBySystemTimeZoneId([DateTimeOffset]::UtcNow, 'China Standard Time').Date
    $base = $today.ToString('yyyy-MM-dd')
    $d1 = $today.AddDays(1).ToString('yyyy-MM-dd')
    $d3 = $today.AddDays(3).ToString('yyyy-MM-dd')
    $d15 = $today.AddDays(15).ToString('yyyy-MM-dd')
    $d90 = $today.AddDays(90).ToString('yyyy-MM-dd')
    $d104 = $today.AddDays(104).ToString('yyyy-MM-dd')
    $d105 = $today.AddDays(105).ToString('yyyy-MM-dd')
    for ($run = 1; $run -le 2; $run++) {
        Require ((Request "$hotel/operator/catalog/sync" -Method POST -Token $operator).status -eq 'APPLIED') "catalog sync $run"
        Request "$hotel/operator/catalog/demo-occupancy?baseDate=$base&seed=42" -Method POST -Token $operator -Expected 204
    }
    # V2 supplies hotels 1/2; V5 adds the nearby-hotel UI fixtures 3/4/5.
    # Assert the fixed seed identities, rather than accepting whatever the API returns.
    $demoHotelIds = @(1,2,3,4,5)
    $demoTypes = @{1=@(101,102);2=@(201,202);3=@(301,302);4=@(401,402);5=@(501,502)}
    $actualHotelIds = @((Request "$hotel/hotels/search" -Token $a) | ForEach-Object { [long]$_.id } | Sort-Object)
    Require (($actualHotelIds -join ',') -eq ($demoHotelIds -join ',')) "5 demo hotels (actual IDs: $($actualHotelIds -join ','))"
    foreach ($demoHotelId in $demoHotelIds) {
        $actualTypeIds = @((Request "$hotel/hotels/$demoHotelId/room-types" -Token $a) |
            ForEach-Object { [long]$_.id } | Sort-Object)
        Require (($actualTypeIds -join ',') -eq ($demoTypes[$demoHotelId] -join ',')) "demo room types for hotel $demoHotelId"
    }

    $calendar = Request "$hotel/room-types/101/calendar?startDate=$d1&endDate=$d15" -Token $a
    Require ($calendar.days.Count -eq 14 -and $calendar.days[0].availableCount -eq 1 -and
        $calendar.days[1].availableCount -eq 1 -and $calendar.days[2].availableCount -eq 2 -and
        $calendar.days[0].priceMinor -eq 39900 -and $calendar.asOf) '14-day priced calendar with split occupancy'
    $stay = Request "$hotel/room-types/101/availability?checkInDate=$d1&checkOutDate=$d3" -Token $a
    Require ($stay.availableCount -eq 0) 'multi-night stay requires one physical room'
    $lastStay = Request "$hotel/room-types/101/availability?checkInDate=$d90&checkOutDate=$d104" -Token $a
    Require ($lastStay.availableCount -eq 2) 'day 90 check-in, 14-night stay'
    Request "$hotel/room-types/101/availability?checkInDate=$d90&checkOutDate=$d105" -Token $a -Expected 400
    Request "$hotel/room-types/101/calendar?startDate=$d3&endDate=$d1" -Token $a -Expected 400
    Request "$hotel/room-types/99999/calendar?startDate=$d1&endDate=$d3" -Token $a -Expected 404
    Request "$reserve/internal/catalog/room-types/101/availability?startDate=$d1&endDate=$d3" -Expected 404
    Require $true 'invalid date, missing type and unpublished catalog API'

    Request "$hotel/operator/hotels/1/room-types/101/rooms/9999" -Method PUT -Token $operator -Body @{number='303';enabled=$true} -Expected 409
    Request "$hotel/operator/hotels/2/room-types/101/rooms/9999" -Method PUT -Token $operator -Body @{number='999';enabled=$true} -Expected 409
    Require $true 'duplicate room number and cross-hotel room assignment'
    $room = "$hotel/operator/hotels/1/room-types/101/rooms/1011"
    try {
        $updated = Request $room -Method PUT -Token $operator -Body @{number='301';enabled=$false}
        Require ($updated.status -eq 'APPLIED') 'room deactivation synchronized'
        $reduced = Request "$hotel/room-types/101/calendar?startDate=$d3&endDate=$d15" -Token $a
        Require ($reduced.days[0].availableCount -eq 1) 'disabled room excluded'
    } finally {
        $restored = Request $room -Method PUT -Token $operator -Body @{number='301';enabled=$true}
        Require ($restored.status -eq 'APPLIED') 'demo room restored'
    }

    $sql = "SELECT (SELECT COUNT(*) FROM user_db.app_user), (SELECT COUNT(*) FROM hotel_db.hotel), (SELECT COUNT(*) FROM hotel_db.room_type), (SELECT COUNT(*) FROM hotel_db.room), (SELECT COUNT(*) FROM reserve_db.room_type_directory), (SELECT COUNT(*) FROM reserve_db.room_directory), (SELECT COUNT(*) FROM reserve_db.room_guard), (SELECT COUNT(*) FROM reserve_db.room_occupancy WHERE seed_key LIKE 'phase1-demo:%');"
    $counts = $sql | & docker @compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql --protocol=socket -uroot -N -B'
    if ($LASTEXITCODE -ne 0) { throw 'MySQL count check failed' }
    $normalized = ($counts -join ' ').Trim() -replace '\s+', ','
    Require ($normalized -eq '3,5,10,15,10,15,15,3') "account, catalog, guard and seed row counts (actual: $normalized)"

    if ($Delivery) {
        . (Join-Path $PSScriptRoot 'check-phase8-delivery.ps1')
        & (Join-Path $PSScriptRoot 'check-phase8-invariants.ps1')
        & (Join-Path $PSScriptRoot 'check-phase8-restart.ps1')
        Assert-DeliveryState
        & (Join-Path $PSScriptRoot 'check-phase8-invariants.ps1')
        $deliveryPassed = $true
        Write-Host "Deployment, Postman and persistence checks passed. Evidence: $evidence"
    } elseif ($Phase4) {
        if ($Phase5Coupons) {
            . (Join-Path $PSScriptRoot 'check-phase4-reliability.ps1')
            & (Join-Path $PSScriptRoot 'check-phase5-coupons.ps1')
            if ($Phase5) {
                & (Join-Path $PSScriptRoot 'check-phase5-draws.ps1')
            }
            if ($Phase6Search) {
                & (Join-Path $PSScriptRoot 'check-phase6-search.ps1')
                if ($Phase6) {
                    & (Join-Path $PSScriptRoot 'check-phase6-cache.ps1')
                    if ($Phase7) {
                        & (Join-Path $PSScriptRoot 'check-phase7.ps1')
                        & (Join-Path $PSScriptRoot 'check-phase8-invariants.ps1')
                        & (Join-Path $PSScriptRoot 'check-phase8-restart.ps1')
                        & (Join-Path $PSScriptRoot 'check-phase8-invariants.ps1')
                        Write-Host "Phase 7 checks passed. Evidence: $evidence"
                    } else {
                        Write-Host "Phase 6 checks passed. Evidence: $evidence"
                    }
                } else {
                    Write-Host "Phase 6 geo search checks passed. Evidence: $evidence"
                }
            } else {
                Write-Host "Phase 5 checks passed. Evidence: $evidence"
            }
        } else {
            & (Join-Path $PSScriptRoot 'check-phase4-reliability.ps1')
            Write-Host "Phase 4 reliability checks passed. Evidence: $evidence"
        }
    } elseif ($Phase2) {
        & (Join-Path $PSScriptRoot 'check-phase2-booking.ps1')
        if ($Phase3) {
            & (Join-Path $PSScriptRoot 'check-phase3-payment.ps1')
            Write-Host "Phase 3 checks passed. Evidence: $evidence"
        } else {
            Write-Host "Phase 2 checks passed. Evidence: $evidence"
        }
    } else {
        Write-Host "Phase 1 checks passed. Evidence: $evidence"
    }
} catch {
    $verificationFailure = $_
    if ($evidence) {
        $verificationFailure | Out-String | Set-Content (Join-Path $evidence 'failure-error.log')
    }
    if ($evidence -and $compose -and (!$Delivery -or $deliveryComposeStarted)) {
        $loggingPreference = $ErrorActionPreference
        try {
            $ErrorActionPreference = 'Continue'
            & docker @compose logs --no-color --tail 120 2>&1 | Out-File (Join-Path $evidence 'failure-services.log')
        } finally { $ErrorActionPreference = $loggingPreference }
    }
    throw $verificationFailure
} finally {
    $cleanupExit = 0
    if ($Phase2 -and $compose -and (!$Delivery -or $deliveryComposeStarted)) {
        $cleanupPreference = $ErrorActionPreference
        try {
            $ErrorActionPreference = 'Continue'
            & docker @compose down --volumes
            $cleanupExit = $LASTEXITCODE
        } finally { $ErrorActionPreference = $cleanupPreference }
    }
    if ($Delivery -and $evidence) {
        [ordered]@{ passed = $deliveryPassed -and $cleanupExit -eq 0; flowsPassed = $deliveryPassed
            cleanupExitCode = $cleanupExit; project = $project; profile = 'test,demo'; containersStarted = $deliveryComposeStarted
            scope = 'clean isolated deployment, official Newman, container recreation and persistence; excludes F01-F19 completion and performance revalidation'
        } | ConvertTo-Json | Set-Content (Join-Path $evidence 'delivery-result.json')
    }
    foreach ($name in $previous.Keys) { [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process') }
    Pop-Location
    if ($Delivery -and $deliveryPassed -and $cleanupExit -ne 0) { throw 'Delivery flow passed but isolated project cleanup failed' }
}
