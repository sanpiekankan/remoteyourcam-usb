package com.remotecam.app;

import org.junit.Test;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.Assert.*;

public class PhotoRatingTest {
    @Test public void stopsAfterOne16KiBReadForRatedAndUnratedJpegHeaders() throws Exception {
        int probe = 16 * 1024;
        byte[][] headers = {jpeg(exif(tiff(0x4746, 3, ByteOrder.LITTLE_ENDIAN))), jpeg()};
        int[] expected = {3, PhotoRating.UNKNOWN};
        for (int i = 0; i < headers.length; i++) {
            byte[] photo = Arrays.copyOf(headers[i], 400 * 1024);
            int[] reads = {0};
            assertEquals(expected[i], PhotoRating.readRemote(photo.length, true, (offset, length) -> {
                assertEquals(0, offset);
                assertEquals(probe, length);
                reads[0]++;
                return Arrays.copyOf(photo, length);
            }));
            assertEquals(1, reads[0]);
        }
    }

    @Test public void continuesAtTheProbeBoundaryWhenLaterXmpCanOverrideExif() throws Exception {
        byte[] header = jpeg(exif(tiff(0x4746, 2, ByteOrder.BIG_ENDIAN)),
                new byte[24 * 1024], xmp("<rdf:Description p:Rating=\"5\"/>"));
        byte[] photo = Arrays.copyOf(header, 256 * 1024);
        java.util.List<Long> offsets = new java.util.ArrayList<>();
        assertEquals(5, PhotoRating.readRemote(photo.length, true, (offset, length) -> {
            offsets.add(offset);
            assertTrue(offset + length <= 128 * 1024);
            return Arrays.copyOfRange(photo, (int) offset, (int) offset + length);
        }));
        assertEquals(java.util.List.of(0L, 16 * 1024L), offsets);
    }

    @Test public void fetchesOnlyUncachedCr2PreviewHeaderAndReadsItsRating() throws Exception {
        byte[] jpeg = jpeg(xmp("<rdf:Description p:Rating=\"5\"/>"));
        int jpegOffset = 2048;
        int jpegLength = 400 * 1024;
        ByteBuffer file = ByteBuffer.allocate(jpegOffset + jpegLength).order(ByteOrder.LITTLE_ENDIAN);
        file.putShort((short) 0x4949).putShort((short) 42).putInt(16)
                .put((byte) 'C').put((byte) 'R').put((byte) 2).put((byte) 0).putInt(100)
                .putShort((short) 2);
        tiffEntry(file, 0x0201, jpegOffset);
        tiffEntry(file, 0x0202, jpegLength);
        file.position(jpegOffset);
        file.put(jpeg);
        int cached = jpegOffset + 20;
        int[] requests = {0};
        assertEquals(5, PhotoRating.readWithEmbeddedPreview(Arrays.copyOf(file.array(), cached), file.capacity(),
                (offset, length) -> {
                    requests[0]++;
                    assertEquals(cached, offset);
                    assertEquals(128 * 1024 - 20, length);
                    return Arrays.copyOfRange(file.array(), (int) offset, (int) offset + length);
                }));
        assertEquals(1, requests[0]);
        assertEquals(5, PhotoRating.readWithEmbeddedPreview(Arrays.copyOf(file.array(), jpegOffset + jpeg.length),
                file.capacity(), (offset, length) -> { throw new AssertionError("JPEG metadata is already buffered"); }));
    }

    @Test public void findsCanonCr3PreviewAndRejectsJpegRangeBeyondObjectSize() throws Exception {
        byte[] jpeg = jpeg(exif(tiff(0x4746, 4, ByteOrder.LITTLE_ENDIAN)));
        byte[] preview = box("PRVW", ByteBuffer.allocate(16 + jpeg.length)
                .put(new byte[12]).putInt(jpeg.length).put(jpeg).array());
        byte[] uuid = box("uuid", concat(ByteBuffer.allocate(24)
                .putLong(0xeaf42b5e1c984b88L).putLong(0xb9fbb7dc406e4d16L).array(), preview));
        byte[] file = concat(box("ftyp", "crx ".getBytes(StandardCharsets.US_ASCII)), uuid);
        int jpegOffset = file.length - jpeg.length;
        byte[] prefix = Arrays.copyOf(file, jpegOffset);
        assertEquals(4, PhotoRating.readWithEmbeddedPreview(prefix, file.length, (offset, length) -> {
            assertEquals(jpegOffset, offset);
            assertEquals(jpeg.length, length);
            return jpeg;
        }));
        assertEquals(PhotoRating.UNKNOWN, PhotoRating.readWithEmbeddedPreview(prefix, file.length - 1,
                (offset, length) -> { throw new AssertionError("Out-of-bounds offset"); }));
    }

    @Test public void explicitOriginalRatingWinsWithoutRequestingPreview() throws Exception {
        byte[] rated = jpeg(exif(tiff(0x4746, 0, ByteOrder.LITTLE_ENDIAN)));
        assertEquals(0, PhotoRating.readWithEmbeddedPreview(rated, rated.length,
                (offset, length) -> { throw new AssertionError("Original rating is definitive"); }));
    }

    private void tiffEntry(ByteBuffer buffer, int tag, int value) {
        buffer.putShort((short) tag).putShort((short) 4).putInt(1).putInt(value);
    }

