/*
 * Autopsy Forensic Browser
 *
 * Copyright 2012-2021 Basis Technology Corp.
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

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;
import java.util.TreeSet;
import java.util.concurrent.BlockingDeque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.concurrent.GuardedBy;
import javax.annotation.concurrent.ThreadSafe;
import org.sleuthkit.autopsy.casemodule.Case;
import org.sleuthkit.autopsy.coreutils.Logger;
import org.sleuthkit.datamodel.AbstractFile;
import org.sleuthkit.datamodel.AnalysisResult;
import org.sleuthkit.datamodel.Blackboard;
import org.sleuthkit.datamodel.Content;
import org.sleuthkit.datamodel.DataArtifact;
import org.sleuthkit.datamodel.DataSource;
import org.sleuthkit.datamodel.FileSystem;
import org.sleuthkit.datamodel.TskCoreException;
import org.sleuthkit.datamodel.TskData;

/**
 * Creates ingest tasks for ingest jobs, queueing the tasks in priority order
 * for execution by the ingest manager's ingest threads.
 */
@ThreadSafe
final class IngestTasksScheduler {

    private static final int FAT_NTFS_FLAGS = TskData.TSK_FS_TYPE_ENUM.TSK_FS_TYPE_FAT12.getValue() | TskData.TSK_FS_TYPE_ENUM.TSK_FS_TYPE_FAT16.getValue() | TskData.TSK_FS_TYPE_ENUM.TSK_FS_TYPE_FAT32.getValue() | TskData.TSK_FS_TYPE_ENUM.TSK_FS_TYPE_NTFS.getValue();
    private static final Logger logger = Logger.getLogger(IngestTasksScheduler.class.getName());
    @GuardedBy("IngestTasksScheduler.this")
    private static IngestTasksScheduler instance;
    private final IngestTaskTrackingQueue dataSourceIngestTasksQueue;
    @GuardedBy("this")
    private final TreeSet<FileIngestTask> topLevelFileIngestTasksQueue;
    @GuardedBy("this")
    private final Deque<FileIngestTask> batchedFileIngestTasksQueue;
    @GuardedBy("this")
    private final Queue<FileIngestTask> streamedFileIngestTasksQueue;
    private final IngestTaskTrackingQueue fileIngestTasksQueue;
    private final IngestTaskTrackingQueue artifactIngestTasksQueue;
    private final IngestTaskTrackingQueue resultIngestTasksQueue;

    /*
     * The file ingest threads' queue is kept between these watermarks (per
     * file ingest thread). Refilling starts when the queue drops below the low
     * watermark and stops at the high watermark, so that the file ingest
     * threads almost never find the queue empty while a directory is being
     * expanded.
     */
    private static final int FILE_QUEUE_LOW_WATERMARK_PER_THREAD = 8;
    private static final int FILE_QUEUE_HIGH_WATERMARK_PER_THREAD = 32;

    /*
     * Dedicated threads that expand upstream file tasks (which requires case
     * database queries) concurrently, WITHOUT holding the scheduler's monitor.
     * The pool is bounded by the number of active feeders and its threads exit
     * when idle.
     */
    private final AtomicInteger activeFeeders = new AtomicInteger(0);
    private final ExecutorService feederExecutor = Executors.newCachedThreadPool(
            new ThreadFactoryBuilder().setNameFormat("IM-file-task-feeder-%d").setDaemon(true).build()); //NON-NLS

    /*
     * The number of outstanding (scheduled but not yet completed or discarded)
     * ingest tasks of all kinds, by ingest job ID. A job has no entry when it
     * has no outstanding tasks. This replaces scanning every task queue to
     * determine whether the tasks for a job are completed.
     *
     * Every transition of a task from one stage to another adjusts the count
     * by the NET change in a single atomic operation (e.g., a directory task
     * that is expanded into N child tasks and is itself discarded adjusts the
     * count by N - 1), so the count can never transiently reach zero while
     * work for the job remains.
     */
    private final ConcurrentHashMap<Long, Long> outstandingTasksByJob = new ConcurrentHashMap<>();

    /**
     * Gets the ingest tasks scheduler singleton that creates ingest tasks for
     * ingest jobs, queueing the tasks in priority order for execution by the
     * ingest manager's ingest threads.
     */
    synchronized static IngestTasksScheduler getInstance() {
        if (IngestTasksScheduler.instance == null) {
            IngestTasksScheduler.instance = new IngestTasksScheduler();
        }
        return IngestTasksScheduler.instance;
    }

    /**
     * Constructs an ingest tasks scheduler that creates ingest tasks for ingest
     * jobs, queueing the tasks in priority order for execution by the ingest
     * manager's ingest threads.
     */
    private IngestTasksScheduler() {
        dataSourceIngestTasksQueue = new IngestTaskTrackingQueue();
        topLevelFileIngestTasksQueue = new TreeSet<>(new RootDirectoryTaskComparator());
        batchedFileIngestTasksQueue = new LinkedList<>();
        fileIngestTasksQueue = new IngestTaskTrackingQueue();
        streamedFileIngestTasksQueue = new LinkedList<>();
        artifactIngestTasksQueue = new IngestTaskTrackingQueue();
        resultIngestTasksQueue = new IngestTaskTrackingQueue();
    }

    /**
     * Gets the data source level ingest tasks queue. This queue is a blocking
     * queue consumed by the ingest manager's data source level ingest thread.
     *
     * @return The queue.
     */
    BlockingIngestTaskQueue getDataSourceIngestTaskQueue() {
        return dataSourceIngestTasksQueue;
    }

    /**
     * Gets the file level ingest tasks queue. This queue is a blocking queue
     * consumed by the ingest manager's file level ingest threads.
     *
     * @return The queue.
     */
    BlockingIngestTaskQueue getFileIngestTaskQueue() {
        return fileIngestTasksQueue;
    }

    /**
     * Gets the data artifact ingest tasks queue. This queue is a blocking queue
     * consumed by the ingest manager's data artifact ingest thread.
     *
     * @return The queue.
     */
    BlockingIngestTaskQueue getDataArtifactIngestTaskQueue() {
        return artifactIngestTasksQueue;
    }

    /**
     * Gets the analysis result ingest tasks queue. This queue is a blocking
     * queue consumed by the ingest manager's analysis result ingest thread.
     *
     * @return The queue.
     */
    BlockingIngestTaskQueue getAnalysisResultIngestTaskQueue() {
        return resultIngestTasksQueue;
    }

