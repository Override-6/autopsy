<#
.SYNOPSIS
    Starts the Autopsy built by build.ps1.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\run.ps1
#>
$ErrorActionPreference = 'Stop'
$distribution = Get-ChildItem (Join-Path $PSScriptRoot 'dist') -Directory -Filter 'autopsy-*' -ErrorAction SilentlyContinue |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $distribution) {
    Write-Error 'No build found. Run .\build.ps1 first.'
    exit 1
}
# The NetBeans platform keeps its own copy of the classes loaded at startup, and
# rebuilds it only when a folder's .lastModified file changes. A jar replaced
# by hand would otherwise be mixed with the old copy of its own classes.
$jars = Get-ChildItem (Join-Path $distribution.FullName '*\modules') -Recurse -File -Filter '*.jar'
$state = ($jars | Sort-Object FullName |
    ForEach-Object { "$($_.FullName)|$($_.Length)|$($_.LastWriteTimeUtc.Ticks)" }) -join "`n"
$stateFile = Join-Path $distribution.FullName '.jars-state'
if (-not (Test-Path $stateFile) -or (Get-Content $stateFile -Raw) -ne $state) {
    Get-ChildItem $distribution.FullName -Directory |
        ForEach-Object { Join-Path $_.FullName '.lastModified' } |
        Where-Object { Test-Path $_ } |
        ForEach-Object { (Get-Item $_ -Force).LastWriteTime = Get-Date }
    Set-Content $stateFile -Value $state -NoNewline
}

$launcher = Join-Path $distribution.FullName 'bin\autopsy64.exe'
# Start-Process refuses an empty argument list.
if ($args.Count -gt 0) {
    Start-Process $launcher -ArgumentList $args
} else {
    Start-Process $launcher
}
