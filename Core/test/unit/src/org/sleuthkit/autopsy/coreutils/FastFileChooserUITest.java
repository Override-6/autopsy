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

import java.awt.GraphicsEnvironment;
import javax.swing.JFileChooser;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests that the file choosers do not use Windows shell folders once the
 * factory of their user interface is installed, and that a chooser that says
 * otherwise is left as it is.
 */
public class FastFileChooserUITest {

    private static final String PROPERTY = "FileChooser.useShellFolder";

    @Before
    public void setUp() throws Exception {
        Assume.assumeFalse("File choosers need a display", GraphicsEnvironment.isHeadless());
        Assume.assumeTrue("The look and feel is the Windows one", System.getProperty("os.name", "").startsWith("Windows"));
        UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        FastFileChooserUI.install();
    }

    private static JFileChooser newChooser() throws Exception {
        JFileChooser[] chooser = new JFileChooser[1];
        SwingUtilities.invokeAndWait(() -> chooser[0] = new JFileChooser());
        return chooser[0];
    }

    @Test
    public void aNewChooserDoesNotUseShellFolders() throws Exception {
        JFileChooser chooser = newChooser();
        assertEquals(Boolean.FALSE, chooser.getClientProperty(PROPERTY));
    }

    @Test
    public void theChooserKeepsTheUserInterfaceOfTheLookAndFeel() throws Exception {
        JFileChooser chooser = newChooser();
        assertNotNull(chooser.getUI());
        assertEquals("com.sun.java.swing.plaf.windows.WindowsFileChooserUI", chooser.getUI().getClass().getName());
    }

    @Test
    public void aChooserThatSaysOtherwiseIsLeftAsItIs() throws Exception {
        JFileChooser chooser = newChooser();
        chooser.putClientProperty(PROPERTY, Boolean.TRUE);
        FastFileChooserUI.createUI(chooser);
        assertEquals(Boolean.TRUE, chooser.getClientProperty(PROPERTY));
    }

    @Test
    public void installingTwiceIsHarmless() throws Exception {
        FastFileChooserUI.install();
        FastFileChooserUI.install();
        assertEquals(Boolean.FALSE, newChooser().getClientProperty(PROPERTY));
    }
}
