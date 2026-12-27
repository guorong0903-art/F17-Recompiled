package com.f17recompiled;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Bounded, read-only XDVDFS directory reader for Xbox 360 disc images.
 *
 * The reader returns file extents; it never loads file payloads or the whole
 * image into memory. Callers can stream an entry from its absolute image offset.
 */
public final class XdvdfsReader {
    public static final int SECTOR_SIZE = 2048;
    private static final byte[] MAGIC =
            "MICROSOFT*XBOX*MEDIA".getBytes(StandardCharsets.US_ASCII);
    private static final long[] PARTITION_CANDIDATES = {
            0x02080000L, 0x0FD90000L, 0x18300000L, 0x02090000L, 0L
    };
    private static final int MAX_DIRECTORY_BYTES = 16 * 1024 * 1024;
    private static final int MAX_NODES = 100_000;
    private static final int MAX_DEPTH = 32;

    private XdvdfsReader() {}

    public static final class Entry {
        public final String path;
        public final String name;
        public final long offset;
        public final long size;
        public final int attributes;
        public final boolean directory;

        private Entry(String path, String name, long offset, long size,
                      int attributes, boolean directory) {
            this.path = path;
            this.name = name;
            this.offset = offset;
            this.size = size;
            this.attributes = attributes;
            this.directory = directory;
        }
    }

    public static final class Image {
        public final long partitionOffset;
        public final List<Entry> entries;

        private Image(long partitionOffset, List<Entry> entries) {
            this.partitionOffset = partitionOffset;
            this.entries = Collections.unmodifiableList(entries);
        }
    }

    /** Finds a valid XDVDFS volume descriptor and enumerates its directory tree. */
    public static Image scan(FileChannel channel, long imageLength) throws IOException {
        if (channel == null || imageLength < SECTOR_SIZE) {
            throw new IOException("The selected image is too small or unavailable.");
        }
        IOException lastError = null;
        for (long partition : PARTITION_CANDIDATES) {
            try {
                Image image = scanPartition(channel, imageLength, partition);
                if (image != null) return image;
            } catch (IOException error) {
                lastError = error;
            }
        }
        if (lastError != null) throw new IOException("No valid XDVDFS directory could be read.", lastError);
        throw new IOException("No XDVDFS volume descriptor was found in this image.");
    }

