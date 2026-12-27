package com.f17recompiled;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Supplies a seekable regular-file descriptor to the verifier and native runtime.
 * Original SAF documents are never modified. Non-regular/non-seekable providers
 * are copied into app-private storage and reused only when provider metadata
 * proves that the source size and modification time still match.
 */
public final class GameImageAccess {
    private static final long RESERVED_BYTES = 128L * 1024L * 1024L;
    private static final int BUFFER_SIZE = 1024 * 1024;

    private GameImageAccess() {}

    public static ParcelFileDescriptor open(Context context, Uri uri) throws IOException {
        if (context == null || uri == null) throw new IOException("No game image was selected.");
        ParcelFileDescriptor source = null;
        try {
            source = context.getContentResolver().openFileDescriptor(uri, "r");
            if (source == null) throw new IOException("Android could not open the selected image.");
            if (isRegularSeekable(source)) return source;
        } catch (Exception ignored) {
            // Some document providers expose pipe/proxy descriptors. Use a private copy.
        }
        if (source != null) {
            try { source.close(); } catch (IOException ignored) {}
        }
        File cached = importToPrivateStorage(context, uri);
        return ParcelFileDescriptor.open(cached, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private static boolean isRegularSeekable(ParcelFileDescriptor pfd) {
        try {
            int mode = Os.fstat(pfd.getFileDescriptor()).st_mode;
            if ((mode & OsConstants.S_IFMT) != OsConstants.S_IFREG) return false;
            Os.lseek(pfd.getFileDescriptor(), 0L, OsConstants.SEEK_SET);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static File importToPrivateStorage(Context context, Uri uri) throws IOException {
        File directory = new File(context.getFilesDir(), "game-images");
        if (!directory.exists() && !directory.mkdirs()) {
            throw new IOException("Cannot create private game-image storage.");
        }
        String key = stableKey(uri);
        File destination = new File(directory, "image-" + key + ".iso");
        File temporary = new File(directory, "image-" + key + ".partial");
        File metadata = new File(directory, "image-" + key + ".meta");
        File metadataTemporary = new File(directory, "image-" + key + ".meta.partial");
        SourceMetadata source = queryMetadata(context, uri);

        // If the provider cannot supply a reliable modification time, never
        // trust a previous copy: the same URI and size may refer to changed data.
        if (source.lastModified > 0 && destination.isFile()
                && destination.length() > 0 && destination.length() == source.size
                && metadata.isFile() && metadataMatches(metadata, source)) {
            return destination;
        }

        long available = new StatFs(directory.getAbsolutePath()).getAvailableBytes();
        if (source.size > 0 && source.size > available - RESERVED_BYTES) {
            throw new IOException("Not enough free storage to prepare this image. Free space is required for a private seekable copy.");
        }

        long copied = 0L;
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IOException("Cannot read the selected game image.");
            try (FileOutputStream output = new FileOutputStream(temporary, false)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    copied += count;
                    long freeNow = new StatFs(directory.getAbsolutePath()).getAvailableBytes();
                    if (copied > available - RESERVED_BYTES || freeNow < RESERVED_BYTES) {
                        throw new IOException("Private storage became full while preparing the image. The original file was not changed.");
                    }
                    output.write(buffer, 0, count);
                }
                output.getFD().sync();
            }
            if (copied == 0L) throw new IOException("The selected game image is empty.");
            if (source.size > 0 && copied != source.size) {
                throw new IOException("The copied image size does not match the document provider's reported size.");
            }

            // Re-query metadata after copying to detect a source modified mid-copy.
            SourceMetadata after = queryMetadata(context, uri);
            if (source.lastModified > 0 && after.lastModified > 0
                    && (source.size != after.size || source.lastModified != after.lastModified)) {
                throw new IOException("The source image changed while it was being copied. Please retry the import.");
            }

            File backup = new File(directory, "image-" + key + ".previous");
            if (backup.exists() && !backup.delete()) {
                throw new IOException("Cannot clear the previous image backup.");
            }
            boolean hadDestination = destination.exists();
            if (hadDestination && !destination.renameTo(backup)) {
                throw new IOException("Cannot safely replace the previous private image copy.");
            }
            if (!temporary.renameTo(destination)) {
                if (hadDestination) backup.renameTo(destination);
                throw new IOException("Cannot finalize the private game-image copy.");
            }

            // A cache without a matching metadata sidecar is deliberately not reusable.
            metadata.delete();
            metadataTemporary.delete();
            if (source.lastModified > 0) {
                try (FileOutputStream out = new FileOutputStream(metadataTemporary, false)) {
                    String value = source.size + "\n" + source.lastModified + "\n";
                    out.write(value.getBytes(StandardCharsets.UTF_8));
                    out.getFD().sync();
                }
                if (!metadataTemporary.renameTo(metadata)) {
                    destination.delete();
                    if (hadDestination) backup.renameTo(destination);
                    throw new IOException("Could not verify the private image cache metadata.");
                }
            }
            if (backup.exists()) backup.delete();
            return destination;
        } catch (Exception error) {
            temporary.delete();
            metadataTemporary.delete();
            if (error instanceof IOException) throw (IOException) error;
            throw new IOException("Could not prepare a seekable game-image copy.", error);
        }
    }

    private static boolean metadataMatches(File metadata, SourceMetadata source) {
        try {
            byte[] bytes = new byte[(int) Math.min(metadata.length(), 128L)];
            try (java.io.FileInputStream input = new java.io.FileInputStream(metadata)) {
                int count = input.read(bytes);
                if (count <= 0) return false;
                String[] values = new String(bytes, 0, count, StandardCharsets.UTF_8).trim().split("\\s+");
                return values.length == 2
                        && Long.parseLong(values[0]) == source.size
                        && Long.parseLong(values[1]) == source.lastModified;
            }
        } catch (Exception ignored) {
            return false;
        }
    }

    private static SourceMetadata queryMetadata(Context context, Uri uri) {
        long size = -1L;
        long modified = -1L;
        try (Cursor cursor = context.getContentResolver().query(uri,
                new String[]{OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE);
                int modifiedIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED);
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex);
                if (modifiedIndex >= 0 && !cursor.isNull(modifiedIndex)) modified = cursor.getLong(modifiedIndex);
            }
        } catch (Exception ignored) {
            // Unknown metadata means the cached copy cannot be safely reused.
        }
        return new SourceMetadata(size, modified);
    }

    private static final class SourceMetadata {
        final long size;
        final long lastModified;
        SourceMetadata(long size, long lastModified) {
            this.size = size;
            this.lastModified = lastModified;
        }
    }

    private static String stableKey(Uri uri) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(uri.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder key = new StringBuilder(digest.length * 2);
            for (byte value : digest) key.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
            return key.toString();
        } catch (NoSuchAlgorithmException error) {
            throw new IOException("SHA-256 is unavailable on this Android device.", error);
        }
    }

    public static void forget(Context context, Uri uri) {
        if (context == null || uri == null) return;
        File directory = new File(context.getFilesDir(), "game-images");
        final String key;
        try { key = stableKey(uri); } catch (IOException ignored) { return; }
        String[] suffixes = {".iso", ".partial", ".meta", ".meta.partial", ".previous"};
        for (String suffix : suffixes) {
            //noinspection ResultOfMethodCallIgnored
            new File(directory, "image-" + key + suffix).delete();
        }
    }
}
