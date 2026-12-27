package com.f17recompiled;

import org.junit.Test;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import static org.junit.Assert.*;

public class XdvdfsReaderTest {
    private static final int S = XdvdfsReader.SECTOR_SIZE;
    private static final byte[] MAGIC =
            "MICROSOFT*XBOX*MEDIA".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    @Test public void listsNestedFilesAndPreservesExtents() throws Exception {
        File image = syntheticImage();
        try (RandomAccessFile file = new RandomAccessFile(image, "r")) {
            XdvdfsReader.Image result = XdvdfsReader.scan(file.getChannel(), file.length());
            assertEquals(0L, result.partitionOffset);
            assertTrue(find(result, "DATA").directory);
            XdvdfsReader.Entry xex = find(result, "DATA/default.xex");
            assertFalse(xex.directory);
            assertEquals(35L * S, xex.offset);
            assertEquals(0x300L, xex.size);
            assertEquals(5L, find(result, "readme.txt").size);
            assertEquals(0L, find(result, "DATA/empty.dat").size);

            ByteBuffer sample = ByteBuffer.allocate(5);
            file.getChannel().read(sample, find(result, "readme.txt").offset);
            assertEquals("HELLO", new String(sample.array(),
                    java.nio.charset.StandardCharsets.US_ASCII));
        } finally { image.delete(); }
    }

    @Test public void rejectsSiblingLinkOutsideDirectoryTable() throws Exception {
        File image = syntheticImage();
        try (RandomAccessFile file = new RandomAccessFile(image, "rw")) {
            file.seek(33L * S + 2);
            file.write(0xFF);
            file.write(0xFF);
            try {
                XdvdfsReader.scan(file.getChannel(), file.length());
                fail("Expected invalid sibling link to be rejected");
            } catch (java.io.IOException expected) {
                assertTrue(expected.getMessage().contains("XDVDFS"));
            }
        } finally { image.delete(); }
    }

    @Test public void rejectsCyclicDirectoryNodeLinks() throws Exception {
        File image = syntheticImage();
        try (RandomAccessFile file = new RandomAccessFile(image, "rw")) {
            // The second node in DATA points to itself through its right link.
            file.seek(34L * S + 64 + 2);
            file.write(16);
            file.write(0);
            try {
                XdvdfsReader.scan(file.getChannel(), file.length());
                fail("Expected cyclic node link to be rejected");
            } catch (java.io.IOException expected) {
                assertTrue(expected.getMessage().contains("XDVDFS"));
            }
        } finally { image.delete(); }
    }

    @Test public void rejectsDuplicateDirectoryTableReferences() throws Exception {
        File image = syntheticImage();
        try (RandomAccessFile file = new RandomAccessFile(image, "rw")) {
            // Add a second directory entry that aliases DATA's exact table extent.
            file.seek(33L * S + 64 + 4);
            file.write(new byte[] {34, 0, 0, 0});
            file.write(new byte[] {0, 8, 0, 0});
            file.seek(33L * S + 64 + 12);
            file.write(0x10);
            putNameAtFile(file, 33L * S + 64 + 14, "ALIAS");
            try {
                XdvdfsReader.scan(file.getChannel(), file.length());
                fail("Expected duplicate directory extent to be rejected");
            } catch (java.io.IOException expected) {
                assertTrue(expected.getMessage().contains("XDVDFS"));
            }
        } finally { image.delete(); }
    }

    @Test public void rejectsImageWithoutXdvdfsDescriptor() throws Exception {
        File image = File.createTempFile("f17-no-xdvdfs-", ".iso");
        try (RandomAccessFile file = new RandomAccessFile(image, "rw")) {
            file.setLength(40L * S);
            try {
                XdvdfsReader.scan(file.getChannel(), file.length());
                fail("Expected invalid image to be rejected");
            } catch (java.io.IOException expected) {
                assertTrue(expected.getMessage().contains("XDVDFS"));
            }
        } finally { image.delete(); }
    }

    private static XdvdfsReader.Entry find(XdvdfsReader.Image image, String path) {
        for (XdvdfsReader.Entry entry : image.entries) if (path.equals(entry.path)) return entry;
        fail("Missing entry: " + path);
        return null;
    }

    private static File syntheticImage() throws Exception {
        File image = File.createTempFile("f17-xdvdfs-", ".iso");
        try (RandomAccessFile file = new RandomAccessFile(image, "rw")) {
            file.setLength(40L * S);
            byte[] volume = new byte[S];
            System.arraycopy(MAGIC, 0, volume, 0, MAGIC.length);
            putLe32(volume, 0x14, 33);
            putLe32(volume, 0x18, S);
            System.arraycopy(MAGIC, 0, volume, 0x7EC, MAGIC.length);
            file.seek(32L * S); file.write(volume);

            byte[] root = new byte[S];
            putLe16(root, 2, 16); // sibling at byte offset 64
            putLe32(root, 4, 34); putLe32(root, 8, S);
            root[12] = 0x10; putName(root, 14, "DATA");
            putLe32(root, 64 + 4, 36); putLe32(root, 64 + 8, 5);
            root[64 + 12] = 0x20; putName(root, 64 + 14, "readme.txt");
            file.seek(33L * S); file.write(root);

            byte[] nested = new byte[S];
            putLe16(nested, 2, 16);
            putLe32(nested, 4, 35); putLe32(nested, 8, 0x300);
            nested[12] = 0x20; putName(nested, 14, "default.xex");
            putLe32(nested, 64 + 4, 37); putLe32(nested, 64 + 8, 0);
            nested[64 + 12] = 0x20; putName(nested, 64 + 14, "empty.dat");
            file.seek(34L * S); file.write(nested);
            file.seek(36L * S); file.write("HELLO".getBytes(
                    java.nio.charset.StandardCharsets.US_ASCII));
            file.getChannel().force(true);
        }
        return image;
    }

    private static void putNameAtFile(RandomAccessFile file, long offset, String name) throws Exception {
        byte[] bytes = name.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        file.seek(offset - 1);
        file.write(bytes.length);
        file.write(bytes);
    }

    private static void putName(byte[] data, int offset, String name) {
        byte[] bytes = name.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        data[offset - 1] = (byte) bytes.length;
        System.arraycopy(bytes, 0, data, offset, bytes.length);
    }
    private static void putLe16(byte[] data, int offset, int value) {
        ByteBuffer.wrap(data, offset, 2).order(ByteOrder.LITTLE_ENDIAN).putShort((short) value);
    }
    private static void putLe32(byte[] data, int offset, int value) {
        ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(value);
    }
}