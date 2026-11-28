# Runs after search and stage 5 checks, in the isolated Compose project.
function Cache-Redis {
    $reply = & docker @compose exec -T redis-cache redis-cli --raw @args
    if ($LASTEXITCODE -ne 0 -or ($reply -match '^(ERR|WRONGTYPE)')) { throw "Redis cache check failed: $reply" }
    $reply
}

function Calendar-Uri([string]$HostUrl, [long]$Type, [int]$Day) {
    $from = $today.AddDays($Day).ToString('yyyy-MM-dd')
    $to = $today.AddDays($Day+1).ToString('yyyy-MM-dd')
    "$HostUrl/room-types/${Type}/calendar?startDate=$from&endDate=$to"
}

function Cache-Stat([string]$HostUrl) {
    Request "$HostUrl/operator/hotels/cache/metrics" -Token $operator
}

function Calendar-Batch([string[]]$Urls) {
    Add-Type -AssemblyName System.Net.Http
    [Net.ServicePointManager]::DefaultConnectionLimit = 128
    $handler = [Net.Http.HttpClientHandler]::new()
    $handler.UseProxy = $false
    $http = [Net.Http.HttpClient]::new($handler)
    $http.Timeout = [TimeSpan]::FromSeconds(20)
    $http.DefaultRequestHeaders.Add('Authorization', "Bearer $a")
    try {
        $pending = @($Urls | ForEach-Object { $http.GetAsync($_) })
        foreach ($job in $pending) {
            $reply = $job.GetAwaiter().GetResult()
            try { [int]$reply.StatusCode } finally { $reply.Dispose() }
        }
    } finally {
        $http.Dispose()
    }
}

$peerName = "$project-hotel-peer"
$peerPort = 48182
$peer = "http://127.0.0.1:$peerPort"
$env:STAYORA_HOTEL_CACHE_ENABLED = 'true'
Invoke-Checked docker ($compose + @('up','-d','--force-recreate','--no-deps','hotel-service'))
Invoke-Checked docker ($compose + @('run','--detach','--no-deps','--name',$peerName,
    '--publish',"127.0.0.1:${peerPort}:18082",'hotel-service'))
