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

import org.sleuthkit.datamodel.BlackboardArtifact;

/**
 * A data artifact that has not been saved yet. If it is about a file, it is
 * linked to the user account that owns the file, as artifacts created directly
 * from a file are.
 */
public final class DataArtifactDraft extends ArtifactDraft {

    private DataArtifactDraft(Builder builder) {
        super(builder);
    }

    public static Builder builder(BlackboardArtifact.Type type, String moduleName, Long ingestJobId) {
        return new Builder(type, moduleName, ingestJobId);
    }

    public static final class Builder extends ArtifactDraft.Builder<Builder> {

        private Builder(BlackboardArtifact.Type type, String moduleName, Long ingestJobId) {
            super(type, moduleName, ingestJobId);
        }

        @Override
        Builder self() {
            return this;
        }

        public DataArtifactDraft build() {
            return new DataArtifactDraft(this);
        }
    }
}
