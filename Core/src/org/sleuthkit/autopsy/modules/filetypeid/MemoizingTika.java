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
package org.sleuthkit.autopsy.modules.filetypeid;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.logging.Level;
import org.apache.tika.Tika;
import org.apache.tika.detect.CompositeDetector;
import org.apache.tika.detect.Detector;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.mime.MediaType;
import org.apache.tika.mime.MimeType;
import org.apache.tika.mime.MimeTypeException;
import org.apache.tika.mime.MimeTypes;
import org.sleuthkit.autopsy.coreutils.Logger;

/**
 * Makes a Tika that detects the type of a file once from its bytes when asked
 * twice about the same content.
 *
 * Detecting a type with Tika evaluates, for the first bytes of the content, all
 * of its byte patterns, which is most of the work. The file type detector asks
 * twice, first for the type found in the content alone and then, if there is
 * one, for the type found with the file name as a hint. The second question
 * evaluated the patterns again on the same bytes.
 *
 * This replaces, in the chain of Tika's detectors, the one that evaluates the
 * patterns with a copy that remembers the answer of its last evaluation in each
 * thread. The copy follows the same steps as Tika 3.0.0 (the class is final,
 * so it cannot be overridden), and the other detectors are those of Tika. If
 * the copy cannot be made, the standard Tika is used.
 */
final class MemoizingTika {

    private static final Logger logger = Logger.getLogger(MemoizingTika.class.getName());

    private MemoizingTika() {
    }

