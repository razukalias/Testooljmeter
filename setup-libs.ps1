<#
  Downloads the libraries TsRunner.groovy needs (Apache POI, to read and write the Excel workbooks) into JMeter's lib folder.
  JMeter already has commons-io, commons-codec, commons-collections4, commons-math3 and log4j; jars that are already in lib are left alone.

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
    @('com/github/virtuald/curvesapi/1.08',             'curvesapi-1.08.jar')
)

foreach ($jar in $jars) {
    $file = $jar[1]
    $artifact = $file -replace '-\d[\d.]*\.jar$', ''
    $present = Get-ChildItem -Path $lib -Filter '*.jar' | Where-Object { $_.Name -match ('^' + [regex]::Escape($artifact) + '-\d') }
    if ($present) { Write-Host "skip   $artifact (already in lib: $($present[0].Name))"; continue }
    Write-Host "fetch  $file"
    Invoke-WebRequest -Uri "$maven/$($jar[0])/$file" -OutFile (Join-Path $lib $file) -UseBasicParsing
}
Write-Host 'Done. Restart JMeter.'
