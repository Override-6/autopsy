/*
 * Autopsy Forensic Browser
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.sleuthkit.autopsy.ingest;

import com.google.common.util.concurrent.Uninterruptibles;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import org.sleuthkit.autopsy.coreutils.Logger;

/**
 * Takes the files that leave the file ingest pipelines of a job and saves them
 * in batches on its own thread, so that the analysis threads do not wait for
 * the case database.
 *
 * A batch is saved when it has enough files or results, or after a short wait.
 * The queue is bounded: when saving falls behind, submit() blocks. The thread
 * starts when there is work and ends after being idle.
 */
final class FileResultsWriter {

    private static final Logger logger = Logger.getLogger(FileResultsWriter.class.getName());
    private static final int QUEUE_CAPACITY = 20000;
    private static final int MAX_FILES = 500;
    private static final int MAX_RESULTS = 100;
    // When many are waiting, as when the case database is busy with another
    // writer (the data source being added in streaming mode), a writer that
    // gets its turn saves much more at once, and so does not leave the file
    // threads waiting for the next turn.
    private static final int MAX_FILES_BACKLOG = 5000;
    private static final int MAX_RESULTS_BACKLOG = 5000;
    private static final long MAX_WAIT_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long IDLE_SECONDS = 10;

    /** Saves one batch. Throws if some of it could not be saved. */
    interface BatchSaver {

        void save(List<FileFindings> batch) throws Exception;
    }

    /** A file to save, or a request to report when all before it are saved. */
    private static final class Item {

        final FileFindings findings;
        final CountDownLatch saved;

        Item(FileFindings findings, CountDownLatch saved) {
            this.findings = findings;
            this.saved = saved;
        }
    }

    private final BlockingQueue<Item> queue = new LinkedBlockingQueue<>(QUEUE_CAPACITY);
    private final List<Exception> failures = new ArrayList<>();
    private final BatchSaver saver;
    private final String threadName;
    private Thread thread;

    FileResultsWriter(BatchSaver saver, String threadName) {
        this.saver = saver;
        this.threadName = threadName;
    }

    void submit(FileFindings findings) {
        put(new Item(findings, null));
    }

    /**
     * Waits until everything submitted before this call has been saved and
     * posted.
     */
    void flush() {
        CountDownLatch saved = new CountDownLatch(1);
        put(new Item(null, saved));
        Uninterruptibles.awaitUninterruptibly(saved);
    }

    /**
     * @return The failures since the last call.
     */
    synchronized List<Exception> takeFailures() {
        List<Exception> result = new ArrayList<>(failures);
        failures.clear();
        return result;
    }

    private void put(Item item) {
        startThread();
        Uninterruptibles.putUninterruptibly(queue, item);
        // The thread may have ended just before the item arrived.
        startThread();
    }

    private synchronized void startThread() {
        if (thread == null) {
            thread = new Thread(this::run, threadName);
            thread.setDaemon(true);
            thread.start();
        }
    }

    private synchronized boolean endThreadIfIdle() {
        if (queue.isEmpty()) {
            thread = null;
            return true;
        }
        return false;
    }

    private void run() {
        while (true) {
            Item item;
            try {
                item = queue.poll(IDLE_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                item = null;
            }
            if (item != null) {
                saveBatchStartingWith(item);
            } else if (endThreadIfIdle()) {
                return;
            }
        }
    }

    private void saveBatchStartingWith(Item first) {
        List<FileFindings> batch = new ArrayList<>();
        CountDownLatch flushRequest = null;
        int results = 0;
        boolean backlog = queue.size() >= MAX_FILES;
        int maxFiles = backlog ? MAX_FILES_BACKLOG : MAX_FILES;
        int maxResults = backlog ? MAX_RESULTS_BACKLOG : MAX_RESULTS;
        long deadline = System.nanoTime() + MAX_WAIT_NANOS;
        Item item = first;
        while (item != null) {
            if (item.findings == null) {
                flushRequest = item.saved;
                break;
            }
            batch.add(item.findings);
            results += item.findings.getArtifacts().size();
            if (batch.size() >= maxFiles || results >= maxResults) {
                break;
            }
            try {
                item = queue.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException ex) {
                item = null;
            }
        }
        try {
            if (!batch.isEmpty()) {
                saver.save(batch);
            }
        } catch (Throwable ex) { // This thread must survive and release waiters.
            logger.log(Level.SEVERE, String.format("Failed to save the findings of %d files", batch.size()), ex); //NON-NLS
            synchronized (this) {
                failures.add(ex instanceof Exception ? (Exception) ex : new RuntimeException(ex));
            }
        } finally {
            if (flushRequest != null) {
                flushRequest.countDown();
            }
        }
    }
}
