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
package org.sleuthkit.autopsy.casemodule;

import java.util.List;
import org.sleuthkit.autopsy.corecomponentinterfaces.DataSourceProcessorProgressMonitor;
import org.sleuthkit.autopsy.coreutils.ProgressText;
import org.sleuthkit.datamodel.AddDataSourceCallbacks;

/**
 * Passes the files that are added to the case database on to the callbacks that
 * were given, and shows how far the adding is: the progress bar of the data
 * source processor gets a percentage, and the text a description of the state
 * with the time that is left.
 *
 * The number of files is not known before they are added, so the total is an
 * estimate that the Sleuth Kit makes from the inodes of the file systems. The
 * percentage does not go over 99 before the end.
 */
final class AddImageProgressCallbacks implements AddDataSourceCallbacks {

    private static final long MIN_NANOS_BETWEEN_UPDATES = 250_000_000L;

    private final AddDataSourceCallbacks delegate;
    private final DataSourceProcessorProgressMonitor progressMonitor;
    private final long startNanos = System.nanoTime();
    private volatile String summary = null;
    private long lastUpdateNanos = 0;
    private boolean determinate = false;

    /**
     * @param delegate        The callbacks that get the files.
     * @param progressMonitor Shows the progress.
     */
    AddImageProgressCallbacks(AddDataSourceCallbacks delegate, DataSourceProcessorProgressMonitor progressMonitor) {
        this.delegate = delegate;
        this.progressMonitor = progressMonitor;
    }

    @Override
    public void onFilesAdded(List<Long> fileObjectIds) {
        delegate.onFilesAdded(fileObjectIds);
    }

    @Override
    public synchronized void onProgress(long filesAdded, long estimatedFiles) {
        delegate.onProgress(filesAdded, estimatedFiles);
        long now = System.nanoTime();
        if (estimatedFiles <= 0 || now - lastUpdateNanos < MIN_NANOS_BETWEEN_UPDATES) {
            return;
        }
        lastUpdateNanos = now;
        if (!determinate) {
            determinate = true;
            progressMonitor.setIndeterminate(false);
        }
        progressMonitor.setProgress((int) Math.min(99, 100 * filesAdded / estimatedFiles));
        summary = ProgressText.state(filesAdded, estimatedFiles, true, "files", (now - startNanos) / 1e9);
    }

    /**
     * @return The description of the state of the adding, or null if it is not
     *         known yet.
     */
    String getSummary() {
        return summary;
    }
}