try {
    foreach ($hotelNode in @($hotel,$peer)) {
        Wait-Phase4 {
            try { (Request "$hotelNode/actuator/health").status -eq 'UP' } catch { $false }
        } 60 'hotel cache instance ready'
    }
    # Health alone does not fence startup subscriptions or earlier asynchronous invalidations.
    Wait-Phase4 {
        $subscribers = @(Cache-Redis PUBSUB NUMSUB 'stayora:hotel:invalidation')
        $subscribers.Count -eq 2 -and [int]$subscribers[1] -ge 2
    } 30 'both hotel instances subscribe to cache invalidation'
    $calendarFenceSql = @"
SELECT COUNT(*) FROM (
 SELECT event_id FROM reserve_db.outbox_event WHERE event_type IN ('ROOM_OCCUPANCY_CHANGED','ROOM_RELEASED')
 UNION ALL
 SELECT event_id FROM hotel_db.outbox_event WHERE event_type IN ('HOTEL_SEARCH_CHANGED','HOTEL_CATALOG_CHANGED')
) e LEFT JOIN hotel_db.event_consumption c
 ON c.event_id=e.event_id AND c.consumer_name='stayora-hotel-calendar'
WHERE c.event_id IS NULL;
"@
    Wait-Phase4 {
        [long]((Phase4Sql $calendarFenceSql) -join '') -eq 0
    } 60 'earlier calendar invalidations are consumed before cache reuse checks'
    $detail = Request "$hotel/hotels/1" -Token $a
    Require ($detail.id -eq 1 -and @($detail.roomTypes).Count -eq 2) 'hotel detail includes published room types'
    $detailPeer = Request "$peer/hotels/1" -Token $a
    Require ($detailPeer.asOf -eq $detail.asOf -and -not $detailPeer.stale) 'hotel detail shares its original asOf through L2'

    $uri = Calendar-Uri $hotel 101 74
    $peerUri = Calendar-Uri $peer 101 74
    $metricsBefore = Cache-Stat $hotel
    $peerBefore = Cache-Stat $peer
    $sequence = [Diagnostics.Stopwatch]::StartNew()
    $origin = Request $uri -Token $a
    $local = Request $uri -Token $a
    $shared = Request $peerUri -Token $a
    $sequence.Stop()
    $metricsAfter = Cache-Stat $hotel
    $peerAfter = Cache-Stat $peer
    @{elapsedMs=$sequence.ElapsedMilliseconds;before=$metricsBefore;after=$metricsAfter;
      peerBefore=$peerBefore;peerAfter=$peerAfter;origin=$origin;local=$local;shared=$shared;
      pendingInvalidations=((Phase4Sql $calendarFenceSql) -join '')} |
        ConvertTo-Json -Depth 10 | Set-Content (Join-Path $evidence 'cache-reuse-check.json') -Encoding UTF8
    Require ($sequence.ElapsedMilliseconds -lt 5000) 'cache reuse request sequence completes within the L1 TTL'
    Require ($metricsAfter.source -eq ($metricsBefore.source + 1)) 'calendar loads the source exactly once'
    Require ($metricsAfter.l1 -gt $metricsBefore.l1) 'calendar repeated request hits L1'
    Require ($peerAfter.l2 -gt $peerBefore.l2) 'calendar peer request hits L2'
    Require ($origin.asOf -eq $local.asOf -and $origin.asOf -eq $shared.asOf) 'calendar source, L1 and L2 preserve one original timestamp'

    $coldUrls = @((Calendar-Uri $hotel 101 76), (Calendar-Uri $peer 101 76)) * 50
    $sourceBefore = (Cache-Stat $hotel).source + (Cache-Stat $peer).source
    $heatBefore = (Request "$hotel/operator/room-types/101/heat" -Token $operator).calendarHits +
        (Request "$peer/operator/room-types/101/heat" -Token $operator).calendarHits
    $codes = @(Calendar-Batch $coldUrls)
    Require ($codes.Count -eq 100 -and @($codes | Where-Object { $_ -ne 200 }).Count -eq 0) '100 cold-key requests succeed across both hotel instances'
    $sourceAfter = (Cache-Stat $hotel).source + (Cache-Stat $peer).source
    $heatAfter = (Request "$hotel/operator/room-types/101/heat" -Token $operator).calendarHits +
        (Request "$peer/operator/room-types/101/heat" -Token $operator).calendarHits
    Require ($sourceAfter - $sourceBefore -le 2 -and $sourceAfter -gt $sourceBefore) '100 cold-key requests cause at most two source loads'
    Require ($heatAfter - $heatBefore -eq 100) 'LongAdder records every successful calendar request'

    $sourceBefore = (Cache-Stat $hotel).source + (Cache-Stat $peer).source
    Request (Calendar-Uri $hotel 99999 78) -Token $a -Expected 404
    Request (Calendar-Uri $peer 99999 78) -Token $a -Expected 404
    $sourceAfter = (Cache-Stat $hotel).source + (Cache-Stat $peer).source
    Require ($sourceAfter - $sourceBefore -eq 1) 'negative cache prevents a second missing-room load'

    $bookedUri = Calendar-Uri $hotel 101 79
    $bookedPeerUri = Calendar-Uri $peer 101 79
    $oldCalendar = Request $bookedUri -Token $a
    $null = Request $bookedPeerUri -Token $a
    $booking = (New-ReliabilityOrder 'p6-cache-invalidation' 79).orderNo
    $null = Phase4Sql "UPDATE reserve_db.orders SET expires_ms=(UNIX_TIMESTAMP()+180)*1000 WHERE order_no='$booking'"
    $remaining = $oldCalendar.days[0].availableCount - 1
    Wait-Phase4 {
        (Request $bookedUri -Token $a).days[0].availableCount -eq $remaining -and
        (Request $bookedPeerUri -Token $a).days[0].availableCount -eq $remaining
    } 5 'booked room invalidates calendars on both hotel instances'
    Invoke-Checked docker ($compose + @('stop','task-service'))
    try {
        $cancelled = Request "$reserve/orders/$booking/cancel" -Token $a -Method POST
        Require ($cancelled.status -eq 'CANCELLED') 'cancellation commits with the cleanup scheduler stopped'
        Wait-Phase4 {
            (Request $bookedUri -Token $a).days[0].availableCount -eq $oldCalendar.days[0].availableCount -and
            (Request $bookedPeerUri -Token $a).days[0].availableCount -eq $oldCalendar.days[0].availableCount
        } 5 'cancellation restores availability on both instances before deferred hold cleanup'
        $pendingCleanup = Phase4Sql "SELECT COUNT(*) FROM reserve_db.order_effect e JOIN reserve_db.orders o ON o.id=e.order_id WHERE o.order_no='$booking' AND e.effect_type='RELEASE_ROOM' AND e.done=FALSE"
        Require ($pendingCleanup -eq '1') 'room hold cleanup stays queued while fresh availability is already visible'
    } finally {
        Invoke-Checked docker ($compose + @('start','task-service'))
    }

    $prior = Request $bookedUri -Token $a
    $beforeEpoch = Cache-Redis GET 'stayora:hotel:epoch'
    Invoke-Checked docker ($compose + @('stop','reserve-service'))
    try {
        $null = Cache-Redis FLUSHDB
        Start-Sleep -Seconds 6
        $fallback = Request $bookedUri -Token $a
        Require ($fallback.stale -and $fallback.asOf -eq $prior.asOf) 'upstream outage serves last good snapshot with preserved asOf'
        Require ((Cache-Redis GET 'stayora:hotel:epoch') -ne $beforeEpoch) 'cache loss rotates the Redis epoch'
        Request (Calendar-Uri $hotel 101 85) -Token $a -Expected 503
    } finally {
        Invoke-Checked docker ($compose + @('start','reserve-service'))
    }

    Invoke-Checked docker ($compose + @('cp','hotel-service/src/main/resources/redis/hotel-cache.lua','redis-cache:/tmp/hotel-cache-test.lua'))
    function Cache-Eval {
        $reply = & docker @compose exec -T redis-cache redis-cli --raw --eval /tmp/hotel-cache-test.lua ',' @args
        if ($LASTEXITCODE -ne 0 -or ($reply -match '^(ERR|WRONGTYPE)')) { throw "Cache Lua check failed: $reply" }
        $reply
    }
    $probeScope = 'phase6-fence'
    $state = @(Cache-Eval read $probeScope 'same-key' 'initial-uuid')
    $version = $state[0]
    Require ((Cache-Eval lock $probeScope 'same-key' $version 'old-owner') -eq '1') 'old-generation loader obtains a lock'
    Require ((Cache-Eval invalidate 'phase6-probe-event' 'new-generation' $probeScope) -eq '1' -and
        (Cache-Eval invalidate 'phase6-probe-event' 'ignored-generation' $probeScope) -eq '0') 'an invalidation event advances generation once'
    Require ((Cache-Eval fill $probeScope 'same-key' $version 'old-owner' 'null' 5000) -eq '0') 'Lua prevents a delayed old loader from refilling Redis'
} finally {
    & docker rm -f $peerName | Out-Null
}