    /**
     * Schedules a data source level ingest task for an ingest job. The data
     * source is obtained from the ingest ingest job executor passed in.
     *
     * @param executor The ingest job executor that will execute the scheduled
     *                 tasks. A reference to the executor is added to each task
     *                 so that when the task is dequeued by an ingest thread,
     *                 the task can pass its target item to the executor for
     *                 processing by the executor's ingest module pipelines.
     */
    synchronized void scheduleDataSourceIngestTask(IngestJobExecutor executor) {
        if (!executor.isCancelled()) {
            DataSourceIngestTask task = new DataSourceIngestTask(executor);
            adjustOutstandingTasks(executor.getIngestJobId(), 1);
            try {
                dataSourceIngestTasksQueue.putLast(task);
            } catch (InterruptedException ex) {
                adjustOutstandingTasks(executor.getIngestJobId(), -1);
                IngestTasksScheduler.logger.log(Level.INFO, String.format("Ingest tasks scheduler interrupted while blocked adding a task to the data source level ingest task queue (ingest job ID={%d)", executor.getIngestJobId()), ex);
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Schedules file tasks for either all of the files, or a given subset of
     * the files, for a data source. The data source is obtained from the ingest
     * ingest job executor passed in.
     *
     * @param executor The ingest job executor that will execute the scheduled
     *                 tasks. A reference to the executor is added to each task
     *                 so that when the task is dequeued by an ingest thread,
     *                 the task can pass its target item to the executor for
     *                 processing by the executor's ingest module pipelines.
     * @param files    A subset of the files from the data source; if empty,
     *                 then all of the files from the data source are candidates
     *                 for scheduling.
     */
    void scheduleFileIngestTasks(IngestJobExecutor executor, Collection<AbstractFile> files) {
        if (executor.isCancelled()) {
            return;
        }
        /*
         * Gather and filter the candidate files without holding the
         * scheduler's monitor; this requires case database queries.
         */
        Collection<AbstractFile> candidateFiles;
        if (files.isEmpty()) {
            candidateFiles = getTopLevelFiles(executor.getDataSource());
        } else {
            candidateFiles = files;
        }
        List<FileIngestTask> tasks = new ArrayList<>(candidateFiles.size());
        for (AbstractFile file : candidateFiles) {
            FileIngestTask task = new FileIngestTask(executor, file);
            if (IngestTasksScheduler.shouldEnqueueFileTask(task)) {
                tasks.add(task);
            }
        }
        synchronized (this) {
            int added = 0;
            for (FileIngestTask task : tasks) {
                if (topLevelFileIngestTasksQueue.add(task)) {
                    added++;
                }
            }
            adjustOutstandingTasks(executor.getIngestJobId(), added);
        }
        /*
         * The caller is responsible for checking for job/tier completion (this
         * method is called while the ingest job executor is starting a tier).
         */
        refillFileIngestTasksQueue();
    }

    /**
     * Schedules file tasks for a collection of "streamed" files for a streaming
     * ingest job.
     *
     * @param executor The ingest job executor that will execute the scheduled
     *                 tasks. A reference to the executor is added to each task
     *                 so that when the task is dequeued by an ingest thread,
     *                 the task can pass its target item to the executor for
     *                 processing by the executor's ingest module pipelines.
     * @param files    A list of file object IDs for the streamed files.
     */
    void scheduleStreamedFileIngestTasks(IngestJobExecutor executor, List<Long> fileIds) {
        if (executor.isCancelled()) {
            return;
        }
        synchronized (this) {
            for (long id : fileIds) {
                /*
                 * Create the file ingest task. Note that we do not do the
                 * shouldEnqueueFileTask() check here in order to delay querying
                 * the case database to construct the AbstractFile object. The
                 * file filter will be applied before the file task makes it to
                 * the task queue consumed by the file ingest threads.
                 */
                FileIngestTask task = new FileIngestTask(executor, id);
                streamedFileIngestTasksQueue.add(task);
            }
            adjustOutstandingTasks(executor.getIngestJobId(), fileIds.size());
        }
        refillFileIngestTasksQueue();
    }

    /**
     * Schedules file level ingest tasks for a given set of files for an ingest
     * job by adding them directly to the front of the file tasks queue consumed
     * by the ingest manager's file ingest threads. This method is intended to
     * be used to schedule files that are products of ingest module processing,
     * e.g., extracted files and carved files.
     *
     * @param executor The ingest job executor that will execute the scheduled
     *                 tasks. A reference to the executor is added to each task
     *                 so that when the task is dequeued by an ingest thread,
     *                 the task can pass its target item to the executor for
     *                 processing by the executor's ingest module pipelines.
     * @param files    The files.
     */
    void scheduleHighPriorityFileIngestTasks(IngestJobExecutor executor, Collection<AbstractFile> files) {
        if (!executor.isCancelled()) {
            /*
             * Put the files directly into the queue for the file ingest
             * threads, if they pass the file filter for the job. The files are
             * added to the queue for the ingest threads BEFORE the other queued
             * tasks because the use case for this method is scheduling new
             * carved or derived files from a high priority task that is already
             * in progress. The file ingest tasks queue is thread safe, so the
             * scheduler's monitor is not needed (or held while the file filter
             * queries the case database).
             */
            for (AbstractFile file : files) {
                FileIngestTask fileTask = new FileIngestTask(executor, file);
                if (shouldEnqueueFileTask(fileTask)) {
                    adjustOutstandingTasks(executor.getIngestJobId(), 1);
                    try {
                        fileIngestTasksQueue.putFirst(fileTask);
                    } catch (InterruptedException ex) {
                        adjustOutstandingTasks(executor.getIngestJobId(), -1);
                        DataSource dataSource = executor.getDataSource();
                        logger.log(Level.WARNING, String.format("Interrupted while enqueuing file tasks for %s (data source object ID = %d)", dataSource.getName(), dataSource.getId()), ex); //NON-NLS
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
    }

    /**
     * Schedules data artifact ingest tasks for any data artifacts that have
     * already been added to the case database for a data source. The data
     * source is obtained from the ingest job executor passed in.
     *
     * @param executor The ingest job executor that will execute the scheduled
     *                 tasks. A reference to the executor is added to each task
     *                 so that when the task is dequeued by an ingest thread,
     *                 the task can pass its target item to the executor for
     *                 processing by the executor's ingest module pipelines.
     */
    void scheduleDataArtifactIngestTasks(IngestJobExecutor executor) {
        if (!executor.isCancelled()) {
            Blackboard blackboard = Case.getCurrentCase().getSleuthkitCase().getBlackboard();
            try {
                List<DataArtifact> artifacts = blackboard.getDataArtifacts(executor.getDataSource().getId(), null);
                scheduleDataArtifactIngestTasks(executor, artifacts);
            } catch (TskCoreException ex) {
                DataSource dataSource = executor.getDataSource();
                logger.log(Level.SEVERE, String.format("Failed to retrieve data artifacts for %s (data source object ID = %d)", dataSource.getName(), dataSource.getId()), ex); //NON-NLS
            }
        }
    }

    /**
     * Schedules analysis result ingest tasks for any analysis result that have
     * already been added to the case database for a data source. The data
     * source is obtained from the ingest job executor passed in.
     *
     * @param executor The ingest job executor that will execute the scheduled
     *                 tasks. A reference to the executor is added to each task
     *                 so that when the task is dequeued by an ingest thread,
     *                 the task can pass its target item to the executor for
     *                 processing by the executor's ingest module pipelines.
     */
    void scheduleAnalysisResultIngestTasks(IngestJobExecutor executor) {
        if (!executor.isCancelled()) {
            Blackboard blackboard = Case.getCurrentCase().getSleuthkitCase().getBlackboard();
            try {
                List<AnalysisResult> results = blackboard.getAnalysisResults(executor.getDataSource().getId(), null);
                scheduleAnalysisResultIngestTasks(executor, results);
            } catch (TskCoreException ex) {
                DataSource dataSource = executor.getDataSource();
                logger.log(Level.SEVERE, String.format("Failed to retrieve analysis results for %s (data source object ID = %d)", dataSource.getName(), dataSource.getId()), ex); //NON-NLS
            }
        }
    }

    /**
     * Schedules data artifact ingest tasks for an ingest job. This method is
     * intended to be used to schedule artifacts that are products of ingest
     * module processing.
     *
     * @param executor  The ingest job executor that will execute the scheduled
     *                  tasks. A reference to the executor is added to each task
     *                  so that when the task is dequeued by an ingest thread,
     *                  the task can pass its target item to the executor for
     *                  processing by the executor's ingest module pipelines.
     * @param artifacts A subset of the data artifacts from the data source; if
     *                  empty, then all of the data artifacts from the data
     *                  source will be scheduled.
     */
    void scheduleDataArtifactIngestTasks(IngestJobExecutor executor, List<DataArtifact> artifacts) {
        if (!executor.isCancelled()) {
            for (DataArtifact artifact : artifacts) {
                DataArtifactIngestTask task = new DataArtifactIngestTask(executor, artifact);
                adjustOutstandingTasks(executor.getIngestJobId(), 1);
                try {
                    artifactIngestTasksQueue.putLast(task);
                } catch (InterruptedException ex) {
                    adjustOutstandingTasks(executor.getIngestJobId(), -1);
                    DataSource dataSource = executor.getDataSource();
                    logger.log(Level.WARNING, String.format("Interrupted while enqueuing data artifact tasks for %s (data source object ID = %d)", dataSource.getName(), dataSource.getId()), ex); //NON-NLS
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    /**
     * Schedules data artifact ingest tasks for an ingest job. This method is
     * intended to be used to schedule artifacts that are products of ingest
     * module processing.
     *
     * @param executor The ingest job executor that will execute the scheduled
     *                 tasks. A reference to the executor is added to each task
     *                 so that when the task is dequeued by an ingest thread,
     *                 the task can pass its target item to the executor for
     *                 processing by the executor's ingest module pipelines.
     * @param results  A subset of the data artifacts from the data source; if
     *                 empty, then all of the data artifacts from the data
     *                 source will be scheduled.
     */
    void scheduleAnalysisResultIngestTasks(IngestJobExecutor executor, List<AnalysisResult> results) {
        if (!executor.isCancelled()) {
            for (AnalysisResult result : results) {
                AnalysisResultIngestTask task = new AnalysisResultIngestTask(executor, result);
                adjustOutstandingTasks(executor.getIngestJobId(), 1);
                try {
                    resultIngestTasksQueue.putLast(task);
                } catch (InterruptedException ex) {
                    adjustOutstandingTasks(executor.getIngestJobId(), -1);
                    DataSource dataSource = executor.getDataSource();
                    logger.log(Level.WARNING, String.format("Interrupted while enqueuing analysis results tasks for %s (data source object ID = %d)", dataSource.getName(), dataSource.getId()), ex); //NON-NLS
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    /**
     * Allows an ingest thread to notify this ingest task scheduler that a data
     * source level task has been completed.
     *
     * @param task The completed task.
     */
    void notifyTaskCompleted(DataSourceIngestTask task) {
        dataSourceIngestTasksQueue.taskCompleted(task);
        adjustOutstandingTasks(task.getIngestJobExecutor().getIngestJobId(), -1);
    }

    /**
     * Allows an ingest thread to notify this ingest task scheduler that a file
     * level task has been completed.
     *
     * @param task The completed task.
     */
    void notifyTaskCompleted(FileIngestTask task) {
        fileIngestTasksQueue.taskCompleted(task);
        adjustOutstandingTasks(task.getIngestJobExecutor().getIngestJobId(), -1);
        refillFileIngestTasksQueue();
    }

    /**
     * Allows an ingest thread to notify this ingest task scheduler that a data
     * artifact ingest task has been completed.
     *
     * @param task The completed task.
     */
    void notifyTaskCompleted(DataArtifactIngestTask task) {
        artifactIngestTasksQueue.taskCompleted(task);
        adjustOutstandingTasks(task.getIngestJobExecutor().getIngestJobId(), -1);
    }

    /**
     * Allows an ingest thread to notify this ingest task scheduler that a data
     * artifact ingest task has been completed.
     *
     * @param task The completed task.
     */
    void notifyTaskCompleted(AnalysisResultIngestTask task) {
        resultIngestTasksQueue.taskCompleted(task);
        adjustOutstandingTasks(task.getIngestJobExecutor().getIngestJobId(), -1);
    }

    /**
     * Queries the task scheduler to determine whether or not all of the ingest
     * tasks for an ingest job have been completed.
     *
     * @param ingestJobId The ingest job ID.
     *
     * @return True or false.
     */
    boolean currentTasksAreCompleted(Long ingestJobId) {
        return !outstandingTasksByJob.containsKey(ingestJobId);
    }

    /**
     * Atomically adjusts the outstanding tasks count for an ingest job by a
     * (net) delta. The entry for the job is removed when the count reaches
     * zero.
     *
     * @param ingestJobId The ingest job ID.
     * @param delta       The net change in the number of outstanding tasks.
     */
    private void adjustOutstandingTasks(long ingestJobId, long delta) {
        if (delta == 0) {
            return;
        }
        outstandingTasksByJob.compute(ingestJobId, (id, count) -> {
            long newCount = (count == null ? 0 : count) + delta;
            if (newCount < 0) {
                logger.log(Level.WARNING, String.format("Outstanding ingest task count for ingest job %d went negative (%d)", id, newCount)); //NON-NLS
                newCount = 0;
            }
            return newCount == 0 ? null : newCount;
        });
    }

    /**
     * Cancels the pending file ingest tasks for an ingest job, where the
     * pending tasks are the file ingest tasks that are in the upstream
     * scheduling queues (batch and streaming) that feed into the queue consumed
     * by the ingest manager's file ingest threads.
     *
     * Note that the "normal" way to cancel an ingest job is to mark the job as
     * cancelled, which causes the execute() methods of the ingest tasks for the
     * job to return immediately when called, leading to flushing all of the
     * tasks for the job out of the ingest task queues by the ingest threads and
     * an orderly progression through IngestTaskTrackingQueue bookkeeping and
     * the ingest job stages to early job completion. However, this method is a
     * cancellation speed booster. For example, it eliminates the creation of
     * what could be a large number of child tasks for both the top level files
     * in the batch root file tasks queue and any directories in the batch root
     * children file tasks queue.
     *
     * @param ingestJobId The ingest job ID.
     */
    synchronized void cancelPendingFileTasksForIngestJob(long ingestJobId) {
        int removed = removeTasksForJob(topLevelFileIngestTasksQueue, ingestJobId);
        removed += removeTasksForJob(batchedFileIngestTasksQueue, ingestJobId);
        removed += removeTasksForJob(streamedFileIngestTasksQueue, ingestJobId);
        adjustOutstandingTasks(ingestJobId, -removed);
    }

    /**
     * Gets the top level files for a data source, such as file system root
     * directories, layout files, and virtual directories.
     *
     * @param dataSource The data source.
     *
     * @return The top level files.
     */
    private static List<AbstractFile> getTopLevelFiles(Content dataSource) {
        List<AbstractFile> topLevelFiles = new ArrayList<>();
        Collection<AbstractFile> rootObjects = dataSource.accept(new GetRootDirectoryVisitor());
        if (rootObjects.isEmpty() && dataSource instanceof AbstractFile) {
            /*
             * The data source is itself a file to be processed.
             */
            topLevelFiles.add((AbstractFile) dataSource);
        } else {
            for (AbstractFile root : rootObjects) {
                List<Content> children;
                try {
                    children = root.getChildren();
                    if (children.isEmpty()) {
                        /*
                         * Add the root object itself, it could be an
                         * unallocated space file, or a child of a volume or an
                         * image.
                         */
                        topLevelFiles.add(root);
                    } else {
                        /*
                         * The root object is a file system root directory, get
                         * the files within it.
                         */
                        for (Content child : children) {
                            if (child instanceof AbstractFile) {
                                topLevelFiles.add((AbstractFile) child);
                            }
                        }
                    }
                } catch (TskCoreException ex) {
                    logger.log(Level.SEVERE, "Could not get children of root to enqueue: " + root.getId() + ": " + root.getName(), ex); //NON-NLS
                }
            }
        }
        return topLevelFiles;
    }

    /**
     * Requests that the file ingest tasks queue consumed by the ingest
     * manager's file ingest threads be refilled with tasks from the upstream
     * file task scheduling queues (streamed and batch). Returns immediately.
     *
     * The refilling is done by a small pool of dedicated feeder threads, which
     * expand directories (this requires case database queries) concurrently
     * and without holding the scheduler's monitor, so the file ingest threads
     * only analyze files. A file system with many small directories otherwise
     * starves the file ingest threads: a single thread expanding one directory
     * at a time cannot keep many of them supplied.
     *
     * Feeders run while the queue is below a high watermark and are started
     * when it is below a low watermark (both proportional to the number of
     * file ingest threads).
     */
    private void refillFileIngestTasksQueue() {
        final int numberOfThreads = Math.max(1, IngestManager.getInstance().getNumberOfFileIngestThreads());
        final int lowWatermark = numberOfThreads * FILE_QUEUE_LOW_WATERMARK_PER_THREAD;
        final int queueSize = fileIngestTasksQueue.size();
        if (queueSize >= lowWatermark || !hasUpstreamFileTasks()) {
            return;
        }
        /*
         * The number of feeders follows demand: the emptier the queue, the
         * more feeders may run, up to one per available processor when the
         * file ingest threads have nothing queued. Feeders exit once the queue
         * reaches the high watermark, and the operating system shares the
         * processors between them and the other busy threads.
         */
        final double shortage = (double) (lowWatermark - queueSize) / lowWatermark;
        final int allowedFeeders = Math.max(1, (int) Math.ceil(Runtime.getRuntime().availableProcessors() * shortage));
        int feeders;
        do {
            feeders = activeFeeders.get();
            if (feeders >= allowedFeeders) {
                return;
            }
        } while (!activeFeeders.compareAndSet(feeders, feeders + 1));
        feederExecutor.execute(() -> feedFileIngestTasksQueue(numberOfThreads));
    }

    /**
     * Moves tasks from the upstream file task scheduling queues into the file
     * ingest tasks queue until it reaches the high watermark or there are no
     * more upstream tasks. Files from the streamed file ingest tasks queue are
     * prioritized. Runs in a feeder thread.
     *
     * @param numberOfThreads The number of file ingest threads.
     */
    private void feedFileIngestTasksQueue(int numberOfThreads) {
        try {
            while (fileIngestTasksQueue.size() < numberOfThreads * FILE_QUEUE_HIGH_WATERMARK_PER_THREAD) {
                FileIngestTask nextTask;
                boolean isStreamedTask;
                synchronized (this) {
                    nextTask = streamedFileIngestTasksQueue.poll();
                    isStreamedTask = (nextTask != null);
                    if (nextTask == null) {
                        if (batchedFileIngestTasksQueue.isEmpty()) {
                            final FileIngestTask topLevelTask = topLevelFileIngestTasksQueue.pollFirst();
                            if (topLevelTask != null) {
                                batchedFileIngestTasksQueue.addLast(topLevelTask);
                            }
                        }
                        nextTask = batchedFileIngestTasksQueue.pollFirst();
                    }
                }
                if (nextTask == null) {
                    /*
                     * Another feeder may still be expanding a directory; it
                     * requests more feeders when it adds directories to the
                     * upstream queue.
                     */
                    break;
                }

                final IngestJobExecutor executor = nextTask.getIngestJobExecutor();
                final int moduleTier = executor.getCurrentModuleTierIndex();
                try {
                    if (isStreamedTask) {
                        moveStreamedTaskToFileQueue(nextTask);
                    } else {
                        expandBatchedTask(nextTask);
                    }
                } catch (RuntimeException ex) {
                    logger.log(Level.SEVERE, String.format("Error scheduling file ingest tasks (file object ID = %d)", nextTask.getFileId()), ex); //NON-NLS
                    adjustOutstandingTasks(executor.getIngestJobId(), -1);
                }

                /*
                 * If the processing of the task just completed the job's
                 * outstanding work (e.g., the last task was filtered out), no
                 * ingest thread will see a task completion for the job, so the
                 * job executor needs to be told to check for tier completion.
                 */
                if (currentTasksAreCompleted(executor.getIngestJobId())) {
                    executor.checkForTierCompletedAfterScheduling(moduleTier);
                }
            }
        } catch (InterruptedException ex) {
            IngestTasksScheduler.logger.log(Level.INFO, "Ingest tasks scheduler interrupted while blocked adding a task to the file level ingest task queue", ex);
            Thread.currentThread().interrupt();
            return;
        } finally {
            activeFeeders.decrementAndGet();
        }
        // Do not lose a refill request made while this feeder was finishing.
        refillFileIngestTasksQueue();
    }

    /**
     * Checks whether there are any file tasks in the upstream file task
     * scheduling queues.
     *
     * @return True or false.
     */
    private synchronized boolean hasUpstreamFileTasks() {
        return !(streamedFileIngestTasksQueue.isEmpty()
                && batchedFileIngestTasksQueue.isEmpty()
                && topLevelFileIngestTasksQueue.isEmpty());
    }

    /**
     * Applies the file filter to a streamed file task (this may require
     * loading the file from the case database) and moves it into the queue for
     * the file ingest threads if it passes. Must NOT be called while holding
     * the scheduler's monitor.
     *
     * @param task The streamed file task.
     *
     * @throws InterruptedException If interrupted while adding to the queue.
     */
    private void moveStreamedTaskToFileQueue(FileIngestTask task) throws InterruptedException {
        if (shouldEnqueueFileTask(task)) {
            fileIngestTasksQueue.putLast(task);
        } else {
            adjustOutstandingTasks(task.getIngestJobExecutor().getIngestJobId(), -1);
        }
    }

    /**
     * Applies the file filter to a batched file task, moving it into the queue
     * for the file ingest threads if it passes, and creates tasks for its
     * children. Children that have children of their own are added to the
     * batched file tasks queue to be expanded later; leaf children that pass
     * the file filter are added directly to the queue for the file ingest
     * threads. All of the required case database queries are done WITHOUT
     * holding the scheduler's monitor.
     *
     * @param task The batched file task.
     *
     * @throws InterruptedException If interrupted while adding to the queue.
     */
    private void expandBatchedTask(FileIngestTask task) throws InterruptedException {
        final IngestJobExecutor executor = task.getIngestJobExecutor();
        final long ingestJobId = executor.getIngestJobId();
        final List<FileIngestTask> tasksForFileQueue = new ArrayList<>();
        final List<FileIngestTask> tasksForBatchQueue = new ArrayList<>();

        if (shouldEnqueueFileTask(task)) {
            tasksForFileQueue.add(task);
        }

        if (!executor.isCancelled()) {
            AbstractFile file = null;
            try {
                file = task.getFile();
                List<Content> children = file.getChildren();
                for (Content child : children) {
                    if (child instanceof AbstractFile) {
                        AbstractFile childFile = (AbstractFile) child;
                        FileIngestTask childTask = new FileIngestTask(executor, childFile);
                        if (childFile.hasChildren()) {
                            tasksForBatchQueue.add(childTask);
                        } else if (shouldEnqueueFileTask(childTask)) {
                            tasksForFileQueue.add(childTask);
                        }
                    }
                }
            } catch (TskCoreException ex) {
                if (file != null) {
                    logger.log(Level.SEVERE, String.format("Error getting the children of %s (object ID = %d)", file.getName(), file.getId()), ex); //NON-NLS
                } else {
                    logger.log(Level.SEVERE, "Error loading file with object ID = {0}", task.getFileId()); //NON-NLS
                }
            }
        }

        /*
         * Account for the new tasks and the removal of the expanded task from
         * the upstream queues in one atomic adjustment, then publish the
         * tasks. If the task itself was added to the file queue, it remains
         * outstanding, which is accounted for by its inclusion in the list.
         */
        adjustOutstandingTasks(ingestJobId, tasksForFileQueue.size() + tasksForBatchQueue.size() - 1);
        if (!tasksForBatchQueue.isEmpty()) {
            synchronized (this) {
                batchedFileIngestTasksQueue.addAll(tasksForBatchQueue);
            }
            // There is more to expand; get more feeders working if needed.
            refillFileIngestTasksQueue();
        }
        for (int i = 0; i < tasksForFileQueue.size(); i++) {
            try {
                fileIngestTasksQueue.putLast(tasksForFileQueue.get(i));
            } catch (InterruptedException ex) {
                adjustOutstandingTasks(ingestJobId, -(tasksForFileQueue.size() - i));
                throw ex;
            }
        }
    }


    /**
     * Evaluates the file for a file ingest task to determine whether or not the
     * file should be processed and therefore whether or not the task should be
     * enqueued. The evaluation includes applying the file filter for the task's
     * parent ingest job.
     *
     * @param task The task.
     *
     * @return True or false.
     */
    private static boolean shouldEnqueueFileTask(final FileIngestTask task) {
        AbstractFile file;
        try {
            file = task.getFile();
        } catch (TskCoreException ex) {
            logger.log(Level.SEVERE, "Error loading file with ID {0}", task.getFileId());
            return false;
        }

        /*
         * Skip the task if the file is actually the pseudo-file for the parent
         * or current directory.
         */
        String fileName = file.getName();

        if (fileName.equals(".") || fileName.equals("..")) {
            return false;
        }

        /*
         * Ensures that all directories, files which are members of the ingest
         * file filter, and unallocated blocks (when processUnallocated is
         * enabled) all continue to be processed. AbstractFiles which do not
         * meet one of these criteria will be skipped.
         *
         * An additional check to see if unallocated space should be processed
         * is part of the FilesSet.fileIsMemberOf() method.
         *
         * This code may need to be updated when
         * TSK_DB_FILES_TYPE_ENUM.UNUSED_BLOCKS comes into use by Autopsy.
         */
        if (!file.isDir() && !shouldBeCarved(task) && !fileAcceptedByFilter(task)) {
            return false;
        }

        /*
         * Skip the task if the file is one of a select group of special, large
         * NTFS or FAT file system files.
         */
        if (file instanceof org.sleuthkit.datamodel.File) {
            final org.sleuthkit.datamodel.File f = (org.sleuthkit.datamodel.File) file;

            /*
             * Only a file with a low meta-address whose name has the form
             * "$Name:attribute" can be skipped. Test these in-memory
             * properties first so that the file system and parent directory
             * database queries below are only done for the handful of files
             * that could actually be skipped.
             */
            final String candidateName = f.getName();
            if (f.getMetaAddr() >= 32 || candidateName.isEmpty() || candidateName.charAt(0) != '$' || !candidateName.contains(":")) {
                return true;
            }

            /*
             * Get the type of the file system, if any, that owns the file.
             */
            TskData.TSK_FS_TYPE_ENUM fsType = TskData.TSK_FS_TYPE_ENUM.TSK_FS_TYPE_UNSUPP;
            try {
                FileSystem fs = f.getFileSystem();
                if (fs != null) {
                    fsType = fs.getFsType();
                }
            } catch (TskCoreException ex) {
                logger.log(Level.SEVERE, "Error querying file system for " + f, ex); //NON-NLS
            }

            /*
             * If the file system is not NTFS or FAT, don't skip the file.
             */
            if ((fsType.getValue() & FAT_NTFS_FLAGS) == 0) {
                return true;
            }

            /*
             * Find out whether the file is in a root directory.
             */
            boolean isInRootDir = false;
            try {
                AbstractFile parent = f.getParentDirectory();
                if (parent == null) {
                    isInRootDir = true;
                } else {
                    isInRootDir = parent.isRoot();
                }
            } catch (TskCoreException ex) {
                logger.log(Level.WARNING, "Error querying parent directory for" + f.getName(), ex); //NON-NLS
            }

            /*
             * If the file is in the root directory of an NTFS or FAT file
             * system, check its meta-address and check its name for the '$'
             * character and a ':' character (not a default attribute).
             */
            if (isInRootDir && f.getMetaAddr() < 32) {
                String name = f.getName();
                if (name.length() > 0 && name.charAt(0) == '$' && name.contains(":")) {
                    return false;
                }
            }
        }

        return true;
    }

    /**
     * Checks whether or not a file should be carved for an ingest job.
     *
     * @param task The file ingest task for the file.
     *
     * @return True or false.
     */
    private static boolean shouldBeCarved(final FileIngestTask task) {
        try {
            AbstractFile file = task.getFile();
            return task.getIngestJobExecutor().shouldProcessUnallocatedSpace() && file.getType().equals(TskData.TSK_DB_FILES_TYPE_ENUM.UNALLOC_BLOCKS);
        } catch (TskCoreException ex) {
            return false;
        }
    }

    /**
     * Checks whether or not a file is accepted (passes) the file filter for an
     * ingest job.
     *
     * @param task The file ingest task for the file.
     *
     * @return True or false.
     */
    private static boolean fileAcceptedByFilter(final FileIngestTask task) {
        try {
            AbstractFile file = task.getFile();
            return !(task.getIngestJobExecutor().getFileIngestFilter().fileIsMemberOf(file) == null);
        } catch (TskCoreException ex) {
            return false;
        }
    }

    /**
     * Checks whether or not a collection of ingest tasks includes a task for a
     * given ingest job.
     *
     * @param tasks       The tasks.
     * @param ingestJobId The ingest job ID.
     *
     * @return True if there are no tasks for the job, false otherwise.
     */
    synchronized private static boolean hasTasksForJob(Collection<? extends IngestTask> tasks, long ingestJobId) {
        for (IngestTask task : tasks) {
            if (task.getIngestJobExecutor().getIngestJobId() == ingestJobId) {
                return true;
            }
        }
        return false;
    }

    /**
     * Removes all of the ingest tasks associated with an ingest job from a
     * collection of tasks.
     *
     * @param tasks       The tasks.
     * @param ingestJobId The ingest job ID.
     */
    private static int removeTasksForJob(Collection<? extends IngestTask> tasks, long ingestJobId) {
        int removed = 0;
        Iterator<? extends IngestTask> iterator = tasks.iterator();
        while (iterator.hasNext()) {
            IngestTask task = iterator.next();
            if (task.getIngestJobExecutor().getIngestJobId() == ingestJobId) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }

    /**
     * Counts the number of ingest tasks in a collection of tasks for a given
     * ingest job.
     *
     * @param tasks       The tasks.
     * @param ingestJobId The ingest job ID.
     *
     * @return The count.
     */
    private static int countTasksForJob(Collection<? extends IngestTask> tasks, long ingestJobId) {
        int count = 0;
        for (IngestTask task : tasks) {
            if (task.getIngestJobExecutor().getIngestJobId() == ingestJobId) {
                count++;
            }
        }
        return count;
    }

    /**
     * Returns a snapshot of the states of the tasks in progress for an ingest
     * job.
     *
     * @param ingestJobId The ingest job ID.
     *
     * @return The snaphot.
     */
    synchronized IngestTasksSnapshot getTasksSnapshotForJob(long ingestJobId) {
        return new IngestTasksSnapshot(
                ingestJobId,
                dataSourceIngestTasksQueue.countQueuedTasksForJob(ingestJobId),
                countTasksForJob(topLevelFileIngestTasksQueue, ingestJobId),
                countTasksForJob(batchedFileIngestTasksQueue, ingestJobId),
                fileIngestTasksQueue.countQueuedTasksForJob(ingestJobId),
                countTasksForJob(streamedFileIngestTasksQueue, ingestJobId),
                artifactIngestTasksQueue.countQueuedTasksForJob(ingestJobId),
                resultIngestTasksQueue.countQueuedTasksForJob(ingestJobId),
                dataSourceIngestTasksQueue.countRunningTasksForJob(ingestJobId) + fileIngestTasksQueue.countRunningTasksForJob(ingestJobId) + artifactIngestTasksQueue.countRunningTasksForJob(ingestJobId) + resultIngestTasksQueue.countRunningTasksForJob(ingestJobId)
        );
    }

    /**
     * Prioritizes tasks for the root directories file ingest tasks queue (file
     * system root directories, layout files and virtual directories).
     */
    private static class RootDirectoryTaskComparator implements Comparator<FileIngestTask> {

        @Override
        public int compare(FileIngestTask q1, FileIngestTask q2) {
            /*
             * In practice the case where one or both calls to getFile() fails
             * should never occur since such tasks would not be added to the
             * queue.
             */
            AbstractFile file1 = null;
            AbstractFile file2 = null;
            try {
                file1 = q1.getFile();
            } catch (TskCoreException ex) {
                /*
                 * Do nothing - the exception has been logged elsewhere
                 */
            }

            try {
                file2 = q2.getFile();
            } catch (TskCoreException ex) {
                /*
                 * Do nothing - the exception has been logged elsewhere
                 */
            }

            if (file1 == null) {
                if (file2 == null) {
                    return Long.compare(q2.getFileId(), q1.getFileId());
                } else {
                    return 1;
                }
            } else if (file2 == null) {
                return -1;
            }

            AbstractFilePriority.Priority p1 = AbstractFilePriority.getPriority(file1);
            AbstractFilePriority.Priority p2 = AbstractFilePriority.getPriority(file2);
            if (p1 == p2) {
                return Long.compare(file2.getId(), file1.getId());
            } else {
                return p2.ordinal() - p1.ordinal();
            }
        }

        /**
         * Used to prioritize file ingest tasks in the root tasks queue so that
         * user content is processed first.
         */
        private static class AbstractFilePriority {

            private AbstractFilePriority() {
            }

            enum Priority {

                LAST, LOW, MEDIUM, HIGH
            }

            static final List<Pattern> LAST_PRI_PATHS = new ArrayList<>();

            static final List<Pattern> LOW_PRI_PATHS = new ArrayList<>();

            static final List<Pattern> MEDIUM_PRI_PATHS = new ArrayList<>();

            static final List<Pattern> HIGH_PRI_PATHS = new ArrayList<>();

            /*
             * Prioritize root directory folders based on the assumption that we
             * are looking for user content. Other types of investigations may
             * want different priorities.
             */
            static {
                // these files have no structure, so they go last
                //unalloc files are handled as virtual files in getPriority()
                //LAST_PRI_PATHS.schedule(Pattern.compile("^\\$Unalloc", Pattern.CASE_INSENSITIVE));
                //LAST_PRI_PATHS.schedule(Pattern.compile("^\\Unalloc", Pattern.CASE_INSENSITIVE));
                LAST_PRI_PATHS.add(Pattern.compile("^pagefile", Pattern.CASE_INSENSITIVE));
                LAST_PRI_PATHS.add(Pattern.compile("^hiberfil", Pattern.CASE_INSENSITIVE));
                // orphan files are often corrupt and windows does not typically have
                // user content, so put them towards the bottom
                LOW_PRI_PATHS.add(Pattern.compile("^\\$OrphanFiles", Pattern.CASE_INSENSITIVE));
                LOW_PRI_PATHS.add(Pattern.compile("^Windows", Pattern.CASE_INSENSITIVE));
                // all other files go into the medium category too
                MEDIUM_PRI_PATHS.add(Pattern.compile("^Program Files", Pattern.CASE_INSENSITIVE));
                // user content is top priority
                HIGH_PRI_PATHS.add(Pattern.compile("^Users", Pattern.CASE_INSENSITIVE));
                HIGH_PRI_PATHS.add(Pattern.compile("^Documents and Settings", Pattern.CASE_INSENSITIVE));
                HIGH_PRI_PATHS.add(Pattern.compile("^home", Pattern.CASE_INSENSITIVE));
                HIGH_PRI_PATHS.add(Pattern.compile("^ProgramData", Pattern.CASE_INSENSITIVE));
            }

            /**
             * Get the enabled priority for a given file.
             *
             * @param abstractFile
             *
             * @return
             */
            static AbstractFilePriority.Priority getPriority(final AbstractFile abstractFile) {
                if (!abstractFile.getType().equals(TskData.TSK_DB_FILES_TYPE_ENUM.FS)) {
                    //quickly filter out unstructured content
                    //non-fs virtual files and dirs, such as representing unalloc space
                    return AbstractFilePriority.Priority.LAST;
                }
                //determine the fs files priority by name
                final String path = abstractFile.getName();
                if (path == null) {
                    return AbstractFilePriority.Priority.MEDIUM;
                }
                for (Pattern p : HIGH_PRI_PATHS) {
                    Matcher m = p.matcher(path);
                    if (m.find()) {
                        return AbstractFilePriority.Priority.HIGH;
                    }
                }
                for (Pattern p : MEDIUM_PRI_PATHS) {
                    Matcher m = p.matcher(path);
                    if (m.find()) {
                        return AbstractFilePriority.Priority.MEDIUM;
                    }
                }
                for (Pattern p : LOW_PRI_PATHS) {
                    Matcher m = p.matcher(path);
                    if (m.find()) {
                        return AbstractFilePriority.Priority.LOW;
                    }
                }
                for (Pattern p : LAST_PRI_PATHS) {
                    Matcher m = p.matcher(path);
                    if (m.find()) {
                        return AbstractFilePriority.Priority.LAST;
                    }
                }
                //default is medium
                return AbstractFilePriority.Priority.MEDIUM;
            }
        }
    }

    /**
     * A blocking ingest task queue for the ingest manager's ingest threads that
     * keeps track of the number of tasks that are queued and in progress for
     * each ingest job.
     *
     * The counts are kept in concurrent maps instead of lists of tasks, so
     * that taking a task, completing a task and querying the counts for a job
     * are all constant time operations that do not require a monitor shared
     * by all of the ingest threads.
     */
    @ThreadSafe
    private class IngestTaskTrackingQueue implements BlockingIngestTaskQueue {

        private final BlockingDeque<IngestTask> taskQueue = new LinkedBlockingDeque<>();
        private final ConcurrentHashMap<Long, Integer> queuedTaskCounts = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Long, Integer> runningTaskCounts = new ConcurrentHashMap<>();

        private void adjustCount(ConcurrentHashMap<Long, Integer> counts, IngestTask task, int delta) {
            counts.compute(task.getIngestJobExecutor().getIngestJobId(), (id, count) -> {
                int newCount = (count == null ? 0 : count) + delta;
                return newCount <= 0 ? null : newCount;
            });
        }

        /**
         * Adds an ingest task to the front of the queue, blocking if the queue
         * is full.
         *
         * @param task The ingest task.
         *
         * @throws InterruptedException If the thread adding the task is
         *                              interrupted while blocked on a queue
         *                              full condition.
         */
        void putFirst(IngestTask task) throws InterruptedException {
            adjustCount(queuedTaskCounts, task, 1);
            try {
                this.taskQueue.putFirst(task);
            } catch (InterruptedException ex) {
                adjustCount(queuedTaskCounts, task, -1);
                throw ex;
            }
        }

        /**
         * Adds an ingest task to the back of the queue, blocking if the queue
         * is full.
         *
         * @param task The ingest task.
         *
         * @throws InterruptedException If the thread adding the task is
         *                              interrupted while blocked on a queue
         *                              full condition.
         */
        void putLast(IngestTask task) throws InterruptedException {
            adjustCount(queuedTaskCounts, task, 1);
            try {
                this.taskQueue.putLast(task);
            } catch (InterruptedException ex) {
                adjustCount(queuedTaskCounts, task, -1);
                throw ex;
            }
        }

        /**
         * Gets the next ingest task in the queue, blocking if the queue is
         * empty.
         *
         * @return The next ingest task in the queue.
         *
         * @throws InterruptedException If the thread getting the task is
         *                              interrupted while blocked on a queue
         *                              empty condition.
         */
        @Override
        public IngestTask getNextTask() throws InterruptedException {
            IngestTask task = taskQueue.takeFirst();
            // Count the task as running before it stops being counted as queued.
            adjustCount(runningTaskCounts, task, 1);
            adjustCount(queuedTaskCounts, task, -1);
            return task;
        }

        /**
         * Checks whether the queue is empty.
         *
         * @return True or false.
         */
        boolean isEmpty() {
            return taskQueue.isEmpty();
        }

        /**
         * Gets the number of tasks in the queue.
         *
         * @return The number of queued tasks.
         */
        int size() {
            return taskQueue.size();
        }

        /**
         * Handles the completion of an ingest task by removing it from the
         * tasks in progress count.
         *
         * @param task The completed task.
         */
        void taskCompleted(IngestTask task) {
            adjustCount(runningTaskCounts, task, -1);
        }

        /**
         * Checks whether there are any ingest tasks are queued and/or running
         * for a given ingest job.
         *
         * @param ingestJobId The ingest job ID.
         *
         * @return True or false.
         */
        boolean hasTasksForJob(long ingestJobId) {
            return runningTaskCounts.containsKey(ingestJobId) || queuedTaskCounts.containsKey(ingestJobId);
        }

        /**
         * Gets a count of the queued ingest tasks for a given ingest job.
         *
         * @param ingestJobId The ingest job ID.
         *
         * @return The count.
         */
        int countQueuedTasksForJob(long ingestJobId) {
            return queuedTaskCounts.getOrDefault(ingestJobId, 0);
        }

        /**
         * Gets a count of the running ingest tasks for a given ingest job.
         *
         * @param ingestJobId The ingest job ID.
         *
         * @return The count.
         */
        int countRunningTasksForJob(long ingestJobId) {
            return runningTaskCounts.getOrDefault(ingestJobId, 0);
        }

    }

    /**
     * A snapshot of the sizes of the ingest task lists and queues for a given
     * ingest job.
     */
    static final class IngestTasksSnapshot implements Serializable {

        private static final long serialVersionUID = 1L;
        private final long ingestJobId;
        private final long dataSourceQueueSize;
        private final long rootQueueSize;
        private final long dirQueueSize;
        private final long fileQueueSize;
        private final long inProgressListSize;
        private final long streamedFileQueueSize;
        private final long artifactsQueueSize;
        private final long resultsQueueSize;

        /**
         * Constructs a snapshot of the sizes of the ingest task lists and
         * queues for a given ingest job.
         *
         * @param ingestJobId           The ingest job ID.
         * @param dataSourceQueueSize   The number of queued ingest tasks for
         *                              data sources.
         * @param rootQueueSize         The number of queued ingest tasks for
         *                              "root" file system objects.
         * @param dirQueueSize          The number of queued ingest tasks for
         *                              directories.
         * @param fileQueueSize         The number of queued ingest tasks for
         *                              files.
         * @param inProgressListSize    The number of ingest tasks in progress.
         * @param streamedFileQueueSize The number of queued ingest tasks for
         *                              streamed files.
         * @param artifactsQueueSize    The number of queued ingest tasks for
         *                              data artifacts.
         * @param resultsQueueSize      The number of queued ingest tasks for
         *                              analysis results.
         */
        IngestTasksSnapshot(long ingestJobId, long dataSourceQueueSize, long rootQueueSize, long dirQueueSize, long fileQueueSize, long streamedFileQueueSize, long artifactsQueueSize, long resultsQueueSize, long inProgressListSize) {
            this.ingestJobId = ingestJobId;
            this.dataSourceQueueSize = dataSourceQueueSize;
            this.rootQueueSize = rootQueueSize;
            this.dirQueueSize = dirQueueSize;
            this.fileQueueSize = fileQueueSize;
            this.streamedFileQueueSize = streamedFileQueueSize;
            this.artifactsQueueSize = artifactsQueueSize;
            this.resultsQueueSize = resultsQueueSize;
            this.inProgressListSize = inProgressListSize;
        }

        /**
         * Gets the ingest job ID of the ingest job for which this snapshot was
         * created.
         *
         * @return The ingest job ID.
         */
        long getIngestJobId() {
            return ingestJobId;
        }

        /**
         * Gets the number of file ingest tasks for this job that are in the
         * file system root objects queue.
         *
         * @return The tasks count.
         */
        long getRootQueueSize() {
            return rootQueueSize;
        }

        /**
         * Gets the number of file ingest tasks for this job that are in the
         * ditrectories queue.
         *
         * @return The tasks count.
         */
        long getDirQueueSize() {
            return dirQueueSize;
        }

        /**
         * Gets the number of file ingest tasks for this job that are in the
         * files queue.
         *
         * @return The tasks count.
         */
        long getFileQueueSize() {
            return fileQueueSize;
        }

        /**
         * Gets the number of file ingest tasks for this job that are in the
         * streamed files queue.
         *
         * @return The tasks count.
         */
        long getStreamedFilesQueueSize() {
            return streamedFileQueueSize;
        }

        /**
         * Gets the number of data source ingest tasks for this job that are in
         * the data sources queue.
         *
         * @return The tasks count.
         */
        long getDataSourceQueueSize() {
            return dataSourceQueueSize;
        }

        /**
         * Gets the number of data artifact ingest tasks for this job that are
         * in the data artifacts queue.
         *
         * @return The tasks count.
         */
        long getArtifactsQueueSize() {
            return artifactsQueueSize;
        }

        /**
         * Gets the number of analysis result ingest tasks for this job that are
         * in the analysis results queue.
         *
         * @return The tasks count.
         */
        long getResultsQueueSize() {
            return resultsQueueSize;
        }

        /**
         * Gets the number of ingest tasks for this job that are in the tasks in
         * progress list.
         *
         * @return The tasks count.
         */
        long getProgressListSize() {
            return inProgressListSize;
        }

    }

}
