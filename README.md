# Autopsy, performance fork

A fork of [Autopsy](https://github.com/sleuthkit/autopsy), the digital forensics
platform, focused on speed: faster ingest, a more responsive interface and a
headless command line mode. It is built together with a
[patched Sleuth Kit](https://github.com/Override-6/sleuthkit/tree/perf/parallel-image-reads).

This is an independent fork, not an official Autopsy release. The upstream
documentation in [README.txt](README.txt) still applies unless stated here.

## Quick start (Windows x64)

Install once: [git](https://git-scm.com/), [Node.js](https://nodejs.org/) and
the Visual Studio C++ Build Tools:

```powershell
winget install --id Git.Git --exact
winget install --id OpenJS.NodeJS.LTS --exact
winget install --id Microsoft.VisualStudio.2022.BuildTools --exact --override "--wait --passive --add Microsoft.VisualStudio.Workload.VCTools --includeRecommended --add Microsoft.VisualStudio.ComponentGroup.VC.Tools.142.x86.x64"
```

Then, in a new terminal:

```powershell
git clone --depth 1 --branch perf/overhaul https://github.com/Override-6/autopsy.git
cd autopsy
powershell -ExecutionPolicy Bypass -File .\build.ps1
powershell -ExecutionPolicy Bypass -File .\run.ps1
```

`build.ps1` downloads a JDK 21 and Apache Ant if needed, builds the patched
Sleuth Kit, takes the remaining prebuilt libraries from the official Autopsy
release (about 1.25 GB download) and produces the application in `dist\`.
Downloads stay in `.build\`. Expect roughly 15 GB of free disk space to be
needed and a first build of 20 minutes or more.

Linux and macOS: the Java changes are not platform specific, but the build
scripts are Windows only and this fork has not been tested there.

## Headless mode

Run a complete analysis without a window:

```powershell
.\Tools\headless\autopsy-cli.cmd -AutopsyHome .\dist\autopsy-4.23.0 `
    --createCase --caseName=demo --caseBaseDir=C:\cases `
    --addDataSource --dataSourcePath=C:\images\disk.E01 `
    --runIngest
```

Progress is printed every 30 seconds, module run times are printed at the end,
and the exit code is 0 on success. Options are those of Autopsy's command line
ingest (`--runIngest[=PROFILE]`, `--generateReports[=PROFILE]`,
`--listAllDataSources`, `--listAllIngestProfiles`).

## What changed

**Ingest**
- Directories are expanded by feeder threads that scale with demand; per-job
  task counters replace queue scans and global locks.
- Data source level modules, and Recent Activity's extractors, run
  concurrently.
- Keyword search compiles patterns once, tokenizes each chunk once and creates
  results per file.
- Fewer database queries and repeated parses in several modules (central
  repository, encryption detection, file typing, text extraction, domain
  categorization).
- More file ingest threads by default.

**Sleuth Kit**
- Several threads can read and decompress the same E01 image at once.

**Interface**
- Fewer queries when browsing the tree, coalesced refreshes during ingest, a
  listener leak fixed, smaller default result pages.

**Fixes**
- Registry and shell bag times shifted by the local UTC offset; jump list
  accented characters and 1970 dates; several smaller bugs.

## Performance

Measured on one machine (Intel i7-13700H, 32 GB RAM) with one 26 GB NTFS disk
image in E01 format and default ingest modules, one run each. Treat the figures
as an indication rather than a benchmark suite.

| Complete headless run (new case, add image, ingest) | Time |
|---|---|
| Autopsy 4.23.1 (2 file ingest threads by default) | 63 min 45 s |
| This fork, first optimization stage (12 threads by default) | 31 min 32 s |

Both runs produced the same files, hashes, file types and artifact counts.

The first stage did not yet include the Sleuth Kit change, the concurrent data
source modules or the feeder threads; their effect on a full ingest has not been
measured yet. In a separate random read test on the same image, the patched
Sleuth Kit went from about 180 MB/s (whatever the number of threads) to about
700 MB/s with 12 threads, with identical data.

## Status

Experimental. The upstream unit tests have not been run against these changes.
Verify important results before relying on them.

## License

Autopsy is distributed under the Apache License 2.0
([LICENSE-2.0.txt](LICENSE-2.0.txt)); the Sleuth Kit has its own licenses, see
its repository.
