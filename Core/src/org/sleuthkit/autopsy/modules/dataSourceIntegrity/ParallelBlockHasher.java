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
package org.sleuthkit.autopsy.modules.dataSourceIntegrity;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/**
 * Computes message digests of a large source, such as a disk image, faster than
 * one thread that reads a block and then hashes it. Several threads read blocks
 * at once, and each digest has a thread of its own that takes the blocks in
 * order. The result is the same as feeding the digests the blocks one after the
 * other.
 *
 * Reading, which for compressed images includes decompression, is the slow
 * part, so it is spread over the reader threads. At most a fixed number of
 * blocks are in memory at any time, so a fast reader cannot run far ahead of
 * the digests.
 */
final class ParallelBlockHasher {

    /** Where the blocks come from. Must allow concurrent reads. */
    interface BlockSource {

        /**
         * @return The number of bytes read, which is less than length only at
         *         the end of the source.
         */
        int read(byte[] buffer, long offset, int length) throws Exception;
    }

    /** A block could not be read. */
    static final class BlockReadException extends Exception {

        private static final long serialVersionUID = 1L;
        private final long blockIndex;

        BlockReadException(long blockIndex, Throwable cause) {
            super("Error reading block " + blockIndex, cause);
            this.blockIndex = blockIndex;
        }

        long getBlockIndex() {
            return blockIndex;
        }
    }

    private static final class Block {

        final byte[] data;
        final int length;
        final AtomicInteger digestsLeft;

        Block(byte[] data, int length, int digests) {
            this.data = data;
            this.length = length;
            this.digestsLeft = new AtomicInteger(digests);
        }
    }

    private ParallelBlockHasher() {
    }

