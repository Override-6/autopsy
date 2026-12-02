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
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import org.sleuthkit.autopsy.coreutils.Logger;
import org.sleuthkit.datamodel.AbstractFile;
import org.sleuthkit.datamodel.Blackboard;
import org.sleuthkit.datamodel.BlackboardArtifact;
import org.sleuthkit.datamodel.BlackboardAttribute;
import org.sleuthkit.datamodel.Content;
import org.sleuthkit.datamodel.SleuthkitCase;
import org.sleuthkit.datamodel.SleuthkitCase.CaseDbTransaction;
import org.sleuthkit.datamodel.TskCoreException;

/**
 * Writes the findings of a batch of files to the case database. It uses nothing
 * of the running application but the database.
 */
final class FindingsSaver {

    private static final Logger logger = Logger.getLogger(FindingsSaver.class.getName());
    private static final int FILES_PER_TRANSACTION = 250;
    private static final int RESULTS_PER_TRANSACTION = 100;

    private final SleuthkitCase caseDb;

    FindingsSaver(SleuthkitCase caseDb) {
        this.caseDb = caseDb;
    }

    /** A saved result and what its module asked for. */
    static final class SavedResult {

        final BlackboardArtifact artifact;
        final ArtifactDraft draft;

        SavedResult(BlackboardArtifact artifact, ArtifactDraft draft) {
            this.artifact = artifact;
            this.draft = draft;
        }
    }

    private static final class PendingResult {

        final FileFindings findings;
        final ArtifactDraft draft;

        PendingResult(FileFindings findings, ArtifactDraft draft) {
            this.findings = findings;
            this.draft = draft;
        }

        /** What the artifact is about. */
        Content target() {
            return draft.getTarget() != null ? draft.getTarget() : findings.getFile();
        }
    }

    /**
     * Saves the changed properties of the files, a few hundred in each transaction.
     */
    void saveFiles(List<FileFindings> batch) throws TskCoreException {
        /*
         * In transactions of a few hundred files, and not one for all: the case
         * database has one writer, and the threads that analyze files wait for
         * it while a transaction is open. In turns they get theirs between
         * the transactions of this thread, and not after all of them.
         */
        for (int start = 0; start < batch.size(); start += FILES_PER_TRANSACTION) {
            CaseDbTransaction transaction = caseDb.beginTransaction();
            try {
                for (FileFindings findings : batch.subList(start, Math.min(batch.size(), start + FILES_PER_TRANSACTION))) {
                    findings.getFile().save(transaction);
                }
                transaction.commit();
                transaction = null;
            } finally {
                rollBack(transaction);
            }
        }
    }

    /**
     * Saves the artifacts of the files, that is their analysis results and data
     * artifacts, a hundred or so in each transaction. If one fails, they are saved one at a
     * time, so that a bad one does not lose the others.
     *
     * @return The results that were created.
     *
     * @throws TskCoreException If none of the results could be saved.
     */
    List<SavedResult> saveResults(List<FileFindings> batch) throws TskCoreException {
        List<PendingResult> pending = newResults(batch);
        if (pending.isEmpty()) {
            return new ArrayList<>();
        }
        List<SavedResult> saved = new ArrayList<>();
        Exception failure = null;
        // In transactions of a hundred or so, for the reason that the files are saved in turns (see saveFiles).
        for (int start = 0; start < pending.size(); start += RESULTS_PER_TRANSACTION) {
            List<PendingResult> chunk = pending.subList(start, Math.min(pending.size(), start + RESULTS_PER_TRANSACTION));
            try {
                saved.addAll(insert(chunk));
                continue;
            } catch (TskCoreException | Blackboard.BlackboardException | RuntimeException ex) {
                logger.log(Level.WARNING, String.format("Failed to save %d artifacts together, saving them one at a time", chunk.size()), ex); //NON-NLS
            }
            for (PendingResult result : chunk) {
                try {
                    saved.addAll(insert(Collections.singletonList(result)));
                } catch (TskCoreException | Blackboard.BlackboardException | RuntimeException ex) {
                    logger.log(Level.SEVERE, String.format("Failed to save a %s artifact of object %d", //NON-NLS
                            result.draft.getType().getTypeName(), result.target().getId()), ex);
                    failure = ex;
                }
            }
        }
        if (saved.isEmpty() && failure != null) {
            throw new TskCoreException("Failed to save artifacts", failure); //NON-NLS
        }
        return saved;
    }