    /**
     * @return A Tika for detecting types.
     */
    static Tika create() {
        Tika standard = new Tika();
        try {
            Detector detector = standard.getDetector();
            if (detector instanceof CompositeDetector) {
                List<Detector> detectors = new ArrayList<>(((CompositeDetector) detector).getDetectors());
                int found = -1;
                for (int i = 0; i < detectors.size(); i++) {
                    if (detectors.get(i) instanceof MimeTypes) {
                        if (found >= 0) {
                            throw new IllegalStateException("More than one pattern detector");
                        }
                        found = i;
                    }
                }
                if (found >= 0) {
                    MimeTypes types = (MimeTypes) detectors.get(found);
                    detectors.set(found, new Memoizing(types));
                    return new Tika(new CompositeDetector(types.getMediaTypeRegistry(), detectors), standard.getParser());
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            logger.log(Level.WARNING, "Could not make the faster file type detection, using the standard one", ex); //NON-NLS
        }
        return standard;
    }

    /**
     * Does what MimeTypes.detect() of Tika 3.0.0 does, evaluating the byte
     * patterns once for the same bytes in a thread.
     */
    static final class Memoizing implements Detector {

        private static final long serialVersionUID = 1L;

        private final MimeTypes types;
        private final transient Method evaluatePatterns;
        private final transient Method readHeader;
        private final transient Method isInterpreted;
        private final transient ThreadLocal<Remembered> remembered = new ThreadLocal<>();

        private static final class Remembered {

            final byte[] header;
            final List<MimeType> possibleTypes;

            Remembered(byte[] header, List<MimeType> possibleTypes) {
                this.header = header;
                this.possibleTypes = possibleTypes;
            }
        }

        Memoizing(MimeTypes types) throws ReflectiveOperationException {
            this.types = types;
            evaluatePatterns = MimeTypes.class.getDeclaredMethod("getMimeType", byte[].class);
            evaluatePatterns.setAccessible(true);
            readHeader = MimeTypes.class.getDeclaredMethod("readMagicHeader", InputStream.class);
            readHeader.setAccessible(true);
            isInterpreted = MimeType.class.getDeclaredMethod("isInterpreted");
            isInterpreted.setAccessible(true);
            // They must work on this version of Tika before they are relied on.
            @SuppressWarnings("unchecked")
            List<MimeType> probe = (List<MimeType>) evaluatePatterns.invoke(types, (Object) "%PDF-1.4\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            if (probe == null || probe.isEmpty() || !"application/pdf".equals(probe.get(0).getType().toString())) {
                throw new IllegalStateException("The pattern evaluation does not behave as expected");
            }
        }

        @SuppressWarnings("unchecked")
        private List<MimeType> possibleTypes(byte[] header) throws IOException {
            Remembered last = remembered.get();
            if (last != null && Arrays.equals(last.header, header)) {
                return last.possibleTypes;
            }
            List<MimeType> result;
            try {
                result = (List<MimeType>) evaluatePatterns.invoke(types, (Object) header);
            } catch (InvocationTargetException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof RuntimeException) {
                    throw (RuntimeException) cause;
                }
                if (cause instanceof Error) {
                    throw (Error) cause;
                }
                throw new IOException(cause);
            } catch (IllegalAccessException ex) {
                throw new IllegalStateException(ex);
            }
            remembered.set(new Remembered(header, result));
            return result;
        }

        private byte[] header(InputStream input) throws IOException {
            try {
                return (byte[]) readHeader.invoke(types, input);
            } catch (InvocationTargetException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof IOException) {
                    throw (IOException) cause;
                }
                if (cause instanceof RuntimeException) {
                    throw (RuntimeException) cause;
                }
                if (cause instanceof Error) {
                    throw (Error) cause;
                }
                throw new IOException(cause);
            } catch (IllegalAccessException ex) {
                throw new IllegalStateException(ex);
            }
        }

        private boolean isInterpreted(MimeType type) {
            try {
                return (Boolean) isInterpreted.invoke(type);
            } catch (ReflectiveOperationException ex) {
                throw new IllegalStateException(ex);
            }
        }

        /** The same as MimeTypes.applyHint() of Tika 3.0.0. */
        private List<MimeType> applyHint(List<MimeType> possibleTypes, MimeType hint) {
            if (possibleTypes == null || possibleTypes.isEmpty()) {
                return Collections.singletonList(hint);
            }
            for (MimeType possible : possibleTypes) {
                if (hint.equals(possible)
                        || types.getMediaTypeRegistry().isSpecializationOf(hint.getType(), possible.getType())) {
                    return Collections.singletonList(hint);
                }
            }
            return possibleTypes;
        }

        @Override
        public MediaType detect(InputStream input, Metadata metadata) throws IOException {
            List<MimeType> possibleTypes = null;

            // Types from the byte patterns.
            if (input != null) {
                input.mark(types.getMinLength());
                try {
                    possibleTypes = possibleTypes(header(input));
                } finally {
                    input.reset();
                }
            }

            // The type from the name, as a hint.
            String resourceName = metadata.get("resourceName"); //NON-NLS
            if (resourceName != null) {
                String name = null;
                boolean isHttp = false;
                try {
                    URI uri = new URI(resourceName);
                    String scheme = uri.getScheme();
                    isHttp = scheme != null && scheme.startsWith("http"); //NON-NLS
                    String path = uri.getPath();
                    if (path != null) {
                        int slash = path.lastIndexOf('/');
                        if (slash + 1 < path.length()) {
                            name = path.substring(slash + 1);
                        }
                    }
                } catch (URISyntaxException ex) {
                    name = resourceName;
                }
                if (name != null) {
                    MimeType hint = types.getMimeType(name);
                    if (!isHttp || !isInterpreted(hint)) {
                        possibleTypes = applyHint(possibleTypes, hint);
                    }
                }
            }

            // The type given in the metadata, as a hint.
            String typeName = metadata.get("Content-Type"); //NON-NLS
            if (typeName != null) {
                try {
                    possibleTypes = applyHint(possibleTypes, types.forName(typeName));
                } catch (MimeTypeException ignored) {
                    // As in Tika: an unknown type name is not a hint.
                }
            }

            if (possibleTypes == null || possibleTypes.isEmpty()) {
                return MediaType.OCTET_STREAM;
            }
            return possibleTypes.get(0).getType();
        }
    }
}
