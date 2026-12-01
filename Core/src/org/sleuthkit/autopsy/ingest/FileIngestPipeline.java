/*
 * Autopsy Forensic Browser
 *
 * Copyright 2014-2021 Basis Technology Corp.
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
package org.sleuthkit.autopsy.ingest;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.logging.Level;
import org.openide.util.NbBundle;
import org.sleuthkit.autopsy.casemodule.Case;

import org.sleuthkit.autopsy.coreutils.Logger;
import org.sleuthkit.datamodel.AbstractFile;
import org.sleuthkit.datamodel.SleuthkitCase;
import org.sleuthkit.datamodel.TskCoreException;

/**
 * A pipeline of file ingest modules for executing file ingest tasks for an
 * ingest job.
 */
@NbBundle.Messages({
    "FileIngestPipeline_SaveResults_Activity=Saving Results"
})
final class FileIngestPipeline extends IngestPipeline<FileIngestTask> {

    private static final String SAVE_RESULTS_ACTIVITY = Bundle.FileIngestPipeline_SaveResults_Activity();
    private static final Logger logger = Logger.getLogger(FileIngestPipeline.class.getName());
    private static final IngestManager ingestManager = IngestManager.getInstance();
    private final IngestJobExecutor ingestJobExecutor;
    private FileFindings findings; // Of the file in the pipeline. A pipeline is used by one thread at a time.

    /**
     * Constructs a pipeline of file ingest modules for executing file ingest
     * tasks for an ingest job.
     *
     * @param ingestJobExecutor The ingest job executor for this pipeline.
     * @param moduleTemplates   The ingest module templates to be used to
     *                          construct the ingest modules for this pipeline.
     *                          May be an empty list if this type of pipeline is
     *                          not needed for the ingest job.
     */
    FileIngestPipeline(IngestJobExecutor ingestJobExecutor, List<IngestModuleTemplate> moduleTemplates) {
        super(ingestJobExecutor, moduleTemplates);
        this.ingestJobExecutor = ingestJobExecutor;
    }

    @Override
    Optional<IngestPipeline.PipelineModule<FileIngestTask>> acceptModuleTemplate(IngestModuleTemplate template) {
        Optional<IngestPipeline.PipelineModule<FileIngestTask>> module = Optional.empty();
        if (template.isFileIngestModuleTemplate()) {
            FileIngestModule ingestModule = template.createFileIngestModule();
            module = Optional.of(new FileIngestPipelineModule(ingestModule, template.getModuleName(), () -> findings));
        }
        return module;
    }

    @Override
    void prepareForTask(FileIngestTask task) throws IngestPipelineException {
        try {
            findings = new FileFindings(task.getFile());
        } catch (TskCoreException ex) {
            throw new IngestPipelineException(String.format("Failed to get file (file objId = %d)", task.getFileId()), ex); //NON-NLS
        }
    }

    @Override
    void cleanUpAfterTask(FileIngestTask task) throws IngestPipelineException {
        try {
            if (findings != null) {
                ingestManager.setIngestTaskProgress(task, SAVE_RESULTS_ACTIVITY);
                findings.getFile().close();
                ingestJobExecutor.getFileResultsWriter().submit(findings);
            }
        } finally {
            findings = null;
            ingestManager.setIngestTaskProgressCompleted(task);
        }
    }

    @Override
    List<IngestModuleError> shutDown() {
        List<IngestModuleError> errors = new ArrayList<>();
        FileResultsWriter writer = ingestJobExecutor.getFileResultsWriter();
        writer.flush();
        for (Exception ex : writer.takeFailures()) {
            errors.add(new IngestModuleError(SAVE_RESULTS_ACTIVITY, ex));
        }
        errors.addAll(super.shutDown());
        return errors;
    }

    /**
     * Saves what the pipelines of a job found about a batch of files: the
     * changed file properties first, then the analysis results, which are
     * posted once saved. Runs on the thread of the job's FileResultsWriter.
     *
     * @param ingestJobExecutor The job.
     * @param batch             The findings.
     *
     * @throws Exception if some of the findings could not be saved.
     */
    static void saveFindings(IngestJobExecutor ingestJobExecutor, List<FileFindings> batch) throws Exception {
        long start = System.currentTimeMillis();
        try {
            SleuthkitCase caseDb = Case.getCurrentCaseThrows().getSleuthkitCase();
            FindingsSaver saver = new FindingsSaver(caseDb);
            boolean saveFiles = !ingestJobExecutor.isCancelled();
            Exception failure = null;
            if (saveFiles) {
                try {
                    saver.saveFiles(batch);
                } catch (TskCoreException ex) {
                    saveFiles = false;
                    failure = new IngestPipelineException("Failed to save updated properties for cached files from tasks", ex); //NON-NLS
                }
            }
            try {
                FindingsSaver.publish(caseDb.getBlackboard(), saver.saveResults(batch));
            } catch (TskCoreException | RuntimeException ex) {
                failure = ex;
            }
            if (saveFiles) {
                for (FileFindings fileFindings : batch) {
                    IngestManager.getInstance().fireFileIngestDone(fileFindings.getFile());
                }
            }
            if (failure != null) {
                throw failure;
            }
        } finally {
            IngestManager.getInstance().incrementModuleRunTime(SAVE_RESULTS_ACTIVITY, System.currentTimeMillis() - start);
        }
    }

    /**
     * A wrapper that adds ingest infrastructure operations to a file ingest
     * module.
     */
    static final class FileIngestPipelineModule extends IngestPipeline.PipelineModule<FileIngestTask> {

        private final FileIngestModule module;
        private final Supplier<FileFindings> currentFindings;

        /**
         * Constructs a wrapper that adds ingest infrastructure operations to a
         * file ingest module.
         *
         *
         * @param module      The module.
         * @param displayName The display name of the module.
         */
        FileIngestPipelineModule(FileIngestModule module, String displayName, Supplier<FileFindings> currentFindings) {
            super(module, displayName);
            this.module = module;
            this.currentFindings = currentFindings;
        }

        @Override
        void process(IngestJobExecutor ingestJobExecutor, FileIngestTask task) throws IngestModuleException {
            AbstractFile file = null;
            try {
                file = task.getFile();
            } catch (TskCoreException ex) {
                throw new IngestModuleException(String.format("Failed to get file (file objId = %d)", task.getFileId()), ex); //NON-NLS
            }
            ingestManager.setIngestTaskProgress(task, getDisplayName());
            if (module instanceof AnalyzingFileIngestModule) {
                ((AnalyzingFileIngestModule) module).analyze(new FileView(file), currentFindings.get());
            } else {
                module.process(file);
            }
        }

    }

}