    /**
     * Leaves out the results that already exist, either in the database or
     * earlier in the batch. Runs before the transaction that adds the others.
     */
    private List<PendingResult> newResults(List<FileFindings> batch) {
        List<PendingResult> pending = new ArrayList<>();
        Set<String> inBatch = new HashSet<>();
        for (FileFindings findings : batch) {
            for (ArtifactDraft draft : findings.getArtifacts()) {
                PendingResult candidate = new PendingResult(findings, draft);
                List<BlackboardAttribute> identity = draft.getExistenceAttributes();
                if (identity != null) {
                    try {
                        if (!inBatch.add(identityKey(candidate, identity))
                                || caseDb.getBlackboard().artifactExists(candidate.target(), draft.getType(), identity)) {
                            continue;
                        }
                    } catch (TskCoreException | RuntimeException ex) {
                        logger.log(Level.SEVERE, String.format("Failed to look for existing artifacts of object %d", candidate.target().getId()), ex); //NON-NLS
                        continue;
                    }
                }
                pending.add(candidate);
            }
        }
        return pending;
    }

    /**
     * A text that is equal for drafts that describe the same artifact. It is
     * made of the stored values: the display text of some attributes, such as
     * times, can only be made once they belong to a saved artifact.
     */
    private static String identityKey(PendingResult result, List<BlackboardAttribute> identity) {
        StringBuilder key = new StringBuilder().append(result.target().getId()).append('/').append(result.draft.getType().getTypeID());
        for (BlackboardAttribute attribute : identity) {
            String text = attribute.getValueString();
            key.append('/').append(attribute.getAttributeType().getTypeID())
                    .append(':').append(text == null ? 0 : text.length()).append(':').append(text)
                    .append(',').append(attribute.getValueInt())
                    .append(',').append(attribute.getValueLong())
                    .append(',').append(attribute.getValueDouble())
                    .append(',').append(Arrays.toString(attribute.getValueBytes()));
        }
        return key.toString();
    }

    private List<SavedResult> insert(List<PendingResult> pending) throws TskCoreException, Blackboard.BlackboardException {
        List<SavedResult> saved = new ArrayList<>(pending.size());
        CaseDbTransaction transaction = caseDb.beginTransaction();
        try {
            for (PendingResult result : pending) {
                saved.add(new SavedResult(create(result, transaction), result.draft));
            }
            transaction.commit();
            transaction = null;
        } finally {
            rollBack(transaction);
        }
        return saved;
    }

    private BlackboardArtifact create(PendingResult result, CaseDbTransaction transaction)
            throws TskCoreException, Blackboard.BlackboardException {
        Content target = result.target();
        long dataSourceId = result.findings.getFile().getDataSourceObjectId();
        if (result.draft instanceof AnalysisResultDraft) {
            AnalysisResultDraft draft = (AnalysisResultDraft) result.draft;
            return caseDb.getBlackboard().newAnalysisResult(draft.getType(), target.getId(), dataSourceId,
                    draft.getScore(), null, draft.getConfiguration(), draft.getJustification(),
                    draft.getAttributes(), transaction).getAnalysisResult();
        }
        Long osAccountId = target instanceof AbstractFile
                ? ((AbstractFile) target).getOsAccountObjectId().orElse(null) : null;
        return caseDb.getBlackboard().newDataArtifact(result.draft.getType(), target.getId(), dataSourceId,
                result.draft.getAttributes(), osAccountId, transaction);
    }

    private static void rollBack(CaseDbTransaction transaction) {
        if (transaction != null) {
            try {
                transaction.rollback();
            } catch (TskCoreException ex) {
                logger.log(Level.SEVERE, "Failed to roll back a transaction", ex); //NON-NLS
            }
        }
    }

    /**
     * Posts saved results, once for each module and job, then tells the
     * modules about them.
     */
    static void publish(Blackboard blackboard, List<SavedResult> saved) {
        Map<String, List<SavedResult>> groups = new LinkedHashMap<>();
        for (SavedResult result : saved) {
            groups.computeIfAbsent(result.draft.getIngestJobId() + "/" + result.draft.getModuleName(), key -> new ArrayList<>()).add(result);
        }
        for (List<SavedResult> group : groups.values()) {
            List<BlackboardArtifact> artifacts = new ArrayList<>(group.size());
            group.forEach(result -> artifacts.add(result.artifact));
            ArtifactDraft first = group.get(0).draft;
            try {
                blackboard.postArtifacts(artifacts, first.getModuleName(), first.getIngestJobId());
            } catch (Blackboard.BlackboardException ex) {
                logger.log(Level.SEVERE, String.format("Failed to post %d results of %s", artifacts.size(), first.getModuleName()), ex); //NON-NLS
            }
            for (SavedResult result : group) {
                if (result.draft.getOnSaved() != null) {
                    try {
                        result.draft.getOnSaved().accept(result.artifact);
                    } catch (RuntimeException ex) {
                        logger.log(Level.SEVERE, String.format("%s failed after saving result %d", result.draft.getModuleName(), result.artifact.getArtifactID()), ex); //NON-NLS
                    }
                }
            }
        }
    }
}
