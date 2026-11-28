# Optional diagnostic driver. Native JMeter remains the default.
function New-ContainerLoadService([string]$JMeterHome, [string]$ScriptsDirectory, [string]$EvidenceDirectory) {
    $mounts = @(
        (([IO.Path]::GetFullPath($JMeterHome) -replace '\\','/').Replace("'", "''") + ':/jmeter:ro'),
        (([IO.Path]::GetFullPath($ScriptsDirectory) -replace '\\','/').Replace("'", "''") + ':/perf:ro'),
        (([IO.Path]::GetFullPath($EvidenceDirectory) -replace '\\','/').Replace("'", "''") + ':/evidence')
    )
    $config = "  perf-driver:`n    image: stayora-driver-unresolved:local`n    pull_policy: never`n    entrypoint: ['java']`n    user: '10001'`n    working_dir: /evidence`n    mem_limit: '1g'`n    volumes:`n"
    foreach ($mount in $mounts) { $config += "      - '$mount'`n" }
    $config
}

function Set-ContainerLoadImage([string[]]$ComposeArguments, [string]$OverrideFile, [string]$EvidenceDirectory) {
    # Reuse the immutable image of the reserve container built for this run; no extra pull.
    $log = Join-Path $EvidenceDirectory 'container-driver-image-stderr.log'
    $previousPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        $ids = @(& docker @ComposeArguments ps -q reserve-service 2> $log)
        if ($LASTEXITCODE -ne 0 -or $ids.Count -ne 1 -or $ids[0] -notmatch '^[a-f0-9]{12,64}$') {
            throw 'Cannot identify the owned reserve container for the diagnostic driver'
        }
        $images = @(& docker inspect --format '{{.Image}}' $ids[0] 2>> $log)
        if ($LASTEXITCODE -ne 0 -or $images.Count -ne 1 -or $images[0] -notmatch '^sha256:[a-f0-9]{64}$') {
            throw 'Cannot resolve the diagnostic driver image'
        }
        $config = [IO.File]::ReadAllText($OverrideFile)
        if (!$config.Contains('image: stayora-driver-unresolved:local')) { throw 'Missing diagnostic driver image placeholder' }
        [IO.File]::WriteAllText($OverrideFile, $config.Replace('image: stayora-driver-unresolved:local', "image: $($images[0])"))
        @{image=$images[0];sourceContainer=$ids[0];sourceService='reserve-service';pullPolicy='never'} |
            ConvertTo-Json | Set-Content (Join-Path $EvidenceDirectory 'container-driver-image.json') -Encoding UTF8
        $images[0]
    } finally { $ErrorActionPreference = $previousPreference }
}

function Get-ContainerLoadId([string]$Project, [string]$EvidenceDirectory) {
    $name = "$Project-load-driver"
    $log = Join-Path $EvidenceDirectory 'container-driver-inspect-stderr.log'
    $previousPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        # No embedded quotes in the Go template: also works through native PS 5.1 argument passing.
        $format = '{{.Id}}|{{json .Config.Labels}}'
        $labels = @(& docker inspect --format $format $name 2>> $log)
        $code = $LASTEXITCODE
        if ($code -eq 0) {
            $fields = (($labels -join '').Trim()) -split '\|',2
            if ($fields.Count -ne 2 -or $fields[0] -notmatch '^[a-f0-9]{64}$') { throw 'Invalid diagnostic driver identity' }
            try { $metadata = ConvertFrom-Json -InputObject $fields[1] -ErrorAction Stop }
            catch { throw 'Invalid diagnostic driver labels' }
            if ($metadata.'com.docker.compose.project' -ne $Project -or $metadata.'com.docker.compose.service' -ne 'perf-driver') {
                throw "Refusing a driver with different ownership labels: $name"
            }
            $fields[0]
        }
    } finally { $ErrorActionPreference = $previousPreference }
}

function Stop-ContainerLoad([string]$Project, [string]$EvidenceDirectory) {
    # Use the verified immutable ID so a replacement container cannot be stopped by name.
    $id = Get-ContainerLoadId $Project $EvidenceDirectory
    if (!$id) { return }
    $log = Join-Path $EvidenceDirectory 'container-driver-cleanup.log'
    $previousPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        & docker stop --time 5 $id 1>> "$log.stdout" 2>> $log
        if ($LASTEXITCODE -ne 0) { throw "Cannot stop owned diagnostic driver: $id" }
    } finally { $ErrorActionPreference = $previousPreference }
}