    /**
     * Updates the digests with the whole source.
     *
     * @param source    Where to read from.
     * @param size      The number of bytes to hash.
     * @param blockSize The size of the blocks read, in bytes.
     * @param digests   The digests to update.
     * @param readers   The number of threads that read.
     * @param cancelled Tells if the work should stop.
     * @param progress  Told how many blocks all of the digests have taken.
     *                  Called on the calling thread.
     *
     * @return True if all of the source was hashed, false if cancelled.
     *
     * @throws BlockReadException   If a block could not be read.
     * @throws InterruptedException If the calling thread was interrupted.
     */
    static boolean hash(BlockSource source, long size, int blockSize, List<MessageDigest> digests, int readers,
            BooleanSupplier cancelled, LongConsumer progress) throws BlockReadException, InterruptedException {
        long blocks = (size + blockSize - 1) / blockSize;
        if (blocks == 0 || digests.isEmpty()) {
            return true;
        }
        int bufferCount = readers * 4 + digests.size();
        BlockingQueue<byte[]> free = new ArrayBlockingQueue<>(bufferCount);
        for (int i = 0; i < bufferCount; i++) {
            free.add(new byte[blockSize]);
        }
        List<BlockingQueue<CompletableFuture<Block>>> queues = new ArrayList<>();
        for (int i = 0; i < digests.size(); i++) {
            queues.add(new LinkedBlockingQueue<>());
        }

        AtomicLong failedBlock = new AtomicLong(-1);
        AtomicLong failureCount = new AtomicLong();
        Throwable[] failure = new Throwable[1];
        boolean[] stop = new boolean[1];
        Object lock = new Object();
        AtomicLong[] done = new AtomicLong[digests.size()];
        ExecutorService readPool = Executors.newFixedThreadPool(readers, namedThreads("Integrity-read"));
        ExecutorService hashPool = Executors.newFixedThreadPool(digests.size(), namedThreads("Integrity-hash"));
        List<java.util.concurrent.Future<?>> hashing = new ArrayList<>();
        try {
            for (int d = 0; d < digests.size(); d++) {
                done[d] = new AtomicLong();
                MessageDigest digest = digests.get(d);
                BlockingQueue<CompletableFuture<Block>> queue = queues.get(d);
                AtomicLong count = done[d];
                hashing.add(hashPool.submit(() -> {
                    for (long i = 0; i < blocks; i++) {
                        CompletableFuture<Block> next;
                        while ((next = queue.poll(50, TimeUnit.MILLISECONDS)) == null) {
                            if (isStopped(lock, stop)) {
                                return null;
                            }
                        }
                        Block block;
                        try {
                            while (true) {
                                try {
                                    block = next.get(50, TimeUnit.MILLISECONDS);
                                    break;
                                } catch (java.util.concurrent.TimeoutException notYet) {
                                    if (isStopped(lock, stop)) {
                                        return null;
                                    }
                                }
                            }
                        } catch (ExecutionException ex) {
                            return null; // Reported by the read task.
                        }
                        digest.update(block.data, 0, block.length);
                        if (block.digestsLeft.decrementAndGet() == 0) {
                            free.add(block.data);
                        }
                        count.incrementAndGet();
                    }
                    return null;
                }));
            }

            long reported = -1;
            for (long i = 0; i < blocks; i++) {
                byte[] buffer;
                while ((buffer = free.poll(50, TimeUnit.MILLISECONDS)) == null) {
                    if (cancelled.getAsBoolean() || isStopped(lock, stop)) {
                        break;
                    }
                    reported = report(done, progress, reported);
                }
                if (buffer == null || cancelled.getAsBoolean() || isStopped(lock, stop)) {
                    break;
                }
                reported = report(done, progress, reported);
                CompletableFuture<Block> future = new CompletableFuture<>();
                for (BlockingQueue<CompletableFuture<Block>> queue : queues) {
                    queue.add(future);
                }
                long index = i;
                byte[] target = buffer;
                long offset = i * (long) blockSize;
                int length = (int) Math.min(blockSize, size - offset);
                readPool.execute(() -> {
                    try {
                        int read = source.read(target, offset, length);
                        future.complete(new Block(target, Math.max(read, 0), digests.size()));
                    } catch (Throwable ex) {
                        synchronized (lock) {
                            if (failureCount.getAndIncrement() == 0 || index < failedBlock.get()) {
                                failedBlock.set(index);
                                failure[0] = ex;
                            }
                            stop[0] = true;
                        }
                        future.completeExceptionally(ex);
                    }
                });
            }

            for (java.util.concurrent.Future<?> task : hashing) {
                while (true) {
                    try {
                        task.get(100, TimeUnit.MILLISECONDS);
                        break;
                    } catch (java.util.concurrent.TimeoutException notYet) {
                        reported = report(done, progress, reported);
                        if (cancelled.getAsBoolean()) {
                            synchronized (lock) {
                                stop[0] = true;
                            }
                        }
                    } catch (ExecutionException ex) {
                        synchronized (lock) {
                            if (failure[0] == null) {
                                failure[0] = ex.getCause();
                                failedBlock.set(0);
                            }
                            stop[0] = true;
                        }
                        break;
                    }
                }
            }
            report(done, progress, reported);

            synchronized (lock) {
                if (failure[0] != null) {
                    throw new BlockReadException(failedBlock.get(), failure[0]);
                }
            }
            if (cancelled.getAsBoolean()) {
                return false;
            }
            for (AtomicLong count : done) {
                if (count.get() != blocks) {
                    return false;
                }
            }
            return true;
        } finally {
            synchronized (lock) {
                stop[0] = true;
            }
            readPool.shutdownNow();
            hashPool.shutdownNow();
            readPool.awaitTermination(30, TimeUnit.SECONDS);
            hashPool.awaitTermination(30, TimeUnit.SECONDS);
        }
    }

    private static boolean isStopped(Object lock, boolean[] stop) {
        synchronized (lock) {
            return stop[0];
        }
    }

    /** Reports the blocks that every digest has taken, if that changed. */
    private static long report(AtomicLong[] done, LongConsumer progress, long reported) {
        long least = Long.MAX_VALUE;
        for (AtomicLong count : done) {
            least = Math.min(least, count.get());
        }
        if (least != reported) {
            progress.accept(least);
        }
        return least;
    }

    private static java.util.concurrent.ThreadFactory namedThreads(String prefix) {
        AtomicInteger number = new AtomicInteger();
        return task -> {
            Thread thread = new Thread(task, prefix + "-" + number.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
