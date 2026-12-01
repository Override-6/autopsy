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
import org.sleuthkit.datamodel.Score;

/**
 * An analysis result that has not been saved yet.
 */
public final class AnalysisResultDraft extends ArtifactDraft {

    private final Score score;
    private final String configuration;
    private final String justification;

    private AnalysisResultDraft(Builder builder) {
        super(builder);
        score = builder.score;
        configuration = builder.configuration;
        justification = builder.justification;
    }

    public static Builder builder(BlackboardArtifact.Type type, Score score, String moduleName, Long ingestJobId) {
        return new Builder(type, score, moduleName, ingestJobId);
    }

    Score getScore() {
        return score;
    }

    String getConfiguration() {
        return configuration;
    }

    String getJustification() {
        return justification;
    }

    public static final class Builder extends ArtifactDraft.Builder<Builder> {

        private final Score score;
        private String configuration;
        private String justification;

        private Builder(BlackboardArtifact.Type type, Score score, String moduleName, Long ingestJobId) {
            super(type, moduleName, ingestJobId);
            this.score = score;
        }

        @Override
        Builder self() {
            return this;
        }

        public Builder configuration(String value) {
            configuration = value;
            return this;
        }

        public Builder justification(String value) {
            justification = value;
            return this;
        }

        public AnalysisResultDraft build() {
            return new AnalysisResultDraft(this);
        }
    }
}
