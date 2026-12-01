# Autopsy, performance fork

A fork of [Autopsy](https://github.com/sleuthkit/autopsy), the digital forensics
platform, focused on speed: faster ingest, a more responsive interface and a
headless command line mode. It is built together with a
[patched Sleuth Kit](https://github.com/Override-6/sleuthkit/tree/develop-4.1x).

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
git clone --depth 1 --branch develop https://github.com/Override-6/autopsy.git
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
`--listAllDataSources`, `--listAllIngestProfiles`). Without a report profile,
`--generateReports` saves a default one: an HTML report of all results.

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
- One file ingest thread per processor by default.
- The data source integrity check reads the image with several threads and
  computes its hashes in parallel: 49 s instead of 164 s on its own.
- Readers of the case database no longer wait for writers (SQLite write-ahead
  logging, for cases on local disks).
- On Windows, `build.ps1` makes Autopsy use the segment heap: ingest threads
  waited on each other in the classic one.
- Choosing the type of a data source no longer builds unused windows.
- Less waiting in the central repository and on settings lookups, and the
  archive extractor no longer searches the whole data source for the files it
  already extracted.

**Module interface**
- File ingest modules can report their findings instead of writing them
  (`AnalyzingFileIngestModule`); one thread merges and saves them in batches.
  Modules with the old interface still work. This did not change ingest time.
  See [the notes](docs/performance-fork.md#9-file-modules-report-their-findings).

**Sleuth Kit** (this fork needs it)
- Several threads can read and decompress the same E01 image at once, and
  reads go through a block cache.
- Adding an image to a case uses bulk inserts, a writer thread and larger
  transactions.
- Finding a file by name, which Recent Activity does often, uses an index.

How these problems were found, with measurements:
[docs/performance-fork.md](docs/performance-fork.md) and
[the Sleuth Kit's](https://github.com/Override-6/sleuthkit/blob/develop-4.1x/docs/performance-fork.md).

**Interface**
- Fewer queries when browsing the tree, coalesced refreshes during ingest, a
  listener leak fixed, smaller default result pages.

**Fixes**
- Registry and shell bag times shifted by the local UTC offset; jump list
  accented characters and 1970 dates; results that varied
  between runs (Brotli file types, interesting item names, which copy of a
  shortcut got a result); several smaller bugs.

## Performance

One headless run each (new case, add image, ingest with the default modules) on
one machine (Intel i7-13700H, 32 GB RAM, Windows 11) with one 27.4 GB NTFS disk
image in E01 format. Treat the figures as an indication rather than a benchmark
suite.

| Complete run | Time | Compared with 4.23.1 |
|---|---|---|
| Autopsy 4.23.1 (2 file ingest threads by default) | 63 min 45 s | |
| This fork, first optimization stage | 31 min 32 s | 2.0 times faster |
| This fork, current | **4 min 43 s** | **13.5 times faster** |

| Step | 4.23.1 | Current |
|---|---|---|
| Adding the image, with source type detection | 5 min 21 s | 48 s |
| Ingest | 56 min 41 s | 3 min 9 s |

The step times are from the run before the last change (section 12 of the notes), which
shortened ingest and the run. Another run of almost the same code, under worse
conditions, took 6 min 34 s.

The current run found the same numbers of files, hashes, typed, extracted and
carved files and central repository entries as 4.23.1, and the same type for
every file. The remaining differences between the two case databases, mostly
from bugs fixed here, are listed with step times and test conditions in
[docs/performance-fork.md](docs/performance-fork.md#7-a-complete-run).

## Status

Experimental. The upstream unit tests have not been run against these changes.
Verify important results before relying on them.

## License

Autopsy is distributed under the Apache License 2.0
([LICENSE-2.0.txt](LICENSE-2.0.txt)); the Sleuth Kit has its own licenses, see
its repository.
