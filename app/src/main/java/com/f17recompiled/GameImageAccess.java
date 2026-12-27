package com.f17recompiled;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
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
 * are copied atomically into app-private files/game-images storage.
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
        long reportedSize = querySize(context, uri);
        long available = new StatFs(directory.getAbsolutePath()).getAvailableBytes();
        if (reportedSize > 0 && reportedSize > available - RESERVED_BYTES) {
            throw new IOException("Not enough free storage to prepare this image. Free space is required for a private seekable copy.");
        }
        if (destination.isFile() && destination.length() > 0
                && (reportedSize < 0 || destination.length() == reportedSize)) {
            return destination;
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
            if (reportedSize > 0 && copied != reportedSize) {
                throw new IOException("The copied image size does not match the document provider's reported size.");
            }
            if (destination.exists() && !destination.delete()) {
                throw new IOException("Cannot replace the previous private image copy.");
            }
            if (!temporary.renameTo(destination)) {
                throw new IOException("Cannot finalize the private game-image copy.");
            }
            return destination;
        } catch (Exception error) {
            //noinspection ResultOfMethodCallIgnored
            temporary.delete();
            if (error instanceof IOException) throw (IOException) error;
            throw new IOException("Could not prepare a seekable game-image copy.", error);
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

    private static long querySize(Context context, Uri uri) {
        try (Cursor cursor = context.getContentResolver().query(
                uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (index >= 0 && !cursor.isNull(index)) return cursor.getLong(index);
            }
        } catch (Exception ignored) {}
        return -1L;
    }

    public static void forget(Context context, Uri uri) {
        if (context == null || uri == null) return;
        File directory = new File(context.getFilesDir(), "game-images");
        final String key;
        try { key = stableKey(uri); } catch (IOException ignored) { return; }
        File image = new File(directory, "image-" + key + ".iso");
        File partial = new File(directory, "image-" + key + ".partial");
        //noinspection ResultOfMethodCallIgnored
        image.delete();
        //noinspection ResultOfMethodCallIgnored
        partial.delete();
    }
}
