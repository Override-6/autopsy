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

import org.sleuthkit.autopsy.coreutils.ProgressText;
import org.sleuthkit.autopsy.progress.ProgressIndicator;
import org.sleuthkit.datamodel.DataSourceDeletionProgress;

/**
 * Shows the progress of the deletion of a data source in a progress indicator:
 * the stage, and for the files a percentage and the time that is left.
 */
final class DataSourceDeletionProgressDisplay implements DataSourceDeletionProgress {

    private final ProgressIndicator progressIndicator;
    private long filesStartNanos = 0;
    private boolean determinate = false;
    private int lastPercent = -1;

    /**
     * @param progressIndicator Shows the progress.
     */
    DataSourceDeletionProgressDisplay(ProgressIndicator progressIndicator) {
        this.progressIndicator = progressIndicator;
    }

    @Override
    public synchronized void update(Stage stage, long done, long total) {
        switch (stage) {
            case PREPARING:
                progressIndicator.progress("Preparing to remove the data source...");
                break;
            case TIMELINE:
                progressIndicator.progress("Removing the timeline events of the data source...");
                break;
            case FILES:
                updateFiles(done, total);
                break;
            case FINISHING:
                determinate = false;
                progressIndicator.switchToIndeterminate("Removing what is left of the data source...");
                break;
            default:
                break;
        }
    }

    private void updateFiles(long done, long total) {
        if (total <= 0 || total > Integer.MAX_VALUE) {
            progressIndicator.progress("Removing the files of the data source...");
            return;
        }
        if (!determinate) {
            determinate = true;
            filesStartNanos = System.nanoTime();
            progressIndicator.switchToDeterminate("Removing the files of the data source... 0%", 0, (int) total);
            return;
        }
        int percent = (int) (100 * done / total);
        if (percent == lastPercent && done < total) {
            return;
        }
        lastPercent = percent;
        double elapsed = (System.nanoTime() - filesStartNanos) / 1e9;
        progressIndicator.progress("Removing the files of the data source: " + ProgressText.state(done, total, false, "files", elapsed));
        progressIndicator.progress((int) done);
    }
}
