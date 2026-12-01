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
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import org.sleuthkit.datamodel.BlackboardArtifact;
import org.sleuthkit.datamodel.BlackboardAttribute;
import org.sleuthkit.datamodel.Content;

/**
 * An analysis result or data artifact that a module found and that has not
 * been saved yet. Instances do not change after construction.
 */
public abstract class ArtifactDraft {

    private final BlackboardArtifact.Type type;
    private final String moduleName;
    private final Long ingestJobId;
    private final List<BlackboardAttribute> attributes;
    private final List<BlackboardAttribute> existenceAttributes;
    private final Content target;
    private final Consumer<BlackboardArtifact> onSaved;

    ArtifactDraft(Builder<?> builder) {
        type = builder.type;
        moduleName = builder.moduleName;
        ingestJobId = builder.ingestJobId;
        attributes = copy(builder.attributes);
        existenceAttributes = builder.existenceAttributes == null ? null : copy(builder.existenceAttributes);
        target = builder.target;
        onSaved = builder.onSaved;
    }

    private static List<BlackboardAttribute> copy(Collection<BlackboardAttribute> attributes) {
        return Collections.unmodifiableList(new ArrayList<>(attributes));
    }

    BlackboardArtifact.Type getType() {
        return type;
    }

    String getModuleName() {
        return moduleName;
    }

    Long getIngestJobId() {
        return ingestJobId;
    }

    List<BlackboardAttribute> getAttributes() {
        return attributes;
    }

    /**
     * @return The attributes that identify an equal artifact, or null if the
     *         artifact is always created.
     */
    List<BlackboardAttribute> getExistenceAttributes() {
        return existenceAttributes;
    }

    /**
     * @return What the artifact is about, or null for the file whose findings
     *         it is in.
     */
    Content getTarget() {
        return target;
    }

    Consumer<BlackboardArtifact> getOnSaved() {
        return onSaved;
    }

    /**
     * What the builders of both kinds of drafts share.
     *
     * @param <B> The builder itself.
     */
    public abstract static class Builder<B extends Builder<B>> {

        private final BlackboardArtifact.Type type;
        private final String moduleName;
        private final Long ingestJobId;
        private Collection<BlackboardAttribute> attributes = Collections.emptyList();
        private Collection<BlackboardAttribute> existenceAttributes;
        private Content target;
        private Consumer<BlackboardArtifact> onSaved;

        Builder(BlackboardArtifact.Type type, String moduleName, Long ingestJobId) {
            this.type = type;
            this.moduleName = moduleName;
            this.ingestJobId = ingestJobId;
        }

        abstract B self();

        public B attributes(Collection<BlackboardAttribute> value) {
            attributes = value;
            return self();
        }

        /**
         * Does not create the artifact if its target already has an artifact of
         * this type with these attributes.
         */
        public B unlessExists(Collection<BlackboardAttribute> value) {
            existenceAttributes = value;
            return self();
        }

        /**
         * Makes the artifact about something other than the file being
         * analyzed, in the same data source, such as the archive that contains
         * it.
         */
        public B on(Content value) {
            target = value;
            return self();
        }

        /**
         * Runs after the artifact has been saved and posted, on the thread that
         * saved it.
         */
        public B onSaved(Consumer<BlackboardArtifact> value) {
            onSaved = value;
            return self();
        }
    }
}
