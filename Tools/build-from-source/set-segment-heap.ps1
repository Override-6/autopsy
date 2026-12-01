<#
.SYNOPSIS
    Makes a Windows program use the segment heap.

.DESCRIPTION
    Autopsy's ingest threads allocate and free memory constantly in native code
    (reading and decompressing disk images). The classic Windows heap
    serializes allocations of this kind behind one lock, which left most ingest
    threads waiting. The segment heap (Windows 10 2004 and later; older
    versions ignore the setting) does not.

    The setting is part of the program's application manifest: this script adds
    it with the Windows SDK manifest tool (mt.exe), which the Visual Studio C++
    Build Tools install. No administrator rights or system settings are needed.

.PARAMETER Executable
    The program to change, such as <autopsy>\bin\autopsy64.exe.
#>
[CmdletBinding()]
param([Parameter(Mandatory = $true)][string]$Executable)

$ErrorActionPreference = 'Stop'
$Executable = (Resolve-Path $Executable).Path

$kits = Join-Path ${env:ProgramFiles(x86)} 'Windows Kits\10\bin'
$mt = Get-ChildItem (Join-Path $kits '*\x64\mt.exe') -ErrorAction SilentlyContinue |
    Sort-Object { [version]$_.Directory.Parent.Name } -Descending | Select-Object -First 1
if (-not $mt) {
    throw "mt.exe not found under $kits. Install the Windows SDK (part of the C++ Build Tools)."
}

$manifest = [System.IO.Path]::GetTempFileName()
try {
    & $mt.FullName -nologo "-inputresource:$Executable;#1" "-out:$manifest"
    if ($LASTEXITCODE -ne 0) { throw "Unable to read the manifest of $Executable" }
    $text = [System.IO.File]::ReadAllText($manifest)
    if ($text -match '<heapType\b') {
        Write-Host "$Executable already selects a heap type."
        return
    }
    $setting = '<heapType xmlns="http://schemas.microsoft.com/SMI/2020/WindowsSettings">SegmentHeap</heapType>'
    $end = [regex]::Match($text, '</(\w+:)?windowsSettings>')
    if (-not $end.Success) { throw "The manifest of $Executable has no windowsSettings element." }
    [System.IO.File]::WriteAllText($manifest, $text.Insert($end.Index, $setting))
    & $mt.FullName -nologo -manifest $manifest "-outputresource:$Executable;#1"
    if ($LASTEXITCODE -ne 0) { throw "Unable to update the manifest of $Executable" }
    Write-Host "$Executable now uses the segment heap."
} finally {
    Remove-Item $manifest -Force -ErrorAction SilentlyContinue
}
