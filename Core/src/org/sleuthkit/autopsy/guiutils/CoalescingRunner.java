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
package org.sleuthkit.autopsy.guiutils;

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import org.sleuthkit.autopsy.coreutils.Logger;

/**
 * Runs a task at most once per delay interval no matter how many times it is
 * requested: the first request schedules the task to run after the delay, and
 * further requests made before it runs are coalesced into that run.
 *
 * This is intended for UI refreshes triggered by high frequency events (e.g.,
 * one CONTENT_CHANGED event per file added during ingest), which would
 * otherwise re-query the case database once per event on the thread that
 * delivers the events.
 */
public final class CoalescingRunner {

    private static final Logger logger = Logger.getLogger(CoalescingRunner.class.getName());
    private static final ScheduledThreadPoolExecutor EXECUTOR = new ScheduledThreadPoolExecutor(1,
            new ThreadFactoryBuilder().setNameFormat("coalesced-refresh-%d").setDaemon(true).build());

    private final Runnable task;
    private final long delayMillis;
    private final AtomicBoolean runPending = new AtomicBoolean(false);

    /**
     * Constructs a runner that runs a task at most once per delay interval.
     *
     * @param task        The task.
     * @param delayMillis The delay between a first request and the run, in
     *                    milliseconds.
     */
    public CoalescingRunner(Runnable task, long delayMillis) {
        this.task = task;
        this.delayMillis = delayMillis;
    }

    /**
     * Requests a run of the task. Returns immediately.
     */
    public void request() {
        if (runPending.compareAndSet(false, true)) {
            EXECUTOR.schedule(() -> {
                runPending.set(false);
                try {
                    task.run();
                } catch (RuntimeException ex) {
                    logger.log(Level.WARNING, "Error running coalesced task", ex); //NON-NLS
                }
            }, delayMillis, TimeUnit.MILLISECONDS);
        }
    }
}
