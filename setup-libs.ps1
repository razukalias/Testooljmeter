<#
  Downloads the libraries TsRunner.groovy needs (Apache POI, to read and write the Excel workbooks, and httpclient-win + JNA for Windows integrated authentication) into JMeter's lib folder.
  JMeter already has commons-io, commons-codec, commons-collections4, commons-math3 and log4j; jars that are already in lib are left alone. Older or newer versions of the libraries listed below are moved to <JMeterHome>\lib-old-versions.

  Usage (PowerShell):   .\setup-libs.ps1 -JMeterHome C:\apache-jmeter-5.6.3
  Then restart JMeter.
#>
param([Parameter(Mandatory = $true)][string]$JMeterHome)

$ErrorActionPreference = 'Stop'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$lib = Join-Path $JMeterHome 'lib'
if (-not (Test-Path $lib)) { throw "There is no 'lib' folder in $JMeterHome - give the folder that contains bin and lib." }

$maven = 'https://repo1.maven.org/maven2'
$jars = @(
    @('org/apache/poi/poi/5.2.5',                       'poi-5.2.5.jar'),
    @('org/apache/poi/poi-ooxml/5.2.5',                 'poi-ooxml-5.2.5.jar'),
    @('org/apache/poi/poi-ooxml-lite/5.2.5',            'poi-ooxml-lite-5.2.5.jar'),
    @('org/apache/xmlbeans/xmlbeans/5.2.0',             'xmlbeans-5.2.0.jar'),
    @('org/apache/commons/commons-compress/1.26.0',     'commons-compress-1.26.0.jar'),
    @('com/zaxxer/SparseBitSet/1.3',                    'SparseBitSet-1.3.jar'),
    @('com/github/virtuald/curvesapi/1.08',             'curvesapi-1.08.jar'),
    # Windows integrated authentication (Negotiate / NTLM / Kerberos with the logged-on user)
    @('org/apache/httpcomponents/httpclient-win/4.5.14', 'httpclient-win-4.5.14.jar'),
    @('net/java/dev/jna/jna/5.13.0',                    'jna-5.13.0.jar'),
    @('net/java/dev/jna/jna-platform/5.13.0',           'jna-platform-5.13.0.jar')
)

foreach ($jar in $jars) {
    $file = $jar[1]
    $artifact = $file -replace '-\d[\d.]*\.jar$', ''
    $target = Join-Path $lib $file

    # Another version of the same library in lib (or lib\ext) is a problem: an older one wins on the classpath and POI then fails with
    # "NoSuchMethodError" (typically commons-compress). Such jars are moved, not deleted, to <JMeterHome>\lib-old-versions.
    $dirs = @($lib); $ext = Join-Path $lib 'ext'; if (Test-Path $ext) { $dirs += $ext }
    $others = Get-ChildItem -Path $dirs -Filter '*.jar' | Where-Object { $_.Name -match ('^' + [regex]::Escape($artifact) + '-\d') -and $_.Name -ne $file }
    foreach ($o in $others) {
        $old = Join-Path $JMeterHome 'lib-old-versions'
        New-Item -ItemType Directory -Force -Path $old | Out-Null
        Move-Item -Path $o.FullName -Destination (Join-Path $old $o.Name) -Force
        Write-Host "moved  $($o.Name) -> lib-old-versions (the runner needs $file)"
    }

    if (Test-Path $target) { Write-Host "ok     $file"; continue }
    Write-Host "fetch  $file"
    Invoke-WebRequest -Uri "$maven/$($jar[0])/$file" -OutFile $target -UseBasicParsing
}
Write-Host 'Done. Restart JMeter.'
