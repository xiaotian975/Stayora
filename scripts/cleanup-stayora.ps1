[CmdletBinding()]
param([switch]$DryRun, [switch]$LocalOnly, [switch]$KeepVolumes)

$ErrorActionPreference = 'Stop'
$root = [IO.Path]::GetFullPath((Split-Path -Parent $PSScriptRoot)).TrimEnd('\')
$rootPrefix = $root + '\'
$records = [Collections.Generic.List[object]]::new()
$issues = [Collections.Generic.List[string]]::new()
$removedBytes = [long]0

function Record([string]$Kind, [string]$Name, [string]$Action) {
    $records.Add([pscustomobject]@{ kind=$Kind; name=$Name; action=$Action })
    Write-Host "$Action [$Kind] $Name"
}

function Run-Docker([string[]]$DockerArgs) {
    $savedPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        $lines = @(& docker @DockerArgs 2>&1 | ForEach-Object { $_.ToString() })
        $exitCode = $LASTEXITCODE
    } finally { $ErrorActionPreference = $savedPreference }
    if ($exitCode -ne 0) { throw "docker $($DockerArgs -join ' '): $($lines -join ' ')" }
    $lines
}

function Inspect-Docker([string]$Kind, [string]$Id) {
    $raw = @(Run-Docker -DockerArgs @($Kind,'inspect',$Id)) -join "`n"
    @(ConvertFrom-Json -InputObject $raw)[0]
}

function Is-Stayora($Labels) {
    if (!$Labels) { return $false }
    return [string]$Labels.'com.docker.compose.project' -match '^stayora(?:[-_]|$)'
}

