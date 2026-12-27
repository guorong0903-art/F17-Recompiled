package com.f17recompiled;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Streams XDVDFS file extents from a read-only image into a user-selected SAF folder. */
public final class XdvdfsExtractor {
    private static final int BUFFER_SIZE = 1024 * 1024;

    public interface ProgressListener {
        void onProgress(long completedBytes, long totalBytes, String currentPath);
    }

    public static final class Result {
        public final int files;
        public final int directories;
        public final long bytes;
        public final long partitionOffset;

        Result(int files, int directories, long bytes, long partitionOffset) {
            this.files = files;
            this.directories = directories;
            this.bytes = bytes;
            this.partitionOffset = partitionOffset;
        }
    }

    private XdvdfsExtractor() {}

    public static XdvdfsReader.Image scan(Context context, Uri imageUri) throws IOException {
        try (ParcelFileDescriptor descriptor = GameImageAccess.open(context, imageUri);
             FileChannel channel = new java.io.FileInputStream(descriptor.getFileDescriptor()).getChannel()) {
            return XdvdfsReader.scan(channel, channel.size());
        }
    }

    /**
     * Extracts only regular file payloads. The ISO is never modified. Existing
     * destination files are preserved; collisions receive a numbered filename.
     */
    public static Result extract(Context context, Uri imageUri, Uri treeUri,
                                 ProgressListener listener) throws IOException {
        if (context == null || imageUri == null || treeUri == null) {
            throw new IOException("Choose both a game image and an output folder.");
        }
        ContentResolver resolver = context.getContentResolver();
        if (!DocumentsContract.isTreeUri(treeUri)) {
            throw new IOException("The selected destination is not a folder.");
        }

        try (ParcelFileDescriptor descriptor = GameImageAccess.open(context, imageUri);
             FileChannel channel = new java.io.FileInputStream(descriptor.getFileDescriptor()).getChannel()) {
            long imageLength = channel.size();
            XdvdfsReader.Image image = XdvdfsReader.scan(channel, imageLength);
            Uri root = DocumentsContract.buildDocumentUriUsingTree(
                    treeUri, DocumentsContract.getTreeDocumentId(treeUri));
            Map<String, Uri> directories = new HashMap<>();
            directories.put("", root);

            List<XdvdfsReader.Entry> files = new ArrayList<>();
            int directoryCount = 0;
            long totalBytes = 0;
            for (XdvdfsReader.Entry entry : image.entries) {
                if (entry.directory) {
                    ensureDirectory(resolver, treeUri, root, directories, entry.path);
                    directoryCount++;
                } else {
                    files.add(entry);
                    if (entry.size > Long.MAX_VALUE - totalBytes) {
                        throw new IOException("The total extracted size is too large.");
                    }
                    totalBytes += entry.size;
                }
            }

            long completed = 0;
            int completedFiles = 0;
            Map<String, String> sha256ByPath = new HashMap<>();
            for (XdvdfsReader.Entry entry : files) {
                int slash = entry.path.lastIndexOf('/');
                String parentPath = slash < 0 ? "" : entry.path.substring(0, slash);
                String fileName = slash < 0 ? entry.path : entry.path.substring(slash + 1);
                Uri parent = directories.get(parentPath);
                if (parent == null) {
                    parent = ensureDirectory(resolver, treeUri, root, directories, parentPath);
                }
                String safeName = uniqueName(resolver, treeUri, parent, fileName);
                Uri partial = null;
                Uri finalDocument = null;
                String sourceHash = null;
                try {
                    partial = DocumentsContract.createDocument(resolver, parent,
                            "application/octet-stream", "." + safeName + ".f17-partial");
                    if (partial == null) throw new IOException("The destination provider could not create a temporary file.");
                    try (OutputStream output = resolver.openOutputStream(partial, "w")) {
                        if (output == null) throw new FileNotFoundException("Cannot write to the selected destination.");
                        sourceHash = copyExtent(channel, entry.offset, entry.size, output, completed,
                                totalBytes, entry.path, listener);
                    }
                    Uri renamed = null;
                    try {
                        renamed = DocumentsContract.renameDocument(resolver, partial, safeName);
                    } catch (Exception renameUnsupported) {
                        // Some SAF providers do not implement rename. Fall back to a
                        // second streamed copy, then remove the temporary document.
                    }
                    if (renamed != null) {
                        finalDocument = renamed;
                    } else {
                        Uri finalFile = DocumentsContract.createDocument(resolver, parent,
                                "application/octet-stream", safeName);
                        if (finalFile == null) throw new IOException("The destination provider cannot finalize the extracted file.");
                        try (InputStream input = resolver.openInputStream(partial);
                             OutputStream output = resolver.openOutputStream(finalFile, "w")) {
                            if (input == null || output == null) throw new IOException("Cannot finalize the extracted file.");
                            byte[] buffer = new byte[BUFFER_SIZE];
                            int n;
                            while ((n = input.read(buffer)) != -1) output.write(buffer, 0, n);
                        } catch (IOException error) {
                            try { DocumentsContract.deleteDocument(resolver, finalFile); } catch (Exception ignored) {}
                            throw error;
                        }
                        DocumentsContract.deleteDocument(resolver, partial);
                        finalDocument = finalFile;
                    }
                    verifyDestination(resolver, finalDocument, entry.size, sourceHash, entry.path);
                    sha256ByPath.put(entry.path, sourceHash);
                } catch (IOException error) {
                    if (finalDocument != null) {
                        try { DocumentsContract.deleteDocument(resolver, finalDocument); } catch (Exception ignored) {}
                    }
                    if (partial != null) {
                        try { DocumentsContract.deleteDocument(resolver, partial); } catch (Exception ignored) {}
                    }
                    throw new IOException("Could not extract " + entry.path + ": " + error.getMessage(), error);
                }
                completed += entry.size;
                completedFiles++;
                if (listener != null) listener.onProgress(completed, totalBytes, entry.path);
            }
            if (completedFiles != files.size() || completed != totalBytes) {
                throw new IOException("Extraction totals do not match the scanned XDVDFS inventory.");
            }
            writeManifest(resolver, treeUri, root, image, completedFiles, directoryCount, completed, sha256ByPath);
            return new Result(completedFiles, directoryCount, completed, image.partitionOffset);
        }
    }

