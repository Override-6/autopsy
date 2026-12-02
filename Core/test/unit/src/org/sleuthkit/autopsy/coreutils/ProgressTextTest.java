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

import java.util.Locale;
import java.util.Optional;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests the text of the progress of a task.
 */
public class ProgressTextTest {

    private Locale locale;

    @Before
    public void setUp() {
        locale = Locale.getDefault();
        Locale.setDefault(Locale.US);
    }

    @After
    public void tearDown() {
        Locale.setDefault(locale);
    }

    @Test
    public void remainingTimeFollowsTheSpeedSoFar() {
        // Half of the work in 10 s: 10 s more.
        assertEquals(Optional.of(10L), ProgressText.remainingSeconds(500, 1000, 10));
        // A quarter in 30 s: 90 s more.
        assertEquals(Optional.of(90L), ProgressText.remainingSeconds(250, 1000, 30));
    }

    @Test
    public void remainingTimeIsNotGivenWhenItCannotBeTold() {
        assertFalse(ProgressText.remainingSeconds(0, 1000, 60).isPresent());
        assertFalse(ProgressText.remainingSeconds(1000, 1000, 60).isPresent());
        assertFalse(ProgressText.remainingSeconds(1200, 1000, 60).isPresent());
        assertFalse("too soon to know the speed", ProgressText.remainingSeconds(10, 1000, 1).isPresent());
        assertFalse("the total is not known", ProgressText.remainingSeconds(10, 0, 60).isPresent());
    }

    @Test
    public void durationsAreShownInTheLargestUnits() {
        assertEquals("0 s", ProgressText.duration(0));
        assertEquals("45 s", ProgressText.duration(45));
        assertEquals("1 min 0 s", ProgressText.duration(60));
        assertEquals("3 min 20 s", ProgressText.duration(200));
        assertEquals("59 min 59 s", ProgressText.duration(3599));
        assertEquals("2 h 5 min", ProgressText.duration(7500));
    }

    @Test
    public void stateShowsPercentageCountsAndTimeLeft() {
        String text = ProgressText.state(350_000, 714_721, false, "files", 40);
        assertEquals("48% (350,000 of 714,721 files), 42 s left", text);
    }

    @Test
    public void anEstimateIsSaidToBeOne() {
        String text = ProgressText.state(250_000, 1_000_000, true, "files", 30);
        assertEquals("25% (250,000 of about 1,000,000 files), about 1 min 30 s left", text);
    }

    @Test
    public void thePercentageDoesNotReach100BeforeTheEnd() {
        String text = ProgressText.state(999_999, 1_000_000, false, "files", 100);
        assertTrue(text, text.startsWith("99% "));
    }

    @Test
    public void whenTheWorkGoesOverTheEstimateTheTotalIsTheWork() {
        String text = ProgressText.state(1_200, 1_000, true, "files", 60);
        assertEquals("99% (1,200 of about 1,200 files)", text);
    }

    @Test
    public void withoutATotalOnlyTheCountIsShown() {
        assertEquals("(1,234 files)", ProgressText.state(1_234, 0, true, "files", 60));
    }
}
