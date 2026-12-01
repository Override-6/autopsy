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
Start-Process (Join-Path $distribution.FullName 'bin\autopsy64.exe') -ArgumentList $args
