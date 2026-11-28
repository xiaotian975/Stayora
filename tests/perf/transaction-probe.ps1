function Compile-TransactionProbe([string]$Root, [string]$Directory) {
    $classes = Join-Path $Directory 'classes'
    New-Item -ItemType Directory -Force $classes | Out-Null
    $buddy = Join-Path $Root '.tools/phase6-maven/net/bytebuddy/byte-buddy/1.10.22/byte-buddy-1.10.22.jar'
    if (!(Test-Path -LiteralPath $buddy)) { throw 'Diagnostic probe requires the existing local Byte Buddy 1.10.22 jar' }
    Checked (Join-Path $env:JAVA_HOME 'bin/javac.exe') @('-encoding','UTF-8','-source','8','-target','8','-cp',$buddy,'-d',$classes,(Join-Path $Root 'tests/perf/TransactionProbe.java')) | Out-Null
    # Package the agent and its existing offline dependency in one isolated diagnostic jar.
    Push-Location $classes
    try { Checked (Join-Path $env:JAVA_HOME 'bin/jar.exe') @('xf',$buddy) | Out-Null }
    finally { Pop-Location }
    $manifest = Join-Path $Directory 'manifest.mf'
    [IO.File]::WriteAllText($manifest,"Manifest-Version: 1.0`r`nPremain-Class: com.stayora.perf.TransactionProbe`r`n`r`n",[Text.Encoding]::ASCII)
    $jar = Join-Path $Directory 'transaction-probe.jar'
    Checked (Join-Path $env:JAVA_HOME 'bin/jar.exe') @('cfm',$jar,$manifest,'-C',$classes,'.') | Out-Null
    $jar
}
