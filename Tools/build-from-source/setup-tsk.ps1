<#
.SYNOPSIS
    Prepares a TSK_HOME with the patched Sleuth Kit for building this Autopsy
    fork on Windows (x64).

.DESCRIPTION
    1. Clones the patched Sleuth Kit (branch develop-4.1x), or updates the
       clone of an earlier run.
    2. Builds libtsk_jni.dll with MSBuild.
    3. Takes the Sleuth Kit jars and third party native libraries from the
       official Autopsy release (downloaded if not supplied).
    4. Compiles the patched Sleuth Kit Java code, puts it and the patched
       libtsk_jni.dll into sleuthkit-<version>.jar and lays everything out as
       the Autopsy build expects.

    The resulting folder is then used as TSK_HOME for "ant build".

.PARAMETER Destination
    Folder to create the TSK_HOME in (the Sleuth Kit clone itself).

.PARAMETER JdkHome
    A JDK 21 installation. Defaults to the JAVA_HOME environment variable.

.PARAMETER AutopsyRelease
    An extracted official Autopsy release folder (containing autopsy\modules).
    If omitted, the release zip (about 1.25 GB) is downloaded.

.EXAMPLE
    .\setup-tsk.ps1 -Destination D:\build\tsk -JdkHome "C:\Program Files\Java\jdk-21"
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Destination,
    [string]$JdkHome = $env:JAVA_HOME,
    [string]$AutopsyRelease,
    [string]$Repository = 'https://github.com/Override-6/sleuthkit.git',
    [string]$Branch = 'develop-4.1x',
    [string]$ReleaseVersion = '4.23.1'
)

$ErrorActionPreference = 'Stop'

function Invoke-Checked([string]$What, [scriptblock]$Command) {
    & $Command
    if ($LASTEXITCODE -ne 0) {
        throw "$What failed with exit code $LASTEXITCODE"
    }
}

# --- Prerequisites ----------------------------------------------------------
if (-not (Get-Command git -ErrorAction SilentlyContinue)) {
    throw 'git is required.'
}
if (-not $JdkHome -or -not (Test-Path (Join-Path $JdkHome 'bin\jar.exe'))) {
    throw 'A JDK is required: pass -JdkHome or set JAVA_HOME.'
}
$vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
$msbuild = $null
if (Test-Path $vswhere) {
    $msbuild = & $vswhere -latest -products * -requires Microsoft.Component.MSBuild -find 'MSBuild\**\Bin\amd64\MSBuild.exe' | Select-Object -First 1
}
if (-not $msbuild) {
    throw @'
MSBuild with the C++ v142 toolset is required. Install it with:
  winget install --id Microsoft.VisualStudio.2022.BuildTools --exact --override "--wait --passive --add Microsoft.VisualStudio.Workload.VCTools --includeRecommended --add Microsoft.VisualStudio.ComponentGroup.VC.Tools.142.x86.x64"
'@
}

New-Item -ItemType Directory -Force $Destination | Out-Null
$Destination = (Resolve-Path $Destination).Path
$tsk = Join-Path $Destination 'sleuthkit'
$downloads = Join-Path $Destination 'downloads'
New-Item -ItemType Directory -Force $downloads | Out-Null

# --- 1. Sources -------------------------------------------------------------
if (-not (Test-Path (Join-Path $tsk '.git'))) {
    Write-Host "Cloning $Repository ($Branch)..."
    Invoke-Checked 'git clone' { git clone --depth 1 --branch $Branch $Repository $tsk }
} else {
    # An earlier build left a clone: bring it up to date, or the new Autopsy
    # would be built with the old Sleuth Kit.
    Write-Host "Updating $tsk..."
    Invoke-Checked 'git pull' { git -C $tsk pull --ff-only }
}

# --- 2. Native build --------------------------------------------------------
$nuget = Join-Path $downloads 'nuget.exe'
if (-not (Test-Path $nuget)) {
    Invoke-WebRequest -UseBasicParsing -Uri 'https://dist.nuget.org/win-x86-commandline/latest/nuget.exe' -OutFile $nuget
}
Write-Host 'Restoring native dependencies...'
Invoke-Checked 'nuget restore' { & $nuget restore (Join-Path $tsk 'win32\tsk-win.sln') }

Write-Host 'Building libtsk_jni.dll...'
$env:JDK_HOME = $JdkHome
$solutionDir = (Join-Path $tsk 'win32') + '\\'
Invoke-Checked 'MSBuild' {
    & $msbuild (Join-Path $tsk 'win32\tsk_jni\tsk_jni.vcxproj') /p:Configuration=Release /p:Platform=x64 "/p:SolutionDir=$solutionDir" /m /nologo /v:minimal
}
$releaseDir = Join-Path $tsk 'win32\x64\Release'
$dll = Join-Path $releaseDir 'libtsk_jni.dll'
if (-not (Test-Path $dll)) {
    throw "Build did not produce $dll"
}