    private static Image scanPartition(FileChannel channel, long imageLength,
                                       long partition) throws IOException {
        long descriptorOffset = safeAdd(partition, 32L * SECTOR_SIZE);
        if (!range(descriptorOffset, SECTOR_SIZE, imageLength)) return null;
        byte[] volume = read(channel, descriptorOffset, SECTOR_SIZE);
        if (!matches(volume, 0, MAGIC) || !matches(volume, 0x7EC, MAGIC)) return null;

        long rootSector = u32le(volume, 0x14);
        long rootSize = u32le(volume, 0x18);
        long rootOffset = safeAdd(partition, safeMultiply(rootSector, SECTOR_SIZE));
        if (rootSize <= 0 || rootSize > MAX_DIRECTORY_BYTES
                || !range(rootOffset, rootSize, imageLength)) {
            throw new IOException("The XDVDFS root directory extent is invalid.");
        }

        List<Entry> entries = new ArrayList<>();
        Set<String> visitedDirectories = new HashSet<>();
        ArrayDeque<DirectoryTask> directories = new ArrayDeque<>();
        int[] budget = {MAX_NODES};
        directories.push(new DirectoryTask(rootOffset, rootSize, "", 0));

        while (!directories.isEmpty()) {
            DirectoryTask task = directories.pop();
            if (task.depth > MAX_DEPTH || task.size <= 0
                    || task.size > MAX_DIRECTORY_BYTES
                    || !range(task.offset, task.size, imageLength)) {
                throw new IOException("An XDVDFS directory points outside the image or exceeds safety limits.");
            }
            String directoryKey = task.offset + ":" + task.size;
            if (!visitedDirectories.add(directoryKey)) {
                throw new IOException("An XDVDFS directory tree references the same directory table more than once.");
            }

            byte[] table = read(channel, task.offset, (int) task.size);
            ArrayDeque<Integer> nodes = new ArrayDeque<>();
            Set<Integer> visitedNodes = new HashSet<>();
            nodes.push(0);
            while (!nodes.isEmpty()) {
                int node = nodes.pop();
                if (node < 0 || node > table.length - 14) {
                    throw new IOException("An XDVDFS directory link points outside its table.");
                }
                if (!visitedNodes.add(node)) {
                    throw new IOException("An XDVDFS directory contains a cyclic or duplicate node link.");
                }
                if (--budget[0] < 0) throw new IOException("The XDVDFS directory contains too many entries.");

                int left = u16le(table, node);
                int right = u16le(table, node + 2);
                long sector = u32le(table, node + 4);
                long size = u32le(table, node + 8);
                int attributes = table[node + 12] & 0xFF;
                int nameLength = table[node + 13] & 0xFF;
                if (nameLength == 0 || node + 14 + nameLength > table.length) {
                    throw new IOException("An XDVDFS directory entry has an invalid name.");
                }

                String name = decodeName(table, node + 14, nameLength);
                boolean isDirectory = (attributes & 0x10) != 0;
                if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
                    throw new IOException("An XDVDFS directory entry has an unsafe name.");
                }
                long dataOffset = safeAdd(partition, safeMultiply(sector, SECTOR_SIZE));
                if (size < 0 || !range(dataOffset, size, imageLength)) {
                    throw new IOException("An XDVDFS entry points outside the image: " + name);
                }
                String path = task.path.isEmpty() ? name : task.path + "/" + name;
                entries.add(new Entry(path, name, dataOffset, size, attributes, isDirectory));

                if (isDirectory) {
                    if (size == 0) {
                        // Empty directory tables are legal and need no traversal.
                    } else {
                        directories.push(new DirectoryTask(dataOffset, size, path, task.depth + 1));
                    }
                }
                if (right != 0) nodes.push(linkOffset(right, table.length));
                if (left != 0) nodes.push(linkOffset(left, table.length));
            }
        }
        return new Image(partition, entries);
    }

    private static int linkOffset(int link, int tableLength) throws IOException {
        long value = (long) link * 4L;
        if (value > Integer.MAX_VALUE || value > tableLength - 14L) {
            throw new IOException("An XDVDFS sibling link is outside its directory table.");
        }
        return (int) value;
    }

    private static String decodeName(byte[] bytes, int offset, int length) throws IOException {
        for (int i = 0; i < length; i++) {
            int c = bytes[offset + i] & 0xFF;
            if (c == 0 || c == '/' || c == '\\' || c < 0x20 || c == 0x7F) {
                throw new IOException("An XDVDFS entry contains an unsafe filename.");
            }
        }
        return new String(bytes, offset, length, StandardCharsets.UTF_8);
    }

    private static byte[] read(FileChannel channel, long offset, int count) throws IOException {
        if (count < 0 || count > MAX_DIRECTORY_BYTES) throw new IOException("Invalid XDVDFS read length.");
        ByteBuffer buffer = ByteBuffer.allocate(count);
        long position = offset;
        while (buffer.hasRemaining()) {
            int read = channel.read(buffer, position);
            if (read <= 0) throw new IOException("Unexpected end of XDVDFS image.");
            position += read;
        }
        return buffer.array();
    }

    private static long safeAdd(long a, long b) throws IOException {
        if (a < 0 || b < 0 || a > Long.MAX_VALUE - b) throw new IOException("XDVDFS offset overflow.");
        return a + b;
    }

    private static long safeMultiply(long a, long b) throws IOException {
        if (a < 0 || (a != 0 && b > Long.MAX_VALUE / a)) throw new IOException("XDVDFS extent overflow.");
        return a * b;
    }

    private static boolean range(long offset, long size, long total) {
        return offset >= 0 && size >= 0 && offset <= total && size <= total - offset;
    }

    private static boolean matches(byte[] data, int offset, byte[] expected) {
        if (offset < 0 || offset + expected.length > data.length) return false;
        for (int i = 0; i < expected.length; i++) if (data[offset + i] != expected[i]) return false;
        return true;
    }

    private static int u16le(byte[] b, int p) {
        return (b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8);
    }

    private static long u32le(byte[] b, int p) {
        return ((long) b[p] & 0xFF) | (((long) b[p + 1] & 0xFF) << 8)
                | (((long) b[p + 2] & 0xFF) << 16) | (((long) b[p + 3] & 0xFF) << 24);
    }

    private static final class DirectoryTask {
        final long offset, size;
        final String path;
        final int depth;
        DirectoryTask(long offset, long size, String path, int depth) {
            this.offset = offset; this.size = size; this.path = path; this.depth = depth;
        }
    }
}