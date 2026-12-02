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
package org.sleuthkit.autopsy.contentviewers;

import java.awt.BorderLayout;
import java.awt.Component;
import javax.swing.JPanel;
import org.openide.nodes.Node;
import org.openide.util.lookup.ServiceProvider;
import org.sleuthkit.autopsy.corecomponentinterfaces.DataContentViewer;
import org.sleuthkit.datamodel.AbstractFile;

/**
 * A tab of the content viewer that shows the picture of an image file, to fit
 * the window, with the zoom and rotation of the media viewer. The "Application"
 * tab shows images too, among the other kinds of files that it shows, but its
 * name does not tell where to look for an image, and the picture is only one
 * click away here, and is what is shown first when an image is selected.
 */
@ServiceProvider(service = DataContentViewer.class, position = 0)
public class ImageContentViewer extends JPanel implements DataContentViewer {

    private static final long serialVersionUID = 1L;

    /** The viewers that show a file that is the content of a given type have a priority over the general ones. */
    private static final int IMAGE_PRIORITY = 7;

    private final MediaViewImagePanel imagePanel = new MediaViewImagePanel();

    public ImageContentViewer() {
        setLayout(new BorderLayout());
        add(imagePanel, BorderLayout.CENTER);
    }

    private static AbstractFile fileOf(Node node) {
        if (node == null) {
            return null;
        }
        AbstractFile file = node.getLookup().lookup(AbstractFile.class);
        return (file == null || file.isDir()) ? null : file;
    }

    private boolean isImage(AbstractFile file) {
        return file != null && imagePanel.isInited() && imagePanel.isSupported(file);
    }

    @Override
    public void setNode(Node selectedNode) {
        resetComponent();
        AbstractFile file = fileOf(selectedNode);
        if (isImage(file)) {
            imagePanel.loadFile(file);
        }
    }

    @Override
    public String getTitle() {
        return "Image"; //NON-NLS
    }

    @Override
    public String getToolTip() {
        return "Shows the picture of the image file."; //NON-NLS
    }

    @Override
    public DataContentViewer createInstance() {
        return new ImageContentViewer();
    }

    @Override
    public Component getComponent() {
        return this;
    }

    @Override
    public void resetComponent() {
        imagePanel.reset();
    }

    @Override
    public boolean isSupported(Node node) {
        return isImage(fileOf(node));
    }

    @Override
    public int isPreferred(Node node) {
        return isImage(fileOf(node)) ? IMAGE_PRIORITY : 0;
    }
}