# --- 3. Jars and libraries from the official release ------------------------
if (-not $AutopsyRelease) {
    $zip = Join-Path $downloads "autopsy-$ReleaseVersion.zip"
    if (-not (Test-Path $zip)) {
        Write-Host "Downloading the Autopsy $ReleaseVersion release..."
        $url = "https://github.com/sleuthkit/autopsy/releases/download/autopsy-$ReleaseVersion/autopsy-$ReleaseVersion.zip"
        Invoke-Checked 'download' { curl.exe -L --fail -o "$zip.part" $url }
        Move-Item -Force "$zip.part" $zip
    }
    $AutopsyRelease = Join-Path $downloads "autopsy-$ReleaseVersion"
    if (-not (Test-Path (Join-Path $AutopsyRelease 'autopsy\modules'))) {
        # Use the Windows tar, which reads zip files (GNU tar does not).
        Invoke-Checked 'unzip' { & "$env:SystemRoot\System32\tar.exe" -xf $zip -C $downloads }
    }
}
$modules = Join-Path $AutopsyRelease 'autopsy\modules'
if (-not (Test-Path $modules)) {
    throw "Not an extracted Autopsy release: $AutopsyRelease"
}
$ext = Join-Path $modules 'ext'

$jarSource = Get-ChildItem $ext -Filter 'sleuthkit-*.jar' | Where-Object { $_.Name -match '^sleuthkit-(\d+\.\d+\.\d+)\.jar$' } | Select-Object -First 1
if (-not $jarSource) {
    throw "sleuthkit-<version>.jar not found in $ext"
}
$version = [regex]::Match($jarSource.Name, '\d+\.\d+\.\d+').Value

$distDir = Join-Path $tsk 'bindings\java\dist'
$libDir = Join-Path $tsk 'bindings\java\lib'
$caseUcoDir = Join-Path $tsk 'case-uco\java\dist'
New-Item -ItemType Directory -Force $distDir, $libDir, $caseUcoDir | Out-Null
Copy-Item $jarSource.FullName $distDir -Force
Copy-Item (Join-Path $ext "sleuthkit-caseuco-$version.jar") $caseUcoDir -Force
foreach ($pattern in 'sqlite-jdbc-*.jar', 'postgresql-*.jar', 'c3p0-*.jar', 'mchange-commons-java-*.jar', 'SparseBitSet-*.jar') {
    Get-ChildItem $ext -Filter $pattern | Copy-Item -Destination $libDir -Force
}
# Third party native libraries that the Autopsy build copies from TSK_HOME.
Get-ChildItem (Join-Path $modules 'lib\amd64') -Filter '*.dll' |
    Where-Object { $_.Name -ne 'libtsk_jni.dll' } |
    Copy-Item -Destination $releaseDir -Force

# --- 4. Compile the Java code and put it and the DLL in the jar --------------
$stage = Join-Path $Destination 'jar-patch'
if (Test-Path $stage) {
    Remove-Item -Recurse -Force $stage -Confirm:$false
}
$classes = Join-Path $stage 'classes'
New-Item -ItemType Directory -Force $classes | Out-Null

Write-Host 'Compiling the Sleuth Kit Java code...'
$javaSource = Join-Path $tsk 'bindings\java\src\org'
$sources = Get-ChildItem $javaSource -Recurse -Filter '*.java' |
    Where-Object { $_.FullName -notmatch '\\Examples\\' }
# The libraries the Java code uses, as shipped with the Autopsy release.
$classPath = Get-ChildItem $ext -Filter '*.jar' |
    Where-Object { $_.Name -notlike 'sleuthkit*' } |
    ForEach-Object { $_.FullName }
# javac reads long argument lists from a file; it needs forward slashes there.
$arguments = @('-nowarn', '-g', '-encoding', 'iso-8859-1', '--release', '17',
    '-cp', ('"' + (($classPath -join ';') -replace '\\', '/') + '"'),
    '-d', ('"' + ($classes -replace '\\', '/') + '"'))
$arguments += $sources | ForEach-Object { '"' + ($_.FullName -replace '\\', '/') + '"' }
$argumentFile = Join-Path $stage 'javac-arguments.txt'
[System.IO.File]::WriteAllLines($argumentFile, [string[]]$arguments)
Invoke-Checked 'javac' { & (Join-Path $JdkHome 'bin\javac.exe') "@$argumentFile" }

# The message files go in too: the jar of the release has those of the release
# only, and the classes fail to load without the newer messages.
$javaRoot = Split-Path $javaSource -Parent
Get-ChildItem $javaSource -Recurse -File |
    Where-Object { $_.Name -like '*.properties*' } |
    ForEach-Object {
        $target = Join-Path $classes $_.FullName.Substring($javaRoot.Length + 1)
        New-Item -ItemType Directory -Force (Split-Path $target -Parent) | Out-Null
        Copy-Item $_.FullName $target -Force
    }

foreach ($arch in 'amd64', 'x86_64') {
    $folder = Join-Path $stage "NATIVELIBS\$arch\win"
    New-Item -ItemType Directory -Force $folder | Out-Null
    Copy-Item $dll $folder -Force
}
$jar = Join-Path $distDir $jarSource.Name
Invoke-Checked 'jar update (classes)' {
    & (Join-Path $JdkHome 'bin\jar.exe') uf $jar -C $classes org
}
Invoke-Checked 'jar update' {
    & (Join-Path $JdkHome 'bin\jar.exe') uf $jar -C $stage 'NATIVELIBS/amd64/win/libtsk_jni.dll' -C $stage 'NATIVELIBS/x86_64/win/libtsk_jni.dll'
}

Write-Host ''
Write-Host "Done. TSK_HOME is ready: $tsk"
Write-Host 'To build Autopsy (from the repository root, with Apache Ant 1.10+ on the PATH):'
Write-Host "  `$env:JAVA_HOME = '$JdkHome'"
Write-Host "  `$env:TSK_HOME = '$tsk'"
Write-Host '  ant build        # or: ant build-zip'
