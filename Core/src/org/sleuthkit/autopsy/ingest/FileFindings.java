/*
 * Autopsy Forensic Browser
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
import org.sleuthkit.datamodel.AbstractFile;
import org.sleuthkit.datamodel.TskData;

/**
 * What the analyzing modules of a pipeline found about one file. This is the
 * one place where their findings are applied to the file, so the rules for
 * merging them are here. File properties are visible to later modules at once;
 * they and the artifacts are saved later, together with those of other files.
 *
 * Used by one thread at a time: the thread analyzing the file, then the thread
 * saving the findings.
 */
public final class FileFindings {

    private static final String UNKNOWN_MIME_TYPE = "application/octet-stream"; //NON-NLS

    private final AbstractFile file;
    private final List<ArtifactDraft> artifacts = new ArrayList<>();

    FileFindings(AbstractFile file) {
        this.file = file;
    }

    /**
     * Sets the MIME type. An unknown type never replaces a known one.
     */
    public void setMIMEType(String mimeType) {
        if (mimeType == null || mimeType.isEmpty()) {
            return;
        }
        String current = file.getMIMEType();
        if (UNKNOWN_MIME_TYPE.equals(mimeType) && current != null && !current.isEmpty()) {
            return;
        }
        if (!mimeType.equals(current)) {
            file.setMIMEType(mimeType);
        }
    }

    public void setMd5Hash(String hash) {
        file.setMd5Hash(hash);
    }

    public void setSha256Hash(String hash) {
        file.setSha256Hash(hash);
    }

    /**
     * Sets the known status. A status is never lowered: notable wins over
     * known, and known over unknown.
     */
    public void setKnown(TskData.FileKnown known) {
        file.setKnown(known);
    }

    public void addAnalysisResult(AnalysisResultDraft result) {
        artifacts.add(result);
    }

    public void addDataArtifact(DataArtifactDraft artifact) {
        artifacts.add(artifact);
    }

    AbstractFile getFile() {
        return file;
    }

    List<ArtifactDraft> getArtifacts() {
        return Collections.unmodifiableList(artifacts);
    }
}
