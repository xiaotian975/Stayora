[CmdletBinding()]
param([string]$EvidenceDirectory)
$root = Split-Path -Parent $PSScriptRoot
if (!$EvidenceDirectory) { $EvidenceDirectory = Join-Path $root ('.tools/jmeter-diagnostics-' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff')) }
New-Item -ItemType Directory -Force $EvidenceDirectory | Out-Null
$EvidenceDirectory = (Resolve-Path -LiteralPath $EvidenceDirectory).Path
try {
    $events = @(Get-WinEvent -FilterHashtable @{LogName='Application';Id=@(1000,1001);StartTime=(Get-Date).AddHours(-4)} -MaxEvents 200 -ErrorAction Stop |
        Where-Object {$_.Message -match '(?i)java\.exe|jvm\.dll'} | Select-Object -First 8 TimeCreated,Id,ProviderName,Message)
    $events | ConvertTo-Json -Depth 4 | Set-Content (Join-Path $EvidenceDirectory 'java-crash-events.json') -Encoding UTF8
    if ($events.Count) { $events | Format-List | Out-Host } else { Write-Host 'No recent Java crash event found in the Application log.' }
} catch {
    $_.Exception.Message | Set-Content (Join-Path $EvidenceDirectory 'event-log-error.txt') -Encoding UTF8
    Write-Warning "Cannot read crash events: $($_.Exception.Message)"
}
try {
    Get-CimInstance Win32_OperatingSystem -ErrorAction Stop |
        Select-Object Caption,Version,OSArchitecture,TotalVisibleMemorySize,FreePhysicalMemory,TotalVirtualMemorySize,FreeVirtualMemory |
        ConvertTo-Json | Set-Content (Join-Path $EvidenceDirectory 'memory.json') -Encoding UTF8
} catch { $_.Exception.Message | Set-Content (Join-Path $EvidenceDirectory 'memory-error.txt') -Encoding UTF8 }
Write-Host "JMeter diagnostic logs: $EvidenceDirectory"