    @Test public void readsExifIfd0InBothOrdersAndDistinguishesZeroFromMissing() {
        assertEquals(3, PhotoRating.read(jpeg(exif(tiff(0x4746, 3, ByteOrder.LITTLE_ENDIAN)))));
        assertEquals(0, PhotoRating.read(jpeg(exif(tiff(0x4746, 0, ByteOrder.BIG_ENDIAN)))));
        assertEquals(5, PhotoRating.read(jpeg(exif(tiff(0x4749, 99, ByteOrder.BIG_ENDIAN)))));
        assertEquals(PhotoRating.UNKNOWN, PhotoRating.read(jpeg(exif(tiff(0x4746, 8, ByteOrder.BIG_ENDIAN)))));
        assertEquals(PhotoRating.UNKNOWN, PhotoRating.read(jpeg()));
    }

    @Test public void readsNamespacedXmpOverExifAndIgnoresTruncatedOrInvalidXmp() {
        byte[] exif = exif(tiff(0x4746, 2, ByteOrder.BIG_ENDIAN));
        assertEquals(5, PhotoRating.read(jpeg(exif, xmp("<rdf:Description p:Rating=\"5\"/>"))));
        assertEquals(PhotoRating.REJECTED, PhotoRating.read(jpeg(exif,
                xmp("<rdf:Description><p:Rating>-1</p:Rating></rdf:Description>"))));
        assertEquals(2, PhotoRating.read(jpeg(exif, xmp("<rdf:Description Rating=\"5\"/>"))));
        byte[] full = jpeg(exif, xmp("<rdf:Description p:Rating=\"5\"/>"));
        assertEquals(2, PhotoRating.read(Arrays.copyOf(full, full.length - 10)));
    }

    @Test public void readsCr3RatingInCanonMetadataBoxWithinAFilePrefix() {
        byte[] cmt1 = box("CMT1", tiff(0x4746, 4, ByteOrder.LITTLE_ENDIAN));
        byte[] canon = box("uuid", concat(ByteBuffer.allocate(16)
                .putLong(0x85c0b687820f11e0L).putLong(0x8111f4ce462b6a48L).array(), cmt1));
        byte[] moov = box("moov", concat(canon, box("free", new byte[128])));
        byte[] cr3 = concat(box("ftyp", "crx ".getBytes(StandardCharsets.US_ASCII)), moov);
        assertEquals(4, PhotoRating.read(Arrays.copyOf(cr3, cr3.length - 128)));
        assertEquals(PhotoRating.UNKNOWN, PhotoRating.read(Arrays.copyOf(cr3, cr3.length - 144)));
    }

    @Test public void readsTiffApplicationNotesOnlyWhenTheXmpRangeIsAvailable() {
        byte[] segment = xmp("<rdf:Description p:Rating=\"3.0\"/>");
        byte[] packet = Arrays.copyOfRange(segment, "http://ns.adobe.com/xap/1.0/\0".length(), segment.length);
        ByteBuffer raw = ByteBuffer.allocate(26 + packet.length).order(ByteOrder.LITTLE_ENDIAN);
        raw.putShort((short) 0x4949).putShort((short) 42).putInt(8).putShort((short) 1)
                .putShort((short) 0x02bc).putShort((short) 1).putInt(packet.length).putInt(26)
                .putInt(0).put(packet);
        assertEquals(3, PhotoRating.read(raw.array()));
        assertEquals(PhotoRating.UNKNOWN, PhotoRating.read(Arrays.copyOf(raw.array(), raw.capacity() - 1)));
    }

    private byte[] tiff(int tag, int value, ByteOrder order) {
        return ByteBuffer.allocate(26).order(order)
                .putShort((short) (order == ByteOrder.LITTLE_ENDIAN ? 0x4949 : 0x4d4d))
                .putShort((short) 42).putInt(8).putShort((short) 1)
                .putShort((short) tag).putShort((short) 3).putInt(1).putShort((short) value).array();
    }

    private byte[] exif(byte[] data) {
        return concat("Exif\0\0".getBytes(StandardCharsets.US_ASCII), data);
    }

    private byte[] xmp(String body) {
        String data = "http://ns.adobe.com/xap/1.0/\0"
                + "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\" "
                + "xmlns:p=\"http://ns.adobe.com/xap/1.0/\">" + body + "</rdf:RDF>";
        return data.getBytes(StandardCharsets.UTF_8);
    }

    private byte[] jpeg(byte[]... segments) {
        int size = 4;
        for (byte[] segment : segments) size += 4 + segment.length;
        ByteBuffer data = ByteBuffer.allocate(size).putShort((short) 0xffd8);
        for (byte[] segment : segments)
            data.putShort((short) 0xffe1).putShort((short) (segment.length + 2)).put(segment);
        return data.putShort((short) 0xffd9).array();
    }

    private byte[] box(String name, byte[] data) {
        return ByteBuffer.allocate(8 + data.length).putInt(8 + data.length)
                .put(name.getBytes(StandardCharsets.US_ASCII)).put(data).array();
    }

    private byte[] concat(byte[] left, byte[] right) {
        return ByteBuffer.allocate(left.length + right.length).put(left).put(right).array();
    }
}
