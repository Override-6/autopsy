# Performance work in this fork: concurrency during ingest

This document records the problems that kept ingest from using the processor,
how they were found, what was changed and what was measured. Changes to the
Sleuth Kit (image reading and loading, the case database) are described in
[its own document](https://github.com/Override-6/sleuthkit/blob/perf/parallel-image-reads/docs/performance-fork.md).

All measurements come from **one machine** (Intel i7-13700H, 20 logical
processors, 32 GB RAM, Windows 11) and **one image** (a 27 GB Windows NTFS disk
in E01 format, about 715,000 files). Thread states come from periodic thread
dumps; the shares given are shares of those samples.

## 1. Threads waited on the Windows heap

**Symptom.** With the database no longer in the way, 20 file ingest threads were
busy according to Java thread dumps (`RUNNABLE`, reading file contents), yet
the processor was only half used. The processor time of each thread showed that
each one **ran only about 9% of the time**: about 2 processors for 20 threads.

**Reproduction.** A program reading 20,000 files (1.1 GB) of a case with the
Sleuth Kit alone showed that adding threads made reading slower:

| Threads | Throughput | Processors used |
|---|---|---|
| 1 | 171 MB/s | 1.1 |
| 4 | 534 MB/s | 4.3 |
| 20 | 278 MB/s | 7.0 |

**Cause.** Java tools cannot see waits in native code, so a Windows
performance trace was recorded (`xperf` with context switch call stacks, which
needs administrator rights). **82% of all thread switches were threads blocking
on the heap's critical section** (`RtlpEnterCriticalSectionContended`), 42% in
`RtlAllocateHeap` and 40% in `RtlFreeHeap`; at least 36% went through
`libewf.dll`. Reading compressed image data allocates and frees buffers of tens
of kilobytes all the time, and the classic Windows heap serializes those.

**Change.** `build.ps1` adds the `heapType: SegmentHeap` setting to the
manifest of `autopsy64.exe`, the process the Java virtual machine runs in
(`Tools/build-from-source/set-segment-heap.ps1`). The segment heap, available
since Windows 10 2004, is Microsoft's newer allocator. Older Windows versions
ignore the setting.

**Measured** with the same program, run with a copy of `java.exe` with and
without the setting, two alternating rounds, identical data checksums:

| Threads | Classic heap | Segment heap |
|---|---|---|
| 4 | 455 and 473 MB/s | 479 and 485 MB/s |
| 20 | 370 and 390 MB/s, about 9 processors | **922 and 930 MB/s, about 15.5 processors** |

(The laptop's power source during these runs is not certain; the two heaps
were measured alternately, so the comparison between them holds.)

**Scope and limits.**

- It applies to a distribution built with `build.ps1`. The `.zip` that
  `ant build-zip` writes, and other ways of packaging, are not changed.
- It changes the allocator of the whole Autopsy process. Its effect on memory
  use was not measured.
- The Linux and macOS builds are not concerned.

**If you see something similar.** Many busy looking threads and an idle
processor: compare each thread's `cpu=` value between two `jstack` dumps. If
threads in native methods run only a small part of the time, record a trace with
context switch stacks and look at what they block on.

## 2. Readers of the case database waited for writers

**Symptom.** Of 16 file ingest threads, usually 1 or 2 worked while hundreds of
tasks waited. The threads that expand directories were all waiting for the case
database read lock.

**Cause.** One read/write lock guards an SQLite case database, and it is *fair*:
when a writer waits, new readers queue behind it. Data source modules, running
at the same time in this fork, ran long file searches and saved results one
transaction at a time, so quick reads waited for slow searches. Running those
modules concurrently most likely made this worse.

**Change** (in the Sleuth Kit). Case databases on local disks use SQLite's
write-ahead logging; readers no longer wait for writers, which still take
turns. See the Sleuth Kit document for the safety work this needed.

**Observed.** Early in ingest, the old build had analyzed 1,820 files after
4 min 10 s; with this change, 11,058 files after 38 s. These are early
snapshots of two different builds, not complete runs.

## 3. Smaller waits

- **Directory expansion** asked for all children of a directory, which also
  queries its artifacts and analysis results. It now asks for files only.
- **Settings lookups.** `ModuleSettings.getConfigSetting` read and parsed a
  properties file under a global lock, once or more per file for the Central
  Repository setting. The parsed file is now kept, and checked for changes at
  most once a second, so a change made outside Autopsy can take that long to
  be seen.
- **Central Repository.** Once its batch of pending entries was full, every
  ingest thread queued to write it, and the rows were written without a
  transaction. One thread writes a batch now, in one transaction, while the
  others go on (up to ten batches may be pending). Cached cases, data sources
  and entry types no longer take the database lock.
- **Searches of other programs' databases.** Finding SQLite files in a data
  source no longer makes SQLite use the data source index (see "Finding files
  by name" in the Sleuth Kit document).

## 4. Data source type detection took 37 s

Choosing a data source processor creates every processor, and their
constructors built the "Add Data Source" panels, including a `JFileChooser`,
even in headless runs. A thread dump showed the time going into Windows shell
folder lookups. Panels are now created when first needed; detection took 0.4 s
instead of 37 s. A small standalone program that only creates the processors did
not reproduce the long delay, so what makes it so slow in the full application
is not known. This change is also proposed upstream:
[sleuthkit/autopsy#8044](https://github.com/sleuthkit/autopsy/pull/8044).

## 5. All processors are used by default

The default number of file ingest threads is now the number of logical
processors (it was 2 upstream, then at most 12 in this fork), the settings
panel offers up to that number, and the Sleuth Kit opens up to 64 image readers
instead of 16.

## 6. The archive extractor stalled ingest

**Symptom.** In one run, ingest stayed at about 38,000 files for several
minutes. In three thread dumps, 59 of 60 file thread samples were in the same
query.

**Cause.** When an archive already has extracted files, the extractor looks
them up. It searched by parent path, starting from the data source, which goes
through the file records of the whole data source. It happens when an archive
is processed a second time. Why that happened during that run is not
confirmed: the likely explanation is that files which Recent Activity extracts
from browser caches were scheduled both by it and by the directory walk, which
faster Recent Activity made possible.

**Change.** The extractor follows the archive's own descendants. On the running
test case, one old lookup took about 70 s from a separate database client, and
following the descendants about 1 s (both while ingest competed for the disk).
The next complete run did not stall. Processing a file twice is not addressed.

## 7. A complete run

One headless run each: new case, add the image, ingest with the default
modules. The disk image is E01, 27.4 GB, 734,312 files. Times are minutes and
seconds.

| Step | Autopsy 4.23.1 | First stage of this fork | Current |
|---|---|---|---|
| Starting, creating the case, exiting | 1:41 | 0:46 | 0:57 |
| Detecting the source type, adding the image | 5:21 | 3:36 | 0:48 |
| Starting ingest | 0:02 | 0:05 | 0:08 |
| Ingest | 56:41 | 27:05 | 4:42 |
| **Total** | **63:45** | **31:32** | **6:34** |

Within ingest, Recent Activity finished after 26:10, 17:13 and 3:25. The data
source integrity check, which took 4:41 in the current run, finished last, so
it now determines how long ingest takes. Generating the HTML report took 3
more seconds in the current run; the others did not generate one.

Conditions: the first line of the table is calculated as the total minus the
other lines, and rounding can make lines differ by a second. For the current run,
the laptop was on mains power with a low battery, its power plan limited the
processor to 99%, and thread dumps and some development ran alongside. The
conditions of the older runs were not recorded. The current build was a local
one, with the changed classes placed into an existing distribution.

**Results compared with Autopsy 4.23.1.** The numbers of files, MD5 hashes,
files with a type, extracted files, carved files and Central Repository entries
are the same. Differences:

- Four extracted jump list files now have their accented names right, 13 near
  1970 access dates are gone, and 4 more "associated object" results link to
  the pages whose names are now right. These come from fixes in this fork.
- **A defect:** 10 of 20 files in the Edge cache that should have the type
  `application/x-brotli` have `application/octet-stream`. See below.

## Known issues

- **Brotli files can lose their type.** Recent Activity sets
  `application/x-brotli` on compressed browser cache files. File type detection
  then appears to overwrite it with `application/octet-stream` when both work
  on the file at about the same time (inferred from the code, the order was not
  observed).
- **`--generateReports` needs a report profile** named `CommandLineIngest`
  (or the one named in the option), which is made in the desktop application's
  Options panel. A new installation has none.
