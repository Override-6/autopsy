/*
 * Autopsy Forensic Browser
 *
 * Copyright 2026 Basis Technology Corp.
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
package org.sleuthkit.autopsy.coreutils;

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.swing.SwingUtilities;
import org.apache.commons.io.FilenameUtils;
import org.sleuthkit.autopsy.casemodule.Case;
import org.sleuthkit.autopsy.casemodule.NoCurrentCaseException;
import org.sleuthkit.autopsy.modules.pictureanalyzer.impls.HeifJNI;
import org.sleuthkit.datamodel.AbstractFile;
import org.sleuthkit.datamodel.ReadContentInputStream;

/**
 * JPEG versions of HEIC/HEIF images, made when something needs to show one
 * (a thumbnail, the image viewer) and not while the files are analyzed. Java
 * cannot decode HEIC, so a viewer reads the JPEG instead. The metadata (EXIF)
 * of a HEIC file is read from the file itself and needs no JPEG.
 *
 * A JPEG is made once for a file and kept in the cache folder of the case. It
 * is made by a thread of this class and never by the thread that asks: a user
 * interface thread (Swing or JavaFX) that asks gets an exception at once, and
 * the JPEG is made in the background so that the next request finds it.
 */
public final class HeicPreview {

    private static final Logger logger = Logger.getLogger(HeicPreview.class.getName());
    private static final String CACHE_FOLDER = "heic"; //NON-NLS
    private static final String PREVIEW_NAME = "preview.jpg"; //NON-NLS

    private static final ExecutorService converters = Executors.newFixedThreadPool(
            Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 4)),
            new ThreadFactoryBuilder().setNameFormat("heic-preview-%d").setDaemon(true).build());

    /**
     * The conversions that are running or done, by object id, so that a file
     * that is asked for many times is converted once.
     */
    private static final ConcurrentHashMap<Long, CompletableFuture<File>> conversions = new ConcurrentHashMap<>();

    private HeicPreview() {
    }

    /**
     * Is the file a HEIC/HEIF image?
     *
     * @param file The file.
     *
     * @return True if its MIME type or its extension is HEIC or HEIF.
     */
    public static boolean isHeic(AbstractFile file) {
        if (file == null || file.isDir()) {
            return false;
        }
        String mimeType = file.getMIMEType();
        if (mimeType != null) {
            String type = mimeType.toLowerCase(Locale.ROOT);
            if (type.equals("image/heic") || type.equals("image/heif")) { //NON-NLS
                return true;
            }
        }
        String extension = file.getNameExtension();
        return extension != null && (extension.equalsIgnoreCase("heic") || extension.equalsIgnoreCase("heif")); //NON-NLS
    }

    private static boolean onUserInterfaceThread() {
        return SwingUtilities.isEventDispatchThread() || javafx.application.Platform.isFxApplicationThread();
    }

    /**
     * Starts making the JPEG of a file in the background, if it is not made.
     *
     * @param file The HEIC/HEIF file.
     */
    public static void request(AbstractFile file) {
        conversions.computeIfAbsent(file.getId(), id -> CompletableFuture.supplyAsync(() -> {
            try {
                return convert(file);
            } catch (IOException | NoCurrentCaseException ex) {
                throw new CompletionException(ex);
            }
        }, converters)).whenComplete((result, failure) -> {
            if (failure != null) {
                conversions.remove(file.getId()); // may be asked for again
            }
        });
    }

    /**
     * Gives the JPEG of a HEIC/HEIF file, which is made if it is not. Waits
     * for it, so it must not be called by a user interface thread.
     *
     * @param file The HEIC/HEIF file.
     *
     * @return The JPEG file.
     *
     * @throws IOException If the file could not be converted, or if the
     *                     caller is a user interface thread and the JPEG is
     *                     not ready: it is then being made, and a later call
     *                     finds it.
     */
    public static File get(AbstractFile file) throws IOException {
        File ready = cachedFile(file);
        if (ready != null) {
            return ready;
        }
        request(file);
        if (onUserInterfaceThread()) {
            throw new IOException("The preview of " + file.getName() + " is being prepared"); //NON-NLS
        }
        try {
            return conversions.get(file.getId()).join();
        } catch (CompletionException | NullPointerException ex) {
            conversions.remove(file.getId());
            throw new IOException("Could not convert " + file.getName() + " to a JPEG", ex.getCause() != null ? ex.getCause() : ex); //NON-NLS
        }
    }

    private static File cachedFile(AbstractFile file) {
        try {
            File preview = previewPath(file).toFile();
            return (preview.isFile() && preview.length() > 0) ? preview : null;
        } catch (NoCurrentCaseException ex) {
            return null;
        }
    }

    private static Path previewPath(AbstractFile file) throws NoCurrentCaseException {
        return Paths.get(Case.getCurrentCaseThrows().getCacheDirectory(), CACHE_FOLDER, String.valueOf(file.getId()), PREVIEW_NAME);
    }

    private static File convert(AbstractFile file) throws IOException, NoCurrentCaseException {
        File ready = cachedFile(file);
        if (ready != null) {
            return ready;
        }
        HeifJNI heif;
        try {
            heif = HeifJNI.getInstance();
        } catch (UnsatisfiedLinkError ex) {
            throw new IOException("libheif is not available", ex); //NON-NLS
        }

        byte[] heifBytes;
        try (InputStream in = new ReadContentInputStream(file)) {
            heifBytes = in.readAllBytes();
        }
        if (heifBytes.length == 0) {
            throw new IOException("Empty file " + file.getName()); //NON-NLS
        }

        Path target = previewPath(file);
        Path folder = target.getParent();
        Files.createDirectories(folder);
        // Converted next to the target and then moved, so that a half written file is never taken for the preview.
        Path workFolder = Files.createTempDirectory(folder, "work"); //NON-NLS
        try {
            Path output = workFolder.resolve(FilenameUtils.getBaseName(FileUtil.escapeFileName(file.getName())) + ".jpg"); //NON-NLS
            try {
                heif.convertToDisk(heifBytes, output.toString());
            } catch (IllegalArgumentException | IllegalStateException ex) {
                throw new IOException("libheif could not convert " + file.getName(), ex); //NON-NLS
            }
            List<Path> jpegs;
            try (Stream<Path> files = Files.list(workFolder)) {
                jpegs = files.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).matches(".*\\.jpe?g")) //NON-NLS
                        .sorted().collect(Collectors.toList());
            }
            if (jpegs.isEmpty()) {
                throw new IOException("libheif made no picture of " + file.getName()); //NON-NLS
            }
            // The picture that was asked for is the one at the path given to libheif; others get a numbered name.
            Path first = Files.exists(output) ? output : jpegs.get(0);
            Files.move(first, target, StandardCopyOption.REPLACE_EXISTING);
            return target.toFile();
        } finally {
            try (Stream<Path> leftovers = Files.walk(workFolder)) {
                leftovers.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            } catch (IOException ex) {
                logger.log(Level.WARNING, "Could not remove the work folder of a HEIC preview", ex); //NON-NLS
            }
        }
    }
}
