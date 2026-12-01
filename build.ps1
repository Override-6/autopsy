<#
.SYNOPSIS
    Builds this Autopsy fork, with its patched Sleuth Kit, on Windows x64.

.DESCRIPTION
    Checks the prerequisites that need an installer (git, Node.js, Visual
    Studio C++ Build Tools), downloads a JDK 21 and Apache Ant if needed,
    prepares the patched Sleuth Kit (Tools\build-from-source\setup-tsk.ps1) and
    builds the distribution into dist\. Everything downloaded goes into the
    .build folder; nothing is installed system wide.

    Start Autopsy afterwards with .\run.ps1

.PARAMETER JdkHome
    A JDK 21 to use. By default JAVA_HOME is used if it is a JDK 21, otherwise
    Eclipse Temurin 21 is downloaded.

.PARAMETER AutopsyRelease
    An extracted official Autopsy release to take the prebuilt libraries from,
    to avoid downloading it (about 1.25 GB).

.PARAMETER RebuildSleuthKit
    Prepare the Sleuth Kit again even if it was already prepared.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\build.ps1
#>
[CmdletBinding()]
param(
    [string]$JdkHome,
    [string]$AutopsyRelease,
    [switch]$RebuildSleuthKit
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$root = $PSScriptRoot
$work = Join-Path $root '.build'
New-Item -ItemType Directory -Force $work | Out-Null
$tar = Join-Path $env:SystemRoot 'System32\tar.exe'
$antVersion = '1.10.15'

function Get-JavaMajorVersion([string]$javaHome) {
    if (-not $javaHome) { return $null }
    $release = Join-Path $javaHome 'release'
    if (-not (Test-Path (Join-Path $javaHome 'bin\javac.exe')) -or -not (Test-Path $release)) { return $null }
    $match = Select-String -Path $release -Pattern '^JAVA_VERSION="(\d+)' | Select-Object -First 1
    if ($match) { return [int]$match.Matches[0].Groups[1].Value }
    return $null
}

function Get-Download([string]$url, [string]$destination) {
    Write-Host "Downloading $url"
    & curl.exe -L --fail --silent --show-error -o "$destination.part" $url
    if ($LASTEXITCODE -ne 0) { throw "Download failed: $url" }
    Move-Item -Force "$destination.part" $destination
}

# --- Prerequisites that need an installer -----------------------------------
$missing = @()
if (-not (Get-Command git -ErrorAction SilentlyContinue)) {
    $missing += 'git:      winget install --id Git.Git --exact'
}
if (-not (Get-Command npm.cmd -ErrorAction SilentlyContinue)) {
    $missing += 'Node.js:  winget install --id OpenJS.NodeJS.LTS --exact'
}
$vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
$compiler = $null
if (Test-Path $vswhere) {
    # The Sleuth Kit projects use the v142 toolset: an optional component of
    # Visual Studio 2022, the default one of Visual Studio 2019.
    $compiler = & $vswhere -latest -products * -requires Microsoft.VisualStudio.ComponentGroup.VC.Tools.142.x86.x64 -property installationPath
    if (-not $compiler) {
        $compiler = & $vswhere -latest -products * -version '[16.0,17.0)' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    }
}
if (-not $compiler) {
    $missing += 'C++ Build Tools: winget install --id Microsoft.VisualStudio.2022.BuildTools --exact --override "--wait --passive --add Microsoft.VisualStudio.Workload.VCTools --includeRecommended --add Microsoft.VisualStudio.ComponentGroup.VC.Tools.142.x86.x64"'
}
if ($missing.Count -gt 0) {
    Write-Host 'Please install the missing prerequisites, open a new terminal and run this script again:' -ForegroundColor Yellow
    $missing | ForEach-Object { Write-Host "  $_" }
    exit 1
}

# --- JDK 21 -----------------------------------------------------------------
if (-not $JdkHome -and (Get-JavaMajorVersion $env:JAVA_HOME) -eq 21) {
    $JdkHome = $env:JAVA_HOME
}
if (-not $JdkHome) {
    $jdkDir = Join-Path $work 'jdk'
    $existing = Get-ChildItem $jdkDir -Directory -ErrorAction SilentlyContinue | Where-Object { (Get-JavaMajorVersion $_.FullName) -eq 21 } | Select-Object -First 1
    if (-not $existing) {
        New-Item -ItemType Directory -Force $jdkDir | Out-Null
        $zip = Join-Path $work 'jdk21.zip'
        Get-Download 'https://api.adoptium.net/v3/binary/latest/21/ga/windows/x64/jdk/hotspot/normal/eclipse' $zip
        & $tar -xf $zip -C $jdkDir
        if ($LASTEXITCODE -ne 0) { throw 'Unable to extract the JDK' }
        Remove-Item $zip
        $existing = Get-ChildItem $jdkDir -Directory | Where-Object { (Get-JavaMajorVersion $_.FullName) -eq 21 } | Select-Object -First 1
    }
    $JdkHome = $existing.FullName
}
if ((Get-JavaMajorVersion $JdkHome) -ne 21) {
    throw "Not a JDK 21: $JdkHome"
}
Write-Host "JDK: $JdkHome"

# --- Apache Ant -------------------------------------------------------------
$antHome = Join-Path $work "apache-ant-$antVersion"
if (-not (Test-Path (Join-Path $antHome 'bin\ant.bat'))) {
    $zip = Join-Path $work 'ant.zip'
    Get-Download "https://archive.apache.org/dist/ant/binaries/apache-ant-$antVersion-bin.zip" $zip
    & $tar -xf $zip -C $work
    if ($LASTEXITCODE -ne 0) { throw 'Unable to extract Apache Ant' }
    Remove-Item $zip
}

# --- Patched Sleuth Kit -----------------------------------------------------
$tskRoot = Join-Path $work 'tsk'
$tskHome = Join-Path $tskRoot 'sleuthkit'
$tskReady = Join-Path $tskRoot 'ready'
if ($RebuildSleuthKit -or -not (Test-Path $tskReady)) {
    Remove-Item $tskReady -ErrorAction SilentlyContinue
    $setupArguments = @{ Destination = $tskRoot; JdkHome = $JdkHome }
    if ($AutopsyRelease) { $setupArguments.AutopsyRelease = $AutopsyRelease }
    & (Join-Path $root 'Tools\build-from-source\setup-tsk.ps1') @setupArguments
    Set-Content $tskReady (Get-Date -Format o)
}

# --- Autopsy ----------------------------------------------------------------
$env:JAVA_HOME = $JdkHome
$env:TSK_HOME = $tskHome
$env:PATH = "$JdkHome\bin;$antHome\bin;$env:PATH"
Push-Location $root
try {
    & ant build-zip
    if ($LASTEXITCODE -ne 0) { throw "The Autopsy build failed (exit code $LASTEXITCODE)" }
} finally {
    Pop-Location
}

$distribution = Get-ChildItem (Join-Path $root 'dist') -Directory -Filter 'autopsy-*' | Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $distribution) { throw 'No distribution was produced in dist\' }
# The ingest threads wait on each other in the classic Windows heap.
& (Join-Path $root 'Tools\build-from-source\set-segment-heap.ps1') -Executable (Join-Path $distribution.FullName 'bin\autopsy64.exe')

$config = Join-Path $distribution.FullName 'etc\autopsy.conf'
$lines = @(Get-Content $config | Where-Object { $_ -notmatch '^\s*jdkhome=' })
$lines += "jdkhome=`"$($JdkHome -replace '\\', '/')`""
Set-Content $config $lines

Write-Host ''
Write-Host "Build complete: $($distribution.FullName)" -ForegroundColor Green
Write-Host 'Start Autopsy:        .\run.ps1'
Write-Host "Run without the GUI:  .\Tools\headless\autopsy-cli.cmd -AutopsyHome `"$($distribution.FullName)`"  (lists the options)"
