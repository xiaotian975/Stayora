[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'file-hash.ps1')
$toolsDir = Join-Path (Split-Path -Parent $PSScriptRoot) '.tools'
$destination = Join-Path $toolsDir 'apache-jmeter-5.6.3'
if (Test-Path (Join-Path $destination 'bin/jmeter.bat')) {
    Write-Host "JMeter is available: $destination"
    return
}
$archive = Join-Path $toolsDir 'apache-jmeter-5.6.3.zip'
$expected = '387fadca903ee0aa30e3f2115fdfedb3898b102e6b9fe7cc3942703094bd2e65b235df2b0c6d0d3248e74c9a7950a36e42625fd74425368342c12e40b0163076'
New-Item -ItemType Directory -Force $toolsDir | Out-Null
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
if (!(Test-Path -LiteralPath $archive) -or (Get-StayoraFileHash -LiteralPath $archive -Algorithm SHA512).Hash -ne $expected) {
    Invoke-WebRequest 'https://archive.apache.org/dist/jmeter/binaries/apache-jmeter-5.6.3.zip' -OutFile $archive -UseBasicParsing
}
if ((Get-StayoraFileHash -LiteralPath $archive -Algorithm SHA512).Hash -ne $expected) { throw 'JMeter archive SHA-512 mismatch' }
if (Test-Path -LiteralPath $destination) { throw "Incomplete JMeter directory exists. Inspect $destination before extracting again." }
Expand-Archive -LiteralPath $archive -DestinationPath $toolsDir
Write-Host "JMeter is available: $destination"
