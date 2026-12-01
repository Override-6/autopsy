# Building from source

Use `build.ps1` at the repository root; see the top level
[README.md](../../README.md).

`setup-tsk.ps1`, called by `build.ps1`, can also be run on its own to prepare a
`TSK_HOME` containing the patched Sleuth Kit
([Override-6/sleuthkit, branch `perf/parallel-image-reads`](https://github.com/Override-6/sleuthkit/tree/perf/parallel-image-reads)):

    .\Tools\build-from-source\setup-tsk.ps1 -Destination C:\build\tsk -JdkHome "C:\path\to\jdk-21"

    $env:JAVA_HOME = "C:\path\to\jdk-21"
    $env:TSK_HOME  = "C:\build\tsk\sleuthkit"
    ant build-zip

With the stock `sleuthkit` jar the fork still builds and runs, without the
concurrent image reads.
