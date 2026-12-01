/*
 * Autopsy Forensic Browser
 *
 * Copyright 2018 Basis Technology Corp.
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
package org.sleuthkit.autopsy.modules.encryptiondetection;

import java.io.IOException;
import java.io.InputStream;
import org.openide.util.NbBundle;
import org.sleuthkit.autopsy.ingest.IngestJobContext;
import org.sleuthkit.autopsy.ingest.IngestModule;
import org.sleuthkit.datamodel.ReadContentInputStream;
import org.sleuthkit.datamodel.Content;

/**
 * Class containing common methods concerning the Encryption Detection module.
 */
final class EncryptionDetectionTools {

    private static final double ONE_OVER_LOG2 = 1.4426950408889634073599246810019; // (1 / log(2))
    private static final int BYTE_OCCURENCES_BUFFER_SIZE = 256;
    private static final int READ_BUFFER_SIZE = 1024 * 1024;
    static final double MINIMUM_ENTROPY_INPUT_RANGE_MIN = 6.0;
    static final double MINIMUM_ENTROPY_INPUT_RANGE_MAX = 8.0;
    static final int MINIMUM_FILE_SIZE_INPUT_RANGE_MIN = 1;

    @NbBundle.Messages({
        "EncryptionDetectionTools.errorMessage.minimumEntropyInput=Minimum entropy input must be a number between 6.0 and 8.0."
    })
    /**
     * Check if the minimum entropy setting is in the accepted range for this
     * module.
     */
    static void validateMinEntropyValue(double minimumEntropy) throws IngestModule.IngestModuleException {
        if (minimumEntropy < MINIMUM_ENTROPY_INPUT_RANGE_MIN || minimumEntropy > MINIMUM_ENTROPY_INPUT_RANGE_MAX) {
            throw new IngestModule.IngestModuleException(Bundle.EncryptionDetectionTools_errorMessage_minimumEntropyInput());
        }
    }

    @NbBundle.Messages({
        "EncryptionDetectionTools.errorMessage.minimumFileSizeInput=Minimum file size input must be an integer (in megabytes) of 1 or greater."
    })
    /**
     * Check if the minimum file size setting is in the accepted range for this
     * module.
     */
    static void validateMinFileSizeValue(int minimumFileSize) throws IngestModule.IngestModuleException {
        if (minimumFileSize < MINIMUM_FILE_SIZE_INPUT_RANGE_MIN) {
            throw new IngestModule.IngestModuleException(Bundle.EncryptionDetectionTools_errorMessage_minimumFileSizeInput());
        }
    }


    /**
     * Calculate the entropy of the content. The result is used to qualify the
     * content as possibly encrypted.
     *
     * @param content The content to be calculated against.
     * @param context The ingest job context for cancellation checks
     *
     * @return The entropy of the content.
     *
     * @throws ReadContentInputStreamException If there is a failure reading
     *                                         from the InputStream.
     * @throws IOException                     If there is a failure closing or
     *                                         reading from the InputStream.
     */
    static double calculateEntropy(Content content, IngestJobContext context) throws ReadContentInputStream.ReadContentInputStreamException, IOException {
        /*
         * Logic in this method is based on
         * https://github.com/willjasen/entropy/blob/master/entropy.java
         */

        try (InputStream in = new ReadContentInputStream(content)) {
            /*
             * Determine the number of times each byte value appears. Content
             * is read in large blocks (instead of one synchronized read() call
             * per byte) and counted into four interleaved long histograms,
             * which breaks the store-to-load dependency on repeated byte
             * values and cannot overflow for inputs larger than 2 GB.
             */
            final byte[] buffer = new byte[READ_BUFFER_SIZE];
            final long[] h0 = new long[BYTE_OCCURENCES_BUFFER_SIZE];
            final long[] h1 = new long[BYTE_OCCURENCES_BUFFER_SIZE];
            final long[] h2 = new long[BYTE_OCCURENCES_BUFFER_SIZE];
            final long[] h3 = new long[BYTE_OCCURENCES_BUFFER_SIZE];
            long totalBytesRead = 0;
            int bytesRead;
            while ((bytesRead = in.read(buffer, 0, buffer.length)) != -1) {
                int i = 0;
                final int unrolledEnd = bytesRead & ~3;
                for (; i < unrolledEnd; i += 4) {
                    h0[buffer[i] & 0xFF]++;
                    h1[buffer[i + 1] & 0xFF]++;
                    h2[buffer[i + 2] & 0xFF]++;
                    h3[buffer[i + 3] & 0xFF]++;
                }
                for (; i < bytesRead; i++) {
                    h0[buffer[i] & 0xFF]++;
                }
                totalBytesRead += bytesRead;

                // Cancellation check once per block
                if (context.dataSourceIngestIsCancelled() || context.fileIngestIsCancelled()) {
                    return 0;
                }
            }

            if (totalBytesRead == 0) {
                return 0;
            }

            /*
             * Calculate the entropy based on the byte occurence counts.
             */
            final double dataLength = totalBytesRead;
            double entropyAccumulator = 0;
            for (int i = 0; i < BYTE_OCCURENCES_BUFFER_SIZE; i++) {
                long count = h0[i] + h1[i] + h2[i] + h3[i];
                if (count > 0) {
                    double byteProbability = count / dataLength;
                    entropyAccumulator += (byteProbability * Math.log(byteProbability) * ONE_OVER_LOG2);
                }
            }

            return -entropyAccumulator;
        }
    }
    
    /**
     * Private constructor for Encryption Detection Tools class.
     */
    private EncryptionDetectionTools() {
    }
}