function Is-OwnContainer($Container) {
    if (!(Is-Stayora $Container.Config.Labels)) { return $false }
    $workingDir = [string]$Container.Config.Labels.'com.docker.compose.project.working_dir'
    # A Windows working-directory label, when available, must resolve inside this project.
    if ($workingDir -match '^[A-Za-z]:[\\/]') {
        $absolute = [IO.Path]::GetFullPath($workingDir).TrimEnd('\')
        return $absolute.Equals($root,[StringComparison]::OrdinalIgnoreCase) -or
            $absolute.StartsWith($rootPrefix,[StringComparison]::OrdinalIgnoreCase)
    }
    return $true
}

# Stop only host Java processes whose command lines identify this workspace.
# Do not stop Docker Desktop or unrelated Java/browser processes.
try {
    $javaProcesses = @(Get-CimInstance Win32_Process -ErrorAction Stop | Where-Object {
        $_.Name -in @('java.exe','javaw.exe') -and $_.CommandLine -and
        ($_.CommandLine.Replace('/','\').IndexOf($rootPrefix,[StringComparison]::OrdinalIgnoreCase) -ge 0)
    })
    foreach ($process in $javaProcesses) {
        if (!$DryRun) { Stop-Process -Id $process.ProcessId -ErrorAction Stop }
        Record 'process' ([string]$process.ProcessId) $(if ($DryRun) {'Would stop'} else {'Stopped'})
    }
} catch {
    $issues.Add('Process inspection: ' + $_.Exception.Message)
    Write-Warning 'Cannot inspect or stop host Java processes in this session.'
}

if (!$LocalOnly) {
    try {
        Run-Docker -DockerArgs @('info','--format','{{.ServerVersion}}') | Out-Null
        # Inventory first. Every removal below has a project label or a Stayora image tag.
        $containers = @(foreach ($id in @(Run-Docker -DockerArgs @('container','ls','-aq'))) {
            if ($id) { Inspect-Docker 'container' $id }
        })
        $owned = @($containers | Where-Object { Is-OwnContainer $_ })
        $excludedProjects = @($containers | Where-Object {
            (Is-Stayora $_.Config.Labels) -and !(Is-OwnContainer $_)
        } | ForEach-Object { [string]$_.Config.Labels.'com.docker.compose.project' })
        foreach ($container in $owned) {
            if (!$DryRun) { Run-Docker -DockerArgs @('container','rm','-f',$container.Id) | Out-Null }
            Record 'container' $container.Name $(if ($DryRun) {'Would remove'} else {'Removed'})
        }

        # Network/volume ownership is defined by Compose's project label.
        foreach ($kind in @('network','volume')) {
            if ($kind -eq 'volume' -and $KeepVolumes) { continue }
            $names = @(Run-Docker -DockerArgs @($kind,'ls','--filter','label=com.docker.compose.project','--format','{{.Name}}'))
            foreach ($name in $names) {
                if (!$name) { continue }
                $resource = Inspect-Docker $kind $name
                if (!(Is-Stayora $resource.Labels)) { continue }
                if ([string]$resource.Labels.'com.docker.compose.project' -in $excludedProjects) { continue }
                try {
                    # No force: Docker refuses to remove resources used by another container.
                    if (!$DryRun) { Run-Docker -DockerArgs @($kind,'rm',$name) | Out-Null }
                    Record $kind $name $(if ($DryRun) {'Would remove'} else {'Removed'})
                } catch { $issues.Add($_.Exception.Message); Write-Warning $_.Exception.Message }
            }
        }

        $remainingImages = @($containers | Where-Object { !(Is-OwnContainer $_) } | ForEach-Object Image)
        $imageIds = @(Run-Docker -DockerArgs @('image','ls','-aq') | Sort-Object -Unique)
        foreach ($id in $imageIds) {
            if (!$id) { continue }
            $image = Inspect-Docker 'image' $id
            if ($image.Id -in $remainingImages) { continue }
            if ($image.Config.Labels -and
                [string]$image.Config.Labels.'com.docker.compose.project' -in $excludedProjects) { continue }
            $tags = @($image.RepoTags | Where-Object { $_ -and $_ -match '^stayora(?:[-_]|$)' })
            $targets = @($tags)
            if (!$targets.Count -and !$image.RepoTags -and (Is-Stayora $image.Config.Labels)) {
                $targets = @($image.Id)
            }
            foreach ($target in $targets) {
                try {
                    if (!$DryRun) { Run-Docker -DockerArgs @('image','rm',$target) | Out-Null }
                    Record 'image' $target $(if ($DryRun) {'Would remove'} else {'Removed'})
                } catch { $issues.Add($_.Exception.Message); Write-Warning $_.Exception.Message }
            }
        }
    } catch {
        $issues.Add('Docker cleanup: ' + $_.Exception.Message)
        Write-Warning ('Docker cleanup incomplete: ' + $_.Exception.Message)
    }
}

# Rebuildable local outputs only. Keep source, .env, evidence, JDK, Maven and JMeter.
$relativeTargets = @('target','stayora-common\target','user-service\target','hotel-service\target',
    'reserve-service\target','pay-service\target','marketing-service\target','task-service\target',
    '.tools\sentinel-publish-check','docs\diagrams\stayora-flowchart\__pycache__',
    'tests\perf\__pycache__','.tools\publish-build.log')
$publicationDir = Join-Path $root '.tools\github-publish.git'
# It is safe to remove the publishing copy only after its exact commit is on GitHub.
if (Test-Path -LiteralPath $publicationDir) {
    try {
        $localHead = & git --git-dir="$publicationDir" rev-parse HEAD
        if ($LASTEXITCODE -ne 0) { throw 'Cannot inspect publishing copy' }
        $remoteLine = & git ls-remote https://github.com/xiaotian975/Stayora.git refs/heads/main
        if ($LASTEXITCODE -ne 0) { throw 'Cannot verify GitHub head' }
        if (($remoteLine -split '\s+')[0] -eq $localHead) {
            $relativeTargets += '.tools\github-publish.git'
        } else { Write-Warning 'Publishing copy retained: its commit is not the remote main head.' }
    } catch { Write-Warning 'Publishing copy retained because remote verification failed.' }
}
foreach ($dir in @(Get-ChildItem -LiteralPath (Join-Path $root '.tools') -Directory -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -match '^readme-config-check-[A-Za-z0-9_-]+$' })) {
    $relativeTargets += '.tools\' + $dir.Name
}
foreach ($relative in $relativeTargets) {
    $target = [IO.Path]::GetFullPath((Join-Path $root $relative))
    if (!$target.StartsWith($rootPrefix,[StringComparison]::OrdinalIgnoreCase)) {
        throw "Refusing path outside Stayora: $target"
    }
    if (!(Test-Path -LiteralPath $target)) { continue }
    try {
        $item = Get-Item -LiteralPath $target -Force
        if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
            throw "Refusing reparse point: $target"
        }
        $files = [Collections.Generic.List[object]]::new()
        if ($item.PSIsContainer) {
            $pending = [Collections.Generic.Queue[string]]::new()
            $pending.Enqueue($target)
            while ($pending.Count) {
                foreach ($child in @(Get-ChildItem -LiteralPath $pending.Dequeue() -Force -ErrorAction Stop)) {
                    if (($child.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
                        throw "Refusing nested reparse point: $($child.FullName)"
                    }
                    if ($child.PSIsContainer) { $pending.Enqueue($child.FullName) } else { $files.Add($child) }
                }
            }
        } else { $files.Add($item) }
        $size = [long](($files | Measure-Object -Property Length -Sum).Sum)
        if (!$DryRun) { Remove-Item -LiteralPath $target -Recurse -Force -ErrorAction Stop; $removedBytes += $size }
        Record 'local' $target $(if ($DryRun) {'Would remove'} else {'Removed'})
    } catch { $issues.Add($_.Exception.Message); Write-Warning $_.Exception.Message }
}

$reportDir = Join-Path $root '.tools'
New-Item -ItemType Directory -Path $reportDir -Force | Out-Null
$reportPath = Join-Path $reportDir ('cleanup-report-' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff') + '.json')
[pscustomobject]@{
    dryRun=[bool]$DryRun; localOnly=[bool]$LocalOnly; keepVolumes=[bool]$KeepVolumes
    localBytesRemoved=$removedBytes; resources=@($records.ToArray()); issues=@($issues.ToArray())
} | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $reportPath -Encoding UTF8
Write-Host ('Local reclaimed: {0:N2} MiB. Report: {1}' -f ($removedBytes/1MB),$reportPath)
if ($issues.Count) {
    Write-Warning 'Some checks/actions were blocked or failed; consult the report.'
    exit 1
}
