# Run via verify-phase1.ps1 -Phase6Search.
$geoUrl = "$hotel/hotels/search?lat=26.0614&lon=119.3222"
$rebuild = "$hotel/operator/hotels/search/rebuild"
Request $rebuild -Token $a -Method POST -Expected 403
Require ((Request $rebuild -Token $operator -Method POST).indexed -eq $demoHotelIds.Count) 'search rebuild indexes all five demo hotels'
$small = @(Request "$geoUrl&radiusKm=1" -Token $a)
Require ($small.Count -eq 1 -and $small[0].id -eq 1 -and @($small[0].roomTypes).Count -eq 2) 'geo radius excludes distant hotel and includes room types'
$large = @(Request "$geoUrl&radiusKm=10" -Token $a)
$expectedDistanceOrder = @(1,3,5,4,2)
$distanceOrdered = $true
for ($index = 1; $index -lt $large.Count; $index++) {
    if ($large[$index-1].distanceKm -gt $large[$index].distanceKm) { $distanceOrdered = $false }
}
Require ($large.Count -eq $demoHotelIds.Count -and
    (($large | ForEach-Object { [long]$_.id }) -join ',') -eq ($expectedDistanceOrder -join ',') -and
    $distanceOrdered) 'all five geo results sort by distance'
$filtered = @(Request "$geoUrl&radiusKm=10&q=west%20lake&tag=family" -Token $a)
Require ($filtered.Count -eq 1 -and $filtered[0].id -eq 2) 'search combines analyzed hotel name and exact tag'
Require (@(Request "$geoUrl&tag=no-such-tag" -Token $a).Count -eq 0) 'search returns an empty array for no matches'
Request "$hotel/hotels/search?lat=91&lon=119" -Token $a -Expected 400
Request "$hotel/hotels/search?lat=26" -Token $a -Expected 400

$operatorHotel = "$hotel/operator/hotels/2"
$changed = @{name='Stayora West Lake Updated'; latitude=26.0945; longitude=119.291; tags='lake,family'; enabled=$true}
$null = Request $operatorHotel -Token $operator -Method PUT -Body $changed
Wait-Phase4 {
    @(Request "$geoUrl&q=updated" -Token $a).Count -eq 1
} 10 'committed hotel edit is indexed through RocketMQ'
$changed.enabled = $false
$null = Request $operatorHotel -Token $operator -Method PUT -Body $changed
Require (@(Request "$geoUrl&q=updated" -Token $a).Count -eq 0) 'MySQL publication state filters a stopped hotel'
Wait-Phase4 {
    $source = Invoke-RestMethod -Uri "http://127.0.0.1:$env:STAYORA_ES_PORT/stayora-hotels/_doc/2" -TimeoutSec 5
    $source._source.enabled -eq $false
} 10 'stop event updates the Elasticsearch document'
$changed.enabled = $true
$null = Request $operatorHotel -Token $operator -Method PUT -Body $changed
$null = Request $rebuild -Token $operator -Method POST
$null = Request $rebuild -Token $operator -Method POST
$indexed = Invoke-RestMethod -Uri "http://127.0.0.1:$env:STAYORA_ES_PORT/stayora-hotels/_count" -TimeoutSec 5
Require ($indexed.count -eq $demoHotelIds.Count -and @(Request "$geoUrl&q=updated" -Token $a).Count -eq 1) 'repeated rebuild retains correct document count and source version'
$indexUri = "http://127.0.0.1:$env:STAYORA_ES_PORT/stayora-hotels"
$document = Invoke-RestMethod -Uri "$indexUri/_doc/2" -TimeoutSec 5
$oldVersion = [long]$document._version - 1
$oldSource = @{id=2; name='Obsolete hotel name'; enabled=$false
    location=@{lat=26.0945; lon=119.291}; tags=@('lake','family')}
Request "$indexUri/_doc/2?version=$oldVersion&version_type=external_gte&require_alias=true" -Method PUT -Body $oldSource -Expected 409
Require (@(Request "$geoUrl&q=updated" -Token $a).Count -eq 1) 'stale source version cannot overwrite the current projection'
