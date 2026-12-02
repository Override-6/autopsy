# Performance work in this fork: concurrency during ingest

This document records the problems that kept ingest from using the processor,
how they were found, what was changed and what was measured. Changes to the
Sleuth Kit (image reading and loading, the case database) are described in
[its own document](https://github.com/Override-6/sleuthkit/blob/develop-4.1x/docs/performance-fork.md).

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
seconds. Upstream is Autopsy 4.23.1 as released. The figures for this fork are
those of the run after section 15.

| Step | Upstream 4.23.1 | This fork |
|---|---|---|
| Starting, creating the case, exiting | 1:41 | 0:39 |
| Detecting the source type, adding the image | 5:21 | 0:50 |
| Starting ingest | 0:02 | 0:07 |
| Ingest | 56:41 | 2:33 |
| **Total** | **63:45** | **4:09** |

The first line of the table is calculated as the total minus the other lines.
The fork's run was on mains power, with a build that has the changed classes
placed into the release, and no report was generated (one took 2 s in an earlier
run). There is one run per version, so the run-to-run variation is not known;
runs of the same code on the same machine differed by a few seconds.

**Results compared with Autopsy 4.23.1.** The numbers of files, MD5 hashes,
files with a type, extracted files, carved files and Central Repository entries
are the same, and so is the MIME type of every file. The two case databases
were also compared record by record, leaving object IDs out. The differences:

| Difference | Cause |
|---|---|
| 4 jump list files have other names, and 4 more "associated object" results | Accented names are now read correctly, so they link to their files (fix) |
| Near 1970 access times are gone from recent document results | Shortcuts without a time no longer get one (fix) |
| 8 shell bag and 11 installed program results, and 19 timeline events, are exactly one hour later | Time zone fix; their other values are equal |
| 7 "encryption suspected" results have a score that differs by at most 0.000059 | Same files; most likely the fixed off by one in the entropy calculation |
| 1 recent document result is attached to another jump list's copy of the same shortcut | Only one result is kept for equal shortcuts; the files are now taken in path order |
| 96 thumbnail files have other times | They are given the time of the run, as before |
| One more report, and different object IDs in some descriptions | This run generated a report; IDs depend on the order of work |

The contents of the HTML report were not checked.

## 8. Results that depended on timing or chance

Comparing the case databases showed three results that could differ between
runs. All three are fixed.

- **Brotli files lost their type** in 10 of 20 cases. Recent Activity sets
  `application/x-brotli` on compressed browser cache files, while file type
  detection, holding a copy of the record read earlier, later saved "unknown"
  over it. The ingest pipeline saves in batches of up to 500 files, which makes
  that window long. The Sleuth Kit no longer lets `application/octet-stream`
  replace a type (see its document).
- **The name of an interesting item** could vary. The rules for remote
  management programs list `quickassist.exe` twice, under two names. The first
  matching rule names the result, but rules were kept in a hash map keyed by
  random identifiers. They now keep the order of the file. This also happens in
  upstream Autopsy. Settings that were saved earlier keep the order they have.
- **Which file got a recent document result** depended on the order in which
  the database returned files, since only the first of several equal shortcuts
  becomes a result. Recent Activity now sorts jump lists and shortcuts by path.

## 9. File modules report their findings

**Problem.** A file ingest module returned only a status. It changed a shared,
mutable file object and wrote results to the case database itself, from every
ingest thread. One module could save over what another had saved (the Brotli
types in section 8), and ingest threads waited for the database.

**Change.** A module that implements `AnalyzingFileIngestModule` gets a read
only `FileView` and reports to a `FileFindings`:

```java
public ProcessResult analyze(FileView file, FileFindings findings) {
    String type = detector.getMIMEType(file, findings);
    findings.addAnalysisResult(AnalysisResultDraft
            .builder(artifactType, score, moduleName, jobId)
            .attributes(attributes)
            .unlessExists(attributes)                   // optional
            .onSaved(artifact -> postMessage(artifact)) // optional
            .build());
    return ProcessResult.OK;
}
```

- Findings are applied to the file in one place, which holds the merge rules
  (an unknown type never replaces a known one).
- One writer thread per job saves them: a batch ends at 500 files, about 100
  artifacts or after a second. File properties go in one transaction and the
  artifacts in another; they are then posted, one call per module. If the
  artifact transaction fails, the artifacts are saved one at a time.
- A tier of the job does not end before the writer has caught up. Results
  posted while pipelines shut down would not be analyzed by later modules.
- Cancelling all jobs no longer holds the lock that posting results needs.
- Modules with the old interface work as before.

Hash lookup, file type identification, extension mismatch, interesting files,
central repository, embedded file extraction, encryption detection, picture
analysis (with its processors), keyword search, e-mail parsing, PhotoRec,
Scalpel, YARA, object detection and the GPX Python module use it. Some writes
need their outcome at once and stay direct: new files, e-mail messages with
their accounts and attachments, GPS tracks and routes, and the central
repository. The malware scan module keeps the old interface because it saves
results after files have left the pipeline.

**Limits.** The compiler does not enforce that a module leaves the file alone
(`FileView.getContent()` exists for libraries that need the object). Results
cannot be queried while their file is still being analyzed. There are no
batched lookups, and duplicates are still looked up one result at a time.

**Measured.** The design changes how results are saved, not how long ingest
takes: three complete runs without report generation took 5:43, 5:45 and 5:45,
against 5:47 before. The data source integrity check still takes nearly all of
ingest. In one recording, ingest threads waited 346 thread seconds in total for
room in the writer's queue, and 310 for the central repository to be written.

**Checked.** A test program checks the merge rules, saving to a real case
database and the writer thread (38 checks). A folder made to reach the module
paths (archives, encrypted and nested archives, photo metadata, GPS files, a
mailbox) gave the same 17 results before and after, apart from random thread
identifiers and object IDs. On the disk image, the case contents are the same
apart from thumbnail times, object IDs and the report. Keyword search, YARA,
object detection and Scalpel were compiled but not run, and the desktop
application and cancelling a running ingest were not tested.

## 10. Headless report generation without a profile

`--generateReports` failed on a new installation, which has no report profile.
When no profile is named and the default one is missing, a default profile is
now saved: an HTML report of all results. Checked in four cases: a new
installation, an existing profile (left unchanged), a missing named profile and
a damaged profile (both still errors, nothing overwritten). A failure inside a
report module is still only logged.

## 11. Where processor time goes

Measured on the disk image run with sampling by Java Flight Recorder and, in a
separate run, the CPU use of every process. Samples show where Java code runs;
they leave out much of the native work and are not seconds.

- The Autopsy process used about 2,160 CPU seconds, a third of the 20 logical
  processors.
- **File type detection: 72% of the Java samples,** nearly all of it Tika
  matching byte patterns. For a recognized file the matching runs twice, once
  on the content and again with the file name; the second pass is about a
  quarter of all Java samples.
- Interesting files rules: 13% of the Java samples, mostly regular
  expressions.
- Hashing the 34 GB of files with MD5 and SHA-256 costs about 74 CPU seconds
  at the speed measured on one thread (655 and 1,528 MB/s).
- The Java compiler reported 159 seconds of compiling; garbage collection used
  65 CPU seconds.
- Other processes: Windows Defender about 470 CPU seconds, the search indexer
  about 130, RegRipper about 120.

## 12. The integrity check read the image on one thread

**Problem.** After the other changes, the data source integrity check took
nearly all of ingest (about 246 s of 252 s). It reads the whole image, computes
the MD5 and SHA-1 hashes and compares them with those stored in the E01 file.
Run alone, with every other module off, it took 164 s and kept exactly one
processor busy, while the disk delivered only 60 to 90 MB/s. Computing the two
hashes takes about 58 s on one thread (655 and 1,650 MB/s), so the rest was
reading and decompressing the image, done one 32 KB chunk after another.

**Change.** The image is read in blocks of 1 MB (32 chunks) by several threads
at once, two to six depending on the processor count. Each hash type has a thread
of its own that takes the blocks in order, so MD5 and SHA-1 are computed at the
same time. At most four blocks per reader thread are in memory. Cancelling and
read errors stop all of the threads; the error message names the chunk as
before.

**Measured.** Alone: 164 s before, 49 s after, with the same hashes (they match
those stored in the image). In a complete run, ingest took 189 s instead of
246 s and the run 283 s (4:43) instead of 345 s. One run each. Case contents
are the same as before apart from thumbnail times, ID numbers and one object
of a type that appeared with the newer Sleuth Kit.

**Checked.** A test program compares the hashes with those of a single thread
for sizes around block boundaries, one to 16 readers, reads that finish in
random order, failing reads, cancelling and interrupts, and checks that no
threads are left over and that memory stays within the limit (22 checks).

**What is left.** Ingest now ends when the file analysis ends, not when the
integrity check ends.

## 13. Tika matched the same bytes twice

**Problem.** The file type detector asks Tika twice about a file whose type it
found in the content: once for the content alone and, if there is a type, once
with the file name as a hint. Both questions evaluated all of Tika's byte
patterns on the same bytes. In a recording, Tika's pattern matching was most of
the file type detection, which was 72% of the Java CPU samples, and the second
question about a quarter of all samples.

**Change.** In the chain of Tika's detectors, the one that evaluates the
patterns is replaced by a copy that remembers, for each thread, the answer for
the last bytes it was given. The copy follows the steps of `MimeTypes.detect()`
in Tika 3.0.0 (the class is final, so it cannot be overridden) and uses
reflection for the two package private methods that evaluate the patterns. If
that does not work, the standard Tika is used. The class is tied to Tika 3.0.0.
The detection itself, its rules and their order are unchanged.

**Checked.** Standard Tika and this one gave the same two answers for each of
30,000 files (programs, libraries, pictures, documents, archives; 71 types).
In a complete run, all 564,711 files that have a type got the same type as
before. On 10,000 of those files, with the order of the two alternating, the new
detection took 71% of the time.

**Measured.** The file type module's time, summed over threads, fell from 682 s
to 528 s. The run did not get shorter: 283 s before and 291 s after, one run
each, on a machine without other load. During about 140 s of ingest all
processors were above 85%, and that phase was no shorter. Why is not explained
yet. The last part of ingest was found to be the registry analysis of Recent
Activity (the next section).

## 14. The registry analysis ran one file after the other, and starved

**Problem.** After the changes before it, the last part of ingest to finish was
the Windows Registry Analyzer of Recent Activity, which took 180 to 195 s. It
ran RegRipper, an external program, on nine registry files one after the other
(two runs each for most: a short list of plugins and the full list). The SOFTWARE
file, the last but one, only started 50 s into ingest, and its full run, one
process that runs 153 plugins in turn, took 141 s. Alone on a quiet machine the
same run takes 67 s: while the ingest threads keep all processors busy, a single
process gets a fraction of one.

**Change.** The copy of each registry file and the RegRipper runs now start
together, the largest file first, up to four at a time (each file in a folder of
its own, since four files are called NTUSER.DAT). Parsing the output and creating
the results are unchanged: they run one file after the other, in the same order,
with the SAM file first because the others use what it tells about the users. The
RegRipper processes also run at the above normal priority class on Windows, set
with JNA on the process Java started; if that fails they run as before.

**Measured.** Complete run, same image, without report: 291 s before; 275 s with
the parallel start; 267 s with the higher priority too. The registry analysis took
193, 182 and 162 s. The case contents are the same each time (compared record by
record, ignoring thumbnail times and ID numbers).

**Tried and reverted.** RegRipper's full run for SOFTWARE is mostly two plugins
(`tasks` and `comautoapproval`, about 24 s each). The plugins of a profile were run
as separate processes, four at a time, and their output put together in the order
of the profile with the separator line RegRipper prints. On a quiet machine this took
43 s instead of 66 s, and in a complete run the registry analysis took 115 s instead
of 150 s. The text is the same as that of a profile run in one process, apart from
a plugin that prints a changing number in two places (two plain runs differ there
too). But the complete run was not shorter (266 s against 249 s, one run each): the
end of ingest was then set by the Chromium and Prefetch analyzers of Recent
Activity, which took 144 s each, 15 s more than before, while the 150 extra
processes took processor time from them. It was reverted. Recent Activity's three
longest extractors all take 130 to 150 s while the processors are busy, so shortening
one of them does not shorten ingest.

## 15. Two waits before ingest

**Where the run goes.** Of 267 s, about 100 s were before ingest: about 19 s for the
platform to load (mostly waiting for the disk, with the main thread using 2 to 3 s
of processor time), about 22 s to create the case, about 49 s to add the image,
and about 5 s to start the ingest modules.

**Solr.** Keyword search starts its Solr server in a background thread at start
up, and opening the case waits for it. The server is asked whether it is ready
every 5 s, so it could be found ready up to 5 s late. It is now asked every
second, for the same total of one minute.

**Image Gallery.** Opening a case also opened the Image Gallery database and
controller, which need the graphics system of the desktop application. Without it,
as in headless processing, this took about 3 s and failed with an error. The
controller was never registered then, so nothing used it. It is now only opened
with the desktop application. The Project VIC tag set that the service also makes
is still made in every case.

**Measured.** The case opens at 29 s instead of 41 s. The complete run took 249 s,
against 267 s. The case contents are the same, and the error is gone.

## 16. Keyword Search

Keyword search was turned off in the runs above. With it on, the same image (filter
"All Files and Directories", so without unallocated space) builds a Solr index of
about 25 GB. This is a different workload from the table in section 7, so its
figures are not comparable with it.

**Regular expressions.** The default lists (email address, URL, credit card number)
are Java regular expressions that the engine tries at every position of the
text. For a position inside a long word it reads to the end of the word and
back, so the time grows with the square of the length of the words. A match
always contains something cheap to find: an "@", "://" or "www.", or twelve
digits. The same compiled expression is now only run around those anchors
(`FastRegexSearch`), so it finds the same matches. On the text of the image,
email addresses were found 200 times faster, URLs 45 times and credit card numbers
15 times. The hits were compared with the old code on the same files (equal), and
the new code was compared with the old one on random and adversarial text.

**OCR.** The folder of OCR language packs was listed for every file, also for
files that are not images. It is now listed when it is needed.

**Sending to Solr.** Batches of documents are sent by four threads with a bounded
queue, and the file threads wait only when the queue is full. The run time did not
change measurably (14:16 and 14:03 in the two runs), because after these
changes the file threads and the senders wait for Solr.

**Not solved.** Solr is the limit: it uses about one processor while the file
threads wait for it, the processor use of the run averages 57 %, and closing the
case takes about 4 more minutes while Solr finishes merging segments. A run with
other merge settings (more segments per merge, 8 merge threads, no I/O throttle)
failed: Solr refused the documents after about 12 minutes and the index was empty,
so the settings were reverted and no figure is given for them.

**Base.** The upstream version was not run with keyword search on this image: it
would take hours and the disk space of the index. No comparison of times is
given for this workload.

## 17. File choosers took 12 seconds per click

**Symptom.** In the desktop application, the "Browse" buttons and every file
chooser were very slow to open and to move through: a click on a folder froze
the window for many seconds.

**Cause.** Thread dumps of the running application showed the event thread
waiting for the single "Swing-Shell" thread of the JDK, which was inside
`Win32ShellFolder2.getLinkLocation`. The JDK does that work only when a security
manager is installed, and the NetBeans platform installs one. With it, each time
a chooser changes folder, the chooser lists the Desktop and resolves every
shortcut on it, one call at a time, on the event thread. In a test program with
a security manager that allows everything, the same click took about 12,200 ms
with the standard chooser and 2 ms without the shell folders. The documented
`UIManager` key `FileChooser.useShellFolder` has no effect here; the JDK looks at
the client property of each chooser.

**Change.** `FastFileChooserUI` is installed once when the application starts
and is the factory of the user interface of all file choosers. It sets the
property on the chooser and then asks the JDK for the user interface of the look
and feel, so the dialog looks the same. The 40 or so places that make a
`JFileChooser` need no change, and neither do choosers that are made later.

**Cost.** The chooser does not show some virtual places of Windows (such as the
control panel) and the special icons of system folders. Real folders and files
are shown as before.

**Replacing jars needs one more step.** NetBeans keeps a cache of the classes
of the modules in `%LOCALAPPDATA%\autopsy\Cache\dev`. A jar that is replaced in
the installation is not noticed, and the application keeps running the old
classes. Delete `all-*.dat`, `package-attrs.dat`, `localeVariants` and the
`lastModified` folder there after changing a jar; the next start is slower once.

## 18. Jar files were opened again and again

A profile of the start of a run (Java Flight Recorder) showed about half of the
processor samples in `JarFile` and `ZipFile` code called from the NetBeans class
loader. It keeps at most 300 jar files open and closes the least used when it
needs another; the installation has 1,064 jars, so jars (some with many
thousands of entries) were closed and read again. `etc/autopsy.conf` now sets
`org.netbeans.JarClassLoader.limit_fd=2000`.

**Not measured.** The effect on the time to start has not been measured; the one
attempt was disturbed by a desktop session. The change only affects how long jar
files stay open.

## 19. Ingest while the data source is still being added

The desktop application starts ingest "in file streaming mode": the files that
have been added are analyzed while the rest are still being added to the case
database. The headless runs of this document add everything first. In one desktop
run of the same image the add took 2:40 (0:50 in the headless run) and the whole
run 6:20, more than the sum of the two steps done one after the other (about
3:23).

**Cause.** A SQLite case database has one writer at a time. The thread that adds
files wrote 10,000 files per transaction, and the thread that saves the results
of ingest saved at most 500 files per turn, from a queue of 2,000. The lock of
the case database is fair, so they took turns, ingest could save a small part of
what 20 threads produced, the file threads waited for a full queue, and the
processor was used by 3 cores of 20.

**Change.**
- The queue of the writer of the results holds 20,000 files and, when many are
  waiting, a turn saves up to 5,000 files.
- While files are added, the writer of the Sleuth Kit saves a batch in
  transactions of 2,000 files, instead of one of 10,000, when other threads wait
  for the case database
  ([Sleuth Kit document](https://github.com/Override-6/sleuthkit/blob/develop-4.1x/docs/performance-fork.md)).
  Without waiting threads nothing changes.

**Measured.** With a thread that asks for the lock of the case database all of
the time, the add took 49 to 59 s and the other thread got about 90 turns per
second with both the old and the new batch size, so that test shows no gain from
the smaller batches. The effect on a complete desktop run has **not** been
measured again.

## 20. Deleting a data source took hours

**Symptom.** Removing a data source of 714,000 files froze the application, with
a progress dialog that only shows a moving marker, for hours.

**Cause.** The delete is a single statement that deletes the data source object,
and SQLite follows the foreign keys with `ON DELETE CASCADE` one deleted row at a
time. The table of the events of the timeline (1.3 million rows) refers to the
descriptions of the events (335,000 rows) through a column that has no index of
its own (the only index that has it has it second). For each description that was
deleted, SQLite read the whole table of events: about 450 billion rows.

**Change.** In the Sleuth Kit ([document](https://github.com/Override-6/sleuthkit/blob/develop-4.1x/docs/performance-fork.md)):
the missing indexes of foreign keys are made for the time of the transaction,
and the data source is deleted in steps. `Case.deleteDataSource` shows the stage
and, for the files, a percentage and the time left.

| Way of deleting | Time |
|---|---|
| One statement, as before | not finished after 10 minutes (stopped) |
| One statement, with the temporary indexes | 162 s |
| In steps, with the temporary indexes | 73 to 78 s |

The case database that is left is the same, table by table, for the two ways
that finished, and passes the integrity check.

## 21. Progress bars that show real progress

- **Adding a data source.** The bar showed only a moving marker. The Sleuth Kit
  now reports the files that were added and a projection of how many there will
  be. The number of inodes of the file system is not that number (305,000 inodes
  gave 715,000 files, with alternate streams, system files and unallocated
  space), so the projection is the number of files per inode seen so far, for all
  of the inodes. In a run of 46 s the percentages were 14, 34, 48, 59, 68, 78, 91
  and 96, and the final projection was 4 % above the real number. The text shows
  the percentage, the counts and the time left.
- **Analyzing files.** The bar went to 1 % and then the analysis ended. In
  streaming mode its total was set once, to 0 while the number of files was not
  known, NetBeans ignores progress beyond the total ("Cannot process more work
  than scheduled" in the log), and the count of analyzed files was reset when the
  data source was received. The total now follows the work: the projection while
  files are being added, the exact count afterwards, and a total that grows when
  the work gets close to it. The estimate of the time left is the one of
  NetBeans, from the percentage and the time.
- **Deleting a data source.** See section 20.

A bar of the analysis of the data source can still stay at the same value for a
long time: Recent Activity counts finished extractors, each the same, and two of
them (the registry and Chromium) took 135 s and 61 s of 139 s in one run. Weights
per extractor have not been added.

## Known issues

- Module run times of data source modules that run at the same time can be
  listed under each other's names (seen for the integrity check).
- A failure inside a report module is only logged, so a headless run can still
  report success.
- The texts of the new progress displays (adding a data source, deleting one)
  are in English and are not in the resource bundles, so they are not
  translated.
- The effect of the changes of sections 18 and 19 on a complete desktop run has
  not been measured; the benchmark of section 7 is headless.
- The changes were tried in an installation whose jars were replaced by the
  compiled classes, with unit tests for the new classes
  (`ProgressTextTest`, `FileResultsWriterTest`, `FastFileChooserUITest`); a
  complete clean build of the project has not been part of that.

## 22. Findings of the analysis of a macOS image (December 2)

A 47 GB macOS (APFS) image with 1.05 million files, analyzed with the default
modules and with Keyword Search on, was used as the subject of a profile.
Results are in CPU use and CPU seconds, as the computer was on battery for a
part of the runs. The earlier 714,000 file Windows image took about 4 minutes
with Keyword Search off; the same macOS image with Keyword Search off ran at
about 3,100 files per second for the first 887,000 files, as fast. With
Keyword Search on it was about 640 files per second.

- **A module that cannot start no longer cancels the job.** The Cyber Triage
  malware scanner threw at start up without a license, which cancelled the
  whole ingest job and left the data source added with no analysis (only an
  error dialog). It now switches itself off and warns, as it does when no
  lookups remain.
- **HEIC/HEIF pictures are not converted to JPEG during the analysis.** The
  conversion was about a fifth of the CPU of the analysis of that image. The
  EXIF of the pictures is read from the HEIC file (same date, GPS, altitude,
  make and model on the 14 files with content that were compared; 0.18 s
  instead of 18 s for them). A JPEG is made, by a thread of its own and never
  by a user interface thread, when a viewer needs one (`HeicPreview`), and kept
  in the cache folder of the case. The derived JPEG files are no longer added
  to the case. Not tested in the interface yet.
- **Central Repository.** The threads that analyze files wrote the batches of
  correlation attributes themselves, and waited for the lock of the repository
  while one of them wrote. A thread of its own writes, in turns of 2,000
  instances sorted by value, releasing the repository between the turns.
- **Case database.** `FindingsSaver` saved up to 5,000 files and 5,000 results
  in one transaction; the analysis threads waited for the write lock during
  that. It saves 250 files or 100 results per transaction.
- **Keyword Search.** The language of the first chunk of each document was
  detected, and only Japanese is ever used; text without hiragana, katakana or
  han characters is no longer sent to the detector (same result on 3,010
  generated texts and 484 real files). The encoding of a text file was found
  twice, by the file type detector and by the text extractor; the last answer
  of a thread is kept.
- **Solr (not in this source tree).** With 20 threads sending documents, the
  update requests of Solr took 4 to 10 s and its threads waited in
  `IndexWriter.maybeMerge` while its merge threads were throttled. Turning the
  update log off, the merge IO throttle off, allowing more merges, and a 6 GB
  heap removed that wait in a run; the changes were made only in the copies of
  the configuration of the computer and are not committed, as they change the
  durability of the index (no transaction log) and need a decision.
- **Progress bar.** The text under the analysis bar is now `1,234/1,040,585
  files, about 4 min 12 s left` (the time left from the speed of the last
  seconds), and no longer the name of a file. Not tested in the interface yet.
- **Keyword Search is off by default** in the saved selection of the
  wizard of the computer; it can be run later with Run Ingest Modules.
- **Images view and Image tab.** Sorting reads the values once, up to 8
  thumbnail threads with the most recent request first, one progress handle;
  a new Image tab shows the picture of an image file. Not measured.

A profile taken with thread dumps changes what it measures: eight copies of the
capture script made the machine slow for a few minutes. Use Java Flight
Recorder, one capture at a time.
