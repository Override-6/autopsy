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

import java.util.Collections;
import java.util.function.BiFunction;
import java.util.logging.Level;
import org.sleuthkit.autopsy.casemodule.Case;
import org.sleuthkit.autopsy.casemodule.NoCurrentCaseException;
import org.sleuthkit.autopsy.coreutils.Logger;
import org.sleuthkit.datamodel.AbstractFile;
import org.sleuthkit.datamodel.SleuthkitCase;
import org.sleuthkit.datamodel.TskCoreException;

/**
 * A file ingest module that reports what it finds instead of changing the file
 * and writing artifacts. This lets the pipeline merge the findings and save
 * those of many files together.
 *
 * Such a module must not change the file, and reports its analysis results and
 * data artifacts through the findings. They are saved after the file has left
 * the pipeline, so neither this nor a later file ingest module can query them
 * while the file is being analyzed.
 *
 * Some writes need their outcome at once and stay direct calls: adding derived
 * and carved files and giving them to the job, artifacts that something else
 * must refer to straight away (as accounts, relationships and attachments do),
 * and writes to stores other than the case database.
 */
public interface AnalyzingFileIngestModule extends FileIngestModule {

    /**
     * Analyzes a file. Called between calls to startUp() and shutDown().
     *
     * @param file     The file, read only.
     * @param findings Where to report what was found.
     *
     * @return A result code indicating success or failure of the processing.
     */
    ProcessResult analyze(FileView file, FileFindings findings);

    /**
     * For callers outside the pipeline: analyzes the file and saves the results
     * at once. As with other file ingest modules, saving the changed properties
     * of the file is left to the caller.
     */
    @Override
    default ProcessResult process(AbstractFile file) {
        boolean[] saved = new boolean[1];
        ProcessResult result = analyzeAndSave(file, this::analyze, saved);
        return saved[0] ? result : ProcessResult.ERROR;
    }

    /**
     * Runs an analysis outside the pipeline, for code that has findings to
     * report but no pipeline to give them to, and saves the artifacts at once.
     * Saving the changed properties of the file is left to the caller.
     *
     * @param <T>      What the analysis returns.
     * @param file     The file.
     * @param analysis The analysis.
     *
     * @return What the analysis returned. Failures to save are logged.
     */
    static <T> T analyzeAndSave(AbstractFile file, BiFunction<FileView, FileFindings, T> analysis) {
        return analyzeAndSave(file, analysis, new boolean[1]);
    }

    private static <T> T analyzeAndSave(AbstractFile file, BiFunction<FileView, FileFindings, T> analysis, boolean[] saved) {
        FileFindings findings = new FileFindings(file);
        T result = analysis.apply(new FileView(file), findings);
        try {
            SleuthkitCase caseDb = Case.getCurrentCaseThrows().getSleuthkitCase();
            FindingsSaver.publish(caseDb.getBlackboard(),
                    new FindingsSaver(caseDb).saveResults(Collections.singletonList(findings)));
            saved[0] = true;
        } catch (NoCurrentCaseException | TskCoreException ex) {
            Logger.getLogger(AnalyzingFileIngestModule.class.getName()).log(Level.SEVERE,
                    String.format("Failed to save results for file (obj_id = %d)", file.getId()), ex); //NON-NLS
        }
        return result;
    }
}
