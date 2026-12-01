<#
.SYNOPSIS
Builds and tests the isolated, non-debuggable synthetic measurement APK.
.DESCRIPTION
Uses the existing development signing identity through the measurement Gradle
configuration. Does not load release credentials, install an APK, invoke ADB,
or access phone records. A clean release-signing environment is required.
#>
[CmdletBinding()]
param(
    [string] $JdkHome = 'D:\Android\Jdks\jdk-17.0.20.1+1',
    [string] $GradleUserHome = 'D:\Android\GradleUserHome\MobileHarness',
    [switch] $Offline,
    [switch] $SkipTests
)
$ErrorActionPreference = 'Stop'
$project = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\android-app'))
$wrapper = Join-Path $project 'gradlew.bat'
if (-not (Test-Path -LiteralPath (Join-Path $JdkHome 'bin\java.exe') -PathType Leaf)) { throw 'Configured JDK was not found.' }
if (-not (Test-Path -LiteralPath $wrapper -PathType Leaf)) { throw 'Gradle wrapper was not found.' }

# Check existence only; do not read or unlock signing material. Otherwise the
# common Gradle configuration could consume inherited release credentials.
$releaseVariables = @(
    'MOBILEHARNESS_RELEASE_STORE_FILE', 'MOBILEHARNESS_RELEASE_STORE_PASSWORD',
    'MOBILEHARNESS_RELEASE_KEY_ALIAS', 'MOBILEHARNESS_RELEASE_KEY_PASSWORD'
)
foreach ($variable in $releaseVariables) {
    if (Test-Path -LiteralPath ('Env:' + $variable)) {
        throw 'Release-signing environment is set. Use a clean shell for measurement builds.'
    }
}

$variables = @('JAVA_HOME', 'JAVA_TOOL_OPTIONS', 'GRADLE_USER_HOME')
$previous = @{}
foreach ($variable in $variables) { $previous[$variable] = [Environment]::GetEnvironmentVariable($variable, 'Process') }
$locationChanged = $false
try {
    $env:JAVA_HOME = $JdkHome
    $env:GRADLE_USER_HOME = $GradleUserHome
    # Gradle's Windows Unix-domain socket paths need a short temporary location.
    $socketDirectory = Join-Path $GradleUserHome 'socket-tmp'
    [void][IO.Directory]::CreateDirectory($socketDirectory)
    $socketOption = '"-Djdk.net.unixdomain.tmpdir=' + $socketDirectory + '"'
    $env:JAVA_TOOL_OPTIONS = (@($previous['JAVA_TOOL_OPTIONS'], $socketOption) | Where-Object { $_ }) -join ' '
    Push-Location -LiteralPath $project
    $locationChanged = $true
    $arguments = @('--no-configuration-cache', '--no-daemon', '--console=plain', ':app:assembleMeasurement')
    # The measurement variant explicitly enables this AGP local-test component.
    if (-not $SkipTests) { $arguments += ':app:testMeasurementUnitTest' }
    if ($Offline) { $arguments += '--offline' }
    & $wrapper @arguments
    if ($LASTEXITCODE -ne 0) { throw 'Measurement build or tests failed.' }
} finally {
    if ($locationChanged) { Pop-Location }
    foreach ($variable in $variables) { [Environment]::SetEnvironmentVariable($variable, $previous[$variable], 'Process') }
}
