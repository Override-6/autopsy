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
package org.sleuthkit.autopsy.coreutils;

import java.util.Optional;

/**
 * Makes the text of the progress of a task: how much is done, and about how
 * long it will take to do the rest, estimated from how fast the work went so
 * far.
 */
public final class ProgressText {

    private ProgressText() {
    }

    /**
     * Estimates how long the rest of the work takes, from the speed of the
     * work so far.
     *
     * @param done           The amount of work done, more than 0.
     * @param total          The amount of work to do, more than done.
     * @param elapsedSeconds The time since the work started.
     *
     * @return The remaining time in seconds, or empty if it cannot be told yet:
     *         not enough is done to know the speed, or the work is not known to
     *         be going to take longer.
     */
    public static Optional<Long> remainingSeconds(long done, long total, double elapsedSeconds) {
        if (done <= 0 || total <= done || elapsedSeconds < 3) {
            return Optional.empty();
        }
        double speed = done / elapsedSeconds;
        return Optional.of(Math.round((total - done) / speed));
    }

    /**
     * Formats a time in seconds, as "45 s", "3 min 20 s" or "2 h 5 min".
     *
     * @param seconds The time.
     *
     * @return The text.
     */
    public static String duration(long seconds) {
        if (seconds < 60) {
            return seconds + " s";
        }
        long minutes = seconds / 60;
        if (minutes < 60) {
            return minutes + " min " + (seconds % 60) + " s";
        }
        return (minutes / 60) + " h " + (minutes % 60) + " min";
    }

    /**
     * Makes the text of the state of a task, such as "49% (350,000 of about
     * 714,000 files), about 1 min 20 s left".
     *
     * @param done           The amount of work done.
     * @param total          The amount of work to do, or an estimate of it.
     * @param estimate       True if the total is an estimate.
     * @param unit           What is counted, such as "files".
     * @param elapsedSeconds The time since the work started.
     *
     * @return The text.
     */
    public static String state(long done, long total, boolean estimate, String unit, double elapsedSeconds) {
        StringBuilder text = new StringBuilder();
        if (total > 0) {
            int percent = (int) Math.min(99, 100 * done / total);
            text.append(percent).append("% (");
        } else {
            text.append("(");
        }
        text.append(String.format("%,d", done));
        if (total > 0) {
            text.append(" of ").append(estimate ? "about " : "").append(String.format("%,d", Math.max(total, done)));
        }
        text.append(' ').append(unit).append(')');
        remainingSeconds(done, total, elapsedSeconds).ifPresent(s -> text.append(", ").append(estimate ? "about " : "").append(duration(s)).append(" left"));
        return text.toString();
    }
}
