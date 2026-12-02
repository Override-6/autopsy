/*
 * Autopsy Forensic Browser
 *
 * Copyright 2026 Basis Technology Corp.
 * Contact: carrier <at> sleuthkit <dot> org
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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

/**
 * Tests the writer of the results of the analysis of files: that everything
 * that is given to it is saved, in order, in batches, that it saves more at once
 * when many are waiting, and that a failure does not stop it.
 */
public class FileResultsWriterTest {

    private static List<FileFindings> findings(int count) {
        List<FileFindings> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add(new FileFindings(null));
        }
        return list;
    }

    @Test
    public void everythingIsSavedInOrder() {
        List<FileFindings> saved = Collections.synchronizedList(new ArrayList<>());
        FileResultsWriter writer = new FileResultsWriter(saved::addAll, "test-writer");
        List<FileFindings> given = findings(3_000);
        given.forEach(writer::submit);
        writer.flush();
        assertEquals(given.size(), saved.size());
        for (int i = 0; i < given.size(); i++) {
            assertSame("in order, at " + i, given.get(i), saved.get(i));
        }
        assertTrue(writer.takeFailures().isEmpty());
    }

    @Test
    public void aFlushWaitsForTheItemsBeforeIt() {
        List<FileFindings> saved = Collections.synchronizedList(new ArrayList<>());
        FileResultsWriter writer = new FileResultsWriter(batch -> {
            try {
                Thread.sleep(20);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            saved.addAll(batch);
        }, "test-writer");
        findings(1_200).forEach(writer::submit);
        writer.flush();
        assertEquals(1_200, saved.size());
    }

    @Test
    public void aBatchIsSmallWhenFewAreWaitingAndLargerWhenManyAre() throws Exception {
        List<Integer> sizes = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch firstBatchStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FileResultsWriter writer = new FileResultsWriter(batch -> {
            if (sizes.isEmpty()) {
                sizes.add(batch.size());
                firstBatchStarted.countDown();
                try {
                    // The database is busy with another writer: the others pile up.
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            } else {
                sizes.add(batch.size());
            }
        }, "test-writer");

        findings(1).forEach(writer::submit);
        assertTrue(firstBatchStarted.await(30, TimeUnit.SECONDS));
        // The queue holds many more than the size of a batch when there is no backlog.
        findings(15_000).forEach(writer::submit);
        release.countDown();
        writer.flush();

        int total = 0;
        int largest = 0;
        for (int size : sizes) {
            total += size;
            largest = Math.max(largest, size);
        }
        assertEquals(15_001, total);
        assertTrue("a batch of a backlog is larger than 500: " + sizes, largest > 500);
        assertTrue("and at most 5,000: " + sizes, largest <= 5_000);
    }

    @Test
    public void aFailureIsReportedAndTheWriterGoesOn() {
        List<FileFindings> saved = Collections.synchronizedList(new ArrayList<>());
        boolean[] failed = {false};
        FileResultsWriter writer = new FileResultsWriter(batch -> {
            if (!failed[0]) {
                failed[0] = true;
                throw new IllegalStateException("the first batch fails");
            }
            saved.addAll(batch);
        }, "test-writer");

        findings(10).forEach(writer::submit);
        writer.flush();
        findings(10).forEach(writer::submit);
        writer.flush();

        assertEquals("what was given after the failure is saved", 10, saved.size());
        assertEquals(1, writer.takeFailures().size());
        assertTrue("the failures are taken", writer.takeFailures().isEmpty());
    }
}
