$toolRoot = Join-Path $PSScriptRoot '.tools'
$jdkHome = Join-Path $toolRoot 'temurin8\jdk-8.0.512.9-hotspot'
$mavenBin = Join-Path $toolRoot 'apache-maven-3.9.16\bin'
$javaBin = Join-Path $jdkHome 'bin'

if (!(Test-Path -LiteralPath (Join-Path $javaBin 'javac.exe') -PathType Leaf)) {
    throw "Stayora JDK 8 was not found in $jdkHome"
}
if (!(Test-Path -LiteralPath (Join-Path $mavenBin 'mvn.cmd') -PathType Leaf)) {
    throw "Stayora Maven was not found in $mavenBin"
}

$env:JAVA_HOME = $jdkHome
$env:MAVEN_BASEDIR = $PSScriptRoot
$remainingPath = $env:Path -split ';' | Where-Object {
    $_ -and $_ -ne $javaBin -and $_ -ne $mavenBin
}
$env:Path = (@($javaBin, $mavenBin) + @($remainingPath)) -join ';'
