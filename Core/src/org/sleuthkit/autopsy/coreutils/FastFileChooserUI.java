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

import java.util.logging.Level;
import javax.swing.JComponent;
import javax.swing.UIDefaults;
import javax.swing.UIManager;
import javax.swing.plaf.ComponentUI;
import javax.swing.plaf.basic.BasicFileChooserUI;

/**
 * Makes every file chooser of the application fast on Windows.
 *
 * On Windows, the file chooser lists folders through Windows shell folders,
 * and every call goes through one single shell thread. When a security manager
 * is installed, as it is in a NetBeans application, the JDK also resolves every
 * shortcut of the Desktop, one call at a time, each time the folder of the
 * chooser changes, and this runs on the event thread. A chooser then took about
 * 12 s for a click on a folder and the window did not respond meanwhile. The
 * same chooser told not to use shell folders ("FileChooser.useShellFolder"
 * client property of the chooser) takes 2 ms. It then shows the same folders;
 * what it leaves out are some virtual shell places (such as the control panel)
 * and the icons and names that the shell gives to special folders.
 *
 * The property can only be set on each chooser, so this is installed as the
 * factory of the user interface of all choosers: it sets the property and then
 * lets the JDK make its own user interface for the look and feel in use. The
 * look and feel is looked up when a chooser is made, so it does not matter if
 * this is installed before or after the look and feel is set. Choosers that
 * already set the property themselves are left as they are.
 */
public final class FastFileChooserUI {

    private static final Logger logger = Logger.getLogger(FastFileChooserUI.class.getName());
    private static final String UI_KEY = "FileChooserUI"; //NON-NLS
    private static final String SHELL_PROPERTY = "FileChooser.useShellFolder"; //NON-NLS

    private static boolean reported = false;

    private FastFileChooserUI() {
    }

    /**
     * Installs this for all file choosers made after the call. Safe to call
     * more than once. It has an effect only where a chooser has a Windows or
     * Metal user interface; on other systems the property is ignored.
     */
    public static synchronized void install() {
        try {
            // The table is asked for the class by its name first, so that
            // this class is found whatever class loader the table uses.
            UIManager.put(FastFileChooserUI.class.getName(), FastFileChooserUI.class);
            UIManager.put(UI_KEY, FastFileChooserUI.class.getName());
            logger.log(Level.INFO, "File choosers do not use Windows shell folders"); //NON-NLS
        } catch (RuntimeException ex) {
            logger.log(Level.WARNING, "Could not make the file choosers faster", ex); //NON-NLS
        }
    }

    /**
     * Called by Swing to make the user interface of a file chooser.
     *
     * @param component The file chooser.
     *
     * @return The user interface of the look and feel.
     */
    public static ComponentUI createUI(JComponent component) {
        if (component.getClientProperty(SHELL_PROPERTY) == null) {
            component.putClientProperty(SHELL_PROPERTY, Boolean.FALSE);
        }
        Object lookAndFeelUI = UIManager.getLookAndFeelDefaults().get(UI_KEY);
        reportOnce(lookAndFeelUI);
        if (lookAndFeelUI instanceof String) {
            // A table of its own makes the JDK, which can reach the class, build it.
            UIDefaults defaults = new UIDefaults();
            defaults.put(UI_KEY, lookAndFeelUI);
            return defaults.getUI(component);
        }
        return BasicFileChooserUI.createUI(component);
    }

    private static synchronized void reportOnce(Object lookAndFeelUI) {
        if (!reported) {
            reported = true;
            logger.log(Level.INFO, "File chooser user interface of the look and feel ({0}): {1}", //NON-NLS
                    new Object[]{UIManager.getLookAndFeel().getClass().getName(), lookAndFeelUI});
        }
    }
}
