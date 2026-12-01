<#
.SYNOPSIS
    Runs Autopsy headless (no GUI, no display needed) from the command line.

.DESCRIPTION
    Starts Autopsy with the window system disabled (--nogui, java.awt.headless)
    and passes the command line ingest options through. The console output of
    the run is streamed to this console and the script exits with Autopsy's
    exit code (0 = success).

    The Windows Autopsy launcher does not attach to the console it is started
    from, so the headless run mirrors its console output to
    <userdir>\var\log\cli-console.log, which this script follows.

.PARAMETER AutopsyHome
    The Autopsy installation directory (the one containing bin\autopsy64.exe).
    Defaults to the AUTOPSY_HOME environment variable.

.PARAMETER UserDir
    The Autopsy user directory to use for the run (settings, logs). Defaults to
    %LOCALAPPDATA%\autopsy-cli, separate from the desktop application's.

.PARAMETER Arguments
    The Autopsy command line options, e.g.:
      --createCase --caseName=CASE --caseBaseDir=D:\cases
      --addDataSource --dataSourcePath=D:\images\disk.E01
      --runIngest[=PROFILE]  --generateReports[=PROFILE]
      --listAllDataSources   --listAllIngestProfiles

.EXAMPLE
    .\autopsy-cli.ps1 -AutopsyHome C:\autopsy --createCase --caseName=demo `
        --caseBaseDir=D:\cases --addDataSource --dataSourcePath=D:\img\disk.E01 `
        --runIngest --generateReports
#>
[CmdletBinding()]
param(
    [string]$AutopsyHome = $env:AUTOPSY_HOME,
    [string]$UserDir = (Join-Path $env:LOCALAPPDATA 'autopsy-cli'),
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$Arguments
)

$ErrorActionPreference = 'Stop'

if (-not $AutopsyHome) {
    Write-Error 'Set -AutopsyHome or the AUTOPSY_HOME environment variable to the Autopsy installation directory.'
    exit 2
}
$launcher = Join-Path $AutopsyHome 'bin\autopsy64.exe'
if (-not (Test-Path $launcher)) {
    Write-Error "Autopsy launcher not found: $launcher"
    exit 2
}
if (-not $Arguments -or $Arguments.Count -eq 0) {
    Get-Help $PSCommandPath -Detailed
    exit 2
}

# "pwsh -File" (PowerShell 7) splits arguments such as --caseBaseDir=C:\cases
# at the drive colon into "--caseBaseDir=C" and "\cases". Put them back together.
$joined = @()
for ($i = 0; $i -lt $Arguments.Count; $i++) {
    $value = $Arguments[$i]
    if ($value -match '^--\w+=[A-Za-z]$' -and $i + 1 -lt $Arguments.Count -and $Arguments[$i + 1] -match '^[\\/]') {
        $value = $value + ':' + $Arguments[++$i]
    }
    $joined += $value
}
$Arguments = $joined

New-Item -ItemType Directory -Force $UserDir | Out-Null
$consoleLog = Join-Path $UserDir 'var\log\cli-console.log'
if (Test-Path $consoleLog) {
    Remove-Item $consoleLog -Force
}

# Quote arguments containing spaces for the launcher command line.
$quoted = $Arguments | ForEach-Object { if ($_ -match '\s' -and $_ -notmatch '^".*"$') { '"' + $_ + '"' } else { $_ } }
$launcherArgs = @('--userdir', "`"$UserDir`"", '--nosplash', '--nogui', '-J-Djava.awt.headless=true') + $quoted

$process = Start-Process -FilePath $launcher -ArgumentList $launcherArgs -PassThru -WindowStyle Hidden

# Stream the console log while the run is in progress.
$position = 0L
function Write-NewOutput {
    if (Test-Path $consoleLog) {
        $stream = [System.IO.File]::Open($consoleLog, 'Open', 'Read', 'ReadWrite')
        try {
            if ($stream.Length -gt $script:position) {
                $stream.Seek($script:position, 'Begin') | Out-Null
                $reader = New-Object System.IO.StreamReader($stream, [System.Text.Encoding]::UTF8)
                $text = $reader.ReadToEnd()
                $script:position = $stream.Length
                if ($text) { [Console]::Out.Write($text) }
            }
        } finally {
            $stream.Dispose()
        }
    }
}

while (-not $process.HasExited) {
    Write-NewOutput
    Start-Sleep -Milliseconds 500
}
Write-NewOutput

$exitCode = $process.ExitCode
if ($exitCode -ne 0) {
    # Command line errors are only written to the log.
    Select-String -Path (Join-Path $UserDir 'var\log\autopsy.log.0') -Pattern '^SEVERE: ' -ErrorAction SilentlyContinue |
        Select-Object -Last 3 | ForEach-Object { [Console]::Error.WriteLine($_.Line) }
    [Console]::Error.WriteLine("Autopsy exited with code $exitCode. Logs: $(Join-Path $UserDir 'var\log')")
}
exit $exitCode
