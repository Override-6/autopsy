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

To update an existing build, close Autopsy, then:

```powershell
git pull
powershell -ExecutionPolicy Bypass -File .\build.ps1 -RebuildSleuthKit
```

`-RebuildSleuthKit` also fetches the latest patched Sleuth Kit. Without it, the
one prepared by the first build is used again.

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

## How the Sleuth Kit fork is used

`build.ps1` runs
[`Tools\build-from-source\setup-tsk.ps1`](Tools/build-from-source/setup-tsk.ps1),
which:

1. clones [Override-6/sleuthkit](https://github.com/Override-6/sleuthkit/tree/develop-4.1x),
   branch `develop-4.1x`, into `.build\tsk\sleuthkit`;
2. builds its native library, `libtsk_jni.dll`;
3. takes `sleuthkit-4.15.0.jar` and the third party libraries from the official
   Autopsy 4.23.1 release;
4. compiles the fork's Java code and puts it, with the new DLL, into that jar.

The Autopsy build then uses the folder as `TSK_HOME`. It is the tip of that
branch at the time of the build: there is no submodule or pinned commit.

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
- The registry analysis of Recent Activity starts all of its RegRipper runs
  together, at a slightly higher priority.
- Opening a case waits less for the Solr server, and does not open Image
  Gallery's database without the desktop application.
- The file type detector asks Tika about a file's byte patterns once, not twice
  (same types, less processor time).
- Keyword search runs the default regular expressions only where a match can
  start, and sends documents to Solr on separate threads. Solr remains the
  limit, so the run time of the test did not change measurably.
- HEIC/HEIF pictures are converted to JPEG when a viewer needs one, not during
  ingest. The JPEG copies are no longer added to the case as derived files.
- Central repository entries are written by a thread of their own, and results
  are saved in smaller transactions.
- PhotoRec no longer waits 2 s every time it starts.
- A malware scanner without a license switches itself off instead of cancelling
  the whole ingest job.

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
- Files of APFS (macOS) images are read by several threads instead of one:
  about twice as fast in a read test. A complete analysis was not compared.
- Deleting a data source of 714,000 files takes about 75 s; it was not finished
  after 10 minutes before.

How these problems were found, with measurements:
[docs/performance-fork.md](docs/performance-fork.md) and
[the Sleuth Kit's](https://github.com/Override-6/sleuthkit/blob/develop-4.1x/docs/performance-fork.md).

**Interface**
- Fewer queries when browsing the tree, coalesced refreshes during ingest, a
  listener leak fixed, smaller default result pages.
- File choosers on Windows no longer freeze the window for seconds. In exchange,
  they do not show virtual places such as the control panel.
- Progress bars for adding, analyzing and deleting show how far the work is.
- An Image tab shows the picture of an image file.

**Fixes**
- Registry and shell bag times shifted by the local UTC offset; jump list
  accented characters and 1970 dates; results that varied
  between runs (Brotli file types, interesting item names, which copy of a
  shortcut got a result); several smaller bugs.

## Performance

One headless run each (new case, add image, ingest with the default modules) on
one machine (Intel i7-13700H, 32 GB RAM, Windows 11) with one 27.4 GB NTFS disk
image in E01 format. Upstream is Autopsy 4.23.1 as released. Treat the figures as
an indication rather than a benchmark suite.

![Upstream Autopsy 4.23.1 and this fork on the same image](docs/images/benchmark.png)

| Step | Upstream 4.23.1 | This fork | Speed-up |
|---|---|---|---|
| Startup, case creation and exit | 1:41 | 0:39 | 2.6 times |
| Source type detection and adding the image | 5:21 | 0:50 | 6.4 times |
| Starting ingest | 0:02 | 0:07 | slower |
| Ingest | 56:41 | 2:33 | 22 times |
| **Total, without reports** | **63:45** | **4:09** | **15 times** |

Both found the same numbers of files, hashes, typed, extracted and carved files
and central repository entries, and the same type for every file. The remaining
differences between the two case databases, mostly from bugs fixed here, are
listed in [docs/performance-fork.md](docs/performance-fork.md#7-a-complete-run).
There is one run per version, so the run-to-run variation is not known, and the
fork was measured with a build that has the changed classes placed in the
release, not a clean build.

## Status

Experimental. The upstream unit tests have not been run against these changes.
The table above dates from before the latest changes and covers an NTFS image,
without keyword search. Verify important results before relying on them.

## License

Autopsy is distributed under the Apache License 2.0
([LICENSE-2.0.txt](LICENSE-2.0.txt)); the Sleuth Kit has its own licenses, see
its repository.
