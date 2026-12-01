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

import org.sleuthkit.datamodel.AbstractFile;
import org.sleuthkit.datamodel.TskCoreException;
import org.sleuthkit.datamodel.TskData;

/**
 * What an analyzing file ingest module may know about a file. It has no
 * setters: a module reports what it finds through FileFindings. The values
 * include what earlier modules in the pipeline found.
 */
public final class FileView {

    private final AbstractFile file;

    FileView(AbstractFile file) {
        this.file = file;
    }

    public long getId() {
        return file.getId();
    }

    public String getName() {
        return file.getName();
    }

    public String getNameExtension() {
        return file.getNameExtension();
    }

    public String getParentPath() {
        return file.getParentPath();
    }

    public long getSize() {
        return file.getSize();
    }

    public TskData.TSK_DB_FILES_TYPE_ENUM getType() {
        return file.getType();
    }

    public boolean isFile() {
        return file.isFile();
    }

    public boolean isDir() {
        return file.isDir();
    }

    public boolean isMetaFlagSet(TskData.TSK_FS_META_FLAG_ENUM flag) {
        return file.isMetaFlagSet(flag);
    }

    public boolean isDirNameFlagSet(TskData.TSK_FS_NAME_FLAG_ENUM flag) {
        return file.isDirNameFlagSet(flag);
    }

    public TskData.FileKnown getKnown() {
        return file.getKnown();
    }

    public String getMd5Hash() {
        return file.getMd5Hash();
    }

    public String getSha256Hash() {
        return file.getSha256Hash();
    }

    public String getMIMEType() {
        return file.getMIMEType();
    }

    public int read(byte[] buffer, long offset, long length) throws TskCoreException {
        return file.read(buffer, offset, length);
    }

    /**
     * The underlying object, for library calls that require one, such as type
     * detection, hash set lookups and file set rules. The caller must not
     * change it; the compiler cannot enforce this.
     *
     * @return The file.
     */
    public AbstractFile getContent() {
        return file;
    }
}