    /** Writes a completion manifest only after every regular file was copied. */
    private static void writeManifest(ContentResolver resolver, Uri treeUri, Uri root,
                                       XdvdfsReader.Image image, int fileCount,
                                       int directoryCount, long bytes,
                                       Map<String, String> sha256ByPath) throws IOException {
        String name = uniqueName(resolver, treeUri, root, "FIFA17_XDVDFS_MANIFEST.txt");
        Uri document = DocumentsContract.createDocument(resolver, root, "text/plain", name);
        if (document == null) throw new IOException("All game files were copied, but the extraction manifest could not be created.");
        try (OutputStream output = resolver.openOutputStream(document, "w")) {
            if (output == null) throw new IOException("Cannot write the extraction manifest.");
            BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(output, StandardCharsets.UTF_8));
            writer.write("FIFA 17 XDVDFS extraction manifest\n");
            writer.write("Status: INCOMPLETE until the final completion marker is written\n");
            writer.write("Scope: XDVDFS-visible files only; proprietary containers remain byte-for-byte raw\n");
            writer.write("Format: Xbox 360 XDVDFS file-tree copy\n");
            writer.write("Partition offset: " + image.partitionOffset + "\n");
            writer.write("Regular files copied: " + fileCount + "\n");
            writer.write("Directories found: " + directoryCount + "\n");
            writer.write("Payload bytes copied: " + bytes + "\n");
            writer.write("\nEntries (type | size | image offset | SHA-256 | path)\n");
            for (XdvdfsReader.Entry entry : image.entries) {
                String hash = entry.directory ? "-" : sha256ByPath.get(entry.path);
                if (!entry.directory && hash == null) throw new IOException("Missing SHA-256 for " + entry.path);
                writer.write((entry.directory ? "DIR" : "FILE") + " | " + entry.size
                        + " | " + entry.offset + " | " + hash + " | " + entry.path + "\n");
            }
            writer.flush();
            writer.write("\nCOMPLETION: COMPLETE - every enumerated regular file passed destination read-back verification\n");
            writer.flush();
        } catch (IOException error) {
            try { DocumentsContract.deleteDocument(resolver, document); } catch (Exception ignored) {}
            throw error;
        }
    }

    private static void verifyDestination(ContentResolver resolver, Uri document, long expectedSize,
                                          String expectedHash, String path) throws IOException {
        if (document == null || expectedHash == null) throw new IOException("Missing finalized file for " + path);
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IOException("SHA-256 is unavailable.", impossible); }
        long count = 0;
        byte[] buffer = new byte[BUFFER_SIZE];
        try (InputStream input = resolver.openInputStream(document)) {
            if (input == null) throw new IOException("Cannot read back extracted file: " + path);
            int n;
            while ((n = input.read(buffer)) != -1) {
                if (count > Long.MAX_VALUE - n) throw new IOException("Destination file size overflow: " + path);
                count += n;
                digest.update(buffer, 0, n);
            }
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte value : digest.digest()) hex.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
        if (count != expectedSize || !hex.toString().equals(expectedHash)) {
            try { DocumentsContract.deleteDocument(resolver, document); } catch (Exception ignored) {}
            throw new IOException("Destination read-back verification failed for " + path);
        }
    }

    private static String copyExtent(FileChannel channel, long offset, long size,
                                   OutputStream output, long priorBytes, long totalBytes,
                                   String path, ProgressListener listener) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocateDirect(BUFFER_SIZE);
        byte[] transfer = new byte[BUFFER_SIZE];
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IOException("SHA-256 is unavailable.", impossible); }
        long remaining = size;
        long position = offset;
        while (remaining > 0) {
            buffer.clear();
            buffer.limit((int) Math.min(buffer.capacity(), remaining));
            int read = channel.read(buffer, position);
            if (read <= 0) throw new IOException("Unexpected end of the game image.");
            buffer.flip();
            buffer.get(transfer, 0, read);
            output.write(transfer, 0, read);
            digest.update(transfer, 0, read);
            position += read;
            remaining -= read;
            if (listener != null) listener.onProgress(priorBytes + size - remaining,
                    totalBytes, path);
        }
        output.flush();
        StringBuilder hex = new StringBuilder(64);
        for (byte value : digest.digest()) hex.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
        return hex.toString();
    }

    private static Uri ensureDirectory(ContentResolver resolver, Uri treeUri, Uri root,
                                       Map<String, Uri> known, String path) throws IOException {
        if (known.containsKey(path)) return known.get(path);
        String[] parts = path.split("/");
        StringBuilder current = new StringBuilder();
        Uri parent = root;
        for (String part : parts) {
            if (part.isEmpty()) continue;
            if (current.length() > 0) current.append('/');
            current.append(part);
            String key = current.toString();
            Uri found = known.get(key);
            if (found == null) {
                found = findExistingDirectory(resolver, treeUri, parent, part);
                if (found == null) {
                    String name = uniqueName(resolver, treeUri, parent, part);
                    found = DocumentsContract.createDocument(resolver, parent,
                            DocumentsContract.Document.MIME_TYPE_DIR, name);
                    if (found == null) throw new IOException("Cannot create destination folder: " + key);
                }
                known.put(key, found);
            }
            parent = found;
        }
        known.put(path, parent);
        return parent;
    }

    private static Uri findExistingDirectory(ContentResolver resolver, Uri treeUri,
                                              Uri parent, String requestedName) throws IOException {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, DocumentsContract.getDocumentId(parent));
        String[] projection = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        };
        try (Cursor cursor = resolver.query(children, projection, null, null, null)) {
            if (cursor == null) return null;
            int idColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
            int nameColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
            int mimeColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE);
            while (cursor.moveToNext()) {
                if (idColumn >= 0 && nameColumn >= 0 && mimeColumn >= 0
                        && requestedName.equals(cursor.getString(nameColumn))
                        && DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(mimeColumn))) {
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(idColumn));
                }
            }
            return null;
        } catch (RuntimeException error) {
            throw new IOException("Cannot inspect the selected destination folder.", error);
        }
    }

    private static String uniqueName(ContentResolver resolver, Uri treeUri,
                                     Uri parent, String requested) throws IOException {
        Set<String> names = new HashSet<>();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, DocumentsContract.getDocumentId(parent));
        String[] projection = {DocumentsContract.Document.COLUMN_DISPLAY_NAME};
        try (Cursor cursor = resolver.query(children, projection, null, null, null)) {
            if (cursor != null) {
                int column = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                while (column >= 0 && cursor.moveToNext()) names.add(cursor.getString(column));
            }
        }
        if (!names.contains(requested)) return requested;
        int dot = requested.lastIndexOf('.');
        String stem = dot > 0 ? requested.substring(0, dot) : requested;
        String extension = dot > 0 ? requested.substring(dot) : "";
        for (int suffix = 2; suffix < 100000; suffix++) {
            String candidate = stem + " (" + suffix + ")" + extension;
            if (!names.contains(candidate)) return candidate;
        }
        throw new IOException("Too many files with the same name: " + requested);
    }
}
