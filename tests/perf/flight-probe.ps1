function Compile-FlightProbe([string]$Root,[string]$Directory) {
    $classes=Join-Path $Directory 'classes'
    New-Item -ItemType Directory -Force $classes | Out-Null
    $source=Join-Path $Root 'tests/perf/FlightProbe.java'
    Checked (Join-Path $env:JAVA_HOME 'bin/javac.exe') @('-encoding','UTF-8','-source','8','-target','8','-d',$classes,$source) | Out-Null
    $manifest=Join-Path $Directory 'manifest.mf'
    [IO.File]::WriteAllText($manifest,"Manifest-Version: 1.0`r`nPremain-Class: com.stayora.perf.FlightProbe`r`n`r`n",[Text.Encoding]::ASCII)
    $jar=Join-Path $Directory 'flight-probe.jar'
    Checked (Join-Path $env:JAVA_HOME 'bin/jar.exe') @('cfm',$jar,$manifest,'-C',$classes,'.') | Out-Null
    $jar
}
