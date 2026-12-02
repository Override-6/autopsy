/*
 * Autopsy Forensic Browser
 *
 * Copyright 2020-2026 Basis Technology Corp.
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
package org.sleuthkit.autopsy.modules.pictureanalyzer.impls;

import java.util.Collections;
import java.util.Set;
import org.openide.util.lookup.ServiceProvider;
import org.sleuthkit.autopsy.ingest.IngestJobContext;
import org.sleuthkit.autopsy.modules.pictureanalyzer.spi.PictureProcessor;
import org.sleuthkit.datamodel.AbstractFile;

/**
 * HEIC/HEIF images are no longer converted to JPEG while the files are
 * analyzed. Their metadata is read from the file itself by the EXIF processor,
 * and a JPEG is made only when a viewer needs to show the picture (see
 * {@link org.sleuthkit.autopsy.coreutils.HeicPreview}). The conversion cost
 * about a fifth of the CPU of an analysis of a disk with many HEIC pictures, for
 * a JPEG that nobody may open. This class is kept so that the service entry
 * remains valid; it handles no MIME type.
 */
@ServiceProvider(service = PictureProcessor.class)
public class HEICProcessor implements PictureProcessor {

    @Override
    public void process(IngestJobContext context, AbstractFile file) {
        // Nothing to do, see the class comment.
    }

    @Override
    public Set<String> mimeTypes() {
        return Collections.emptySet();
    }
}
