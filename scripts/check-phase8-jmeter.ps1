[CmdletBinding()]
param(
    [string]$JMeterHome = '.tools/apache-jmeter-5.6.3',
    [string]$JMeterJavaHome,
    [string]$EvidenceDirectory
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
. (Join-Path $PSScriptRoot 'jmeter-process.ps1')
if (![IO.Path]::IsPathRooted($JMeterHome)) { $JMeterHome = Join-Path $root $JMeterHome }
$jar = Join-Path (Resolve-Path -LiteralPath $JMeterHome) 'bin/ApacheJMeter.jar'
if (!$JMeterJavaHome) { $JMeterJavaHome = Join-Path $root '.tools/temurin8/jdk-8.0.512.9-hotspot' }
$java = Join-Path (Resolve-Path -LiteralPath $JMeterJavaHome) 'bin/java.exe'
if (!(Test-Path -LiteralPath $jar) -or !(Test-Path -LiteralPath $java)) { throw 'JMeter jar or Java executable not found' }
if (!$EvidenceDirectory) { $EvidenceDirectory = Join-Path $root ('.tools/jmeter-probe-' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff')) }
New-Item -ItemType Directory -Force $EvidenceDirectory | Out-Null
$EvidenceDirectory = (Resolve-Path -LiteralPath $EvidenceDirectory).Path
$javac = Join-Path (Resolve-Path -LiteralPath $JMeterJavaHome) 'bin/javac.exe'
if (!(Test-Path -LiteralPath $javac)) { throw 'The phase-script check requires a JDK containing bin/javac.exe' }
$jmeterRoot = Split-Path (Split-Path $jar -Parent) -Parent
$groovyClasspath = (Join-Path $jmeterRoot 'lib/*') + ';' + (Join-Path $jmeterRoot 'lib/ext/*')
& $javac '-encoding' 'UTF-8' '-cp' $groovyClasspath '-d' $EvidenceDirectory (Join-Path $root 'tests/perf/PhaseBoundaryProbe.java') (Join-Path $root 'tests/perf/RatePacingProbe.java')
if ($LASTEXITCODE -ne 0) { throw 'Cannot compile the phase boundary probe' }
$phaseProcess=$null
try {
    $phaseArguments=@('-Xms64m','-Xmx256m','-Djava.awt.headless=true','-cp',"$EvidenceDirectory;$groovyClasspath",'PhaseBoundaryProbe',
        (Join-Path $root 'tests/perf/prepare-request.groovy'),(Join-Path $root 'tests/perf/finish-request.groovy'),$EvidenceDirectory,
        (Join-Path $jmeterRoot 'bin/jmeter.properties'),(Join-Path $root 'tests/perf/stayora.jmx'))
    $phaseProcess=Start-JMeterProcess $java $phaseArguments $root (Join-Path $EvidenceDirectory 'phase-stdout.log') (Join-Path $EvidenceDirectory 'phase-stderr.log')
    if(!$phaseProcess.WaitForExit(45000)){throw "Groovy phase probe timed out. Logs: $EvidenceDirectory"}
    $phaseProcess.WaitForExit()
    if($phaseProcess.ExitCode -ne 0){throw "Groovy phase probe failed. Logs: $EvidenceDirectory"}
    Write-Host 'PASS shared-process warmup barrier and phase snapshots'
} finally {
    if($phaseProcess){if(!$phaseProcess.HasExited){$phaseProcess.Kill();$phaseProcess.WaitForExit()};$phaseProcess.Dispose()}
}
$pacingProcess=$null
try {
    $pacingArguments=@('-Xms64m','-Xmx256m','-Djava.awt.headless=true','-cp',"$EvidenceDirectory;$groovyClasspath",'RatePacingProbe',
        (Join-Path $root 'tests/perf/shared-pacing.groovy'),(Join-Path $jmeterRoot 'bin/jmeter.properties'),$EvidenceDirectory)
    $pacingProcess=Start-JMeterProcess $java $pacingArguments $root (Join-Path $EvidenceDirectory 'pacing-stdout.log') (Join-Path $EvidenceDirectory 'pacing-stderr.log')
    if(!$pacingProcess.WaitForExit(30000)){throw "Pacing probe timed out. Logs: $EvidenceDirectory"}
    $pacingProcess.WaitForExit()
    if($pacingProcess.ExitCode -ne 0){throw "Pacing probe failed. Logs: $EvidenceDirectory"}
    Write-Host 'PASS real JMeter quantization reproduction and fractional 150-QPS pacing'
} finally {
    if($pacingProcess){if(!$pacingProcess.HasExited){$pacingProcess.Kill();$pacingProcess.WaitForExit()};$pacingProcess.Dispose()}
}
$jtl = Join-Path $EvidenceDirectory 'probe.jtl'
$propertiesFile = Join-Path $EvidenceDirectory 'probe.properties'
Write-JMeterProperties @{'jmeter.save.saveservice.output_format'='csv';'jmeter.save.saveservice.print_field_names'='true';'stayora.probe.properties'='ready'} $propertiesFile
$arguments = @('-Xms128m','-Xmx512m','-XX:+UseParallelGC','-Djava.awt.headless=true','-Dfile.encoding=UTF-8',
    "-XX:ErrorFile=$($EvidenceDirectory.Replace('\','/'))/hs_err_pid%p.log",'-jar',$jar,'-n',
    '-t',(Join-Path $root 'tests/perf/engine-probe.jmx'),'-l',$jtl,'-j',(Join-Path $EvidenceDirectory 'probe-jmeter.log'),
    '-q',$propertiesFile)
$process = $null
try {
    $process = Start-JMeterProcess $java $arguments $root (Join-Path $EvidenceDirectory 'stdout.log') (Join-Path $EvidenceDirectory 'stderr.log')
    if (!$process.WaitForExit(45000)) { throw "JMeter engine probe timed out. Logs: $EvidenceDirectory" }
    $process.WaitForExit()
    $process.ExitCode | Set-Content (Join-Path $EvidenceDirectory 'exit-code.txt')
    if ($process.ExitCode -ne 0) { throw "JMeter engine probe exited with $($process.ExitCode). Logs: $EvidenceDirectory" }
    if (!(Test-Path -LiteralPath $jtl)) { throw "JMeter engine probe produced no JTL. Logs: $EvidenceDirectory" }
    $rows = @(Import-Csv -LiteralPath $jtl)
    if ($rows.Count -ne 1 -or $rows[0].responseCode -ne '200' -or $rows[0].success -ne 'true') {
        throw "JMeter engine/Groovy probe failed. Logs: $EvidenceDirectory"
    }
    Write-Host "PASS JMeter native startup, plan loading and Groovy execution. Logs: $EvidenceDirectory"
} finally {
    if ($process) {
        if (!$process.HasExited) { $process.Kill(); $process.WaitForExit() }
        $process.Dispose()
    }
}
