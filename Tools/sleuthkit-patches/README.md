# Sleuth Kit patches

Apply on top of the `sleuthkit-4.15.0` tag of https://github.com/sleuthkit/sleuthkit:

    git am <path to this folder>/*.patch

Then build `win32/tsk_jni/tsk_jni.vcxproj` (Release, x64) and replace
`NATIVELIBS/amd64/win/libtsk_jni.dll` and `NATIVELIBS/x86_64/win/libtsk_jni.dll`
inside `sleuthkit-4.15.0.jar` with the result.

- 0001: concurrent reads of E01 images (pool of libewf handles). In a random
  read test on a 26 GB image, throughput went from about 180 MB/s (any number
  of threads) to 725 MB/s with 12 threads, with identical data. Not yet
  measured in a full ingest.
