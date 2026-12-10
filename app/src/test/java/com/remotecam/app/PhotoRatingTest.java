package com.remotecam.app;

import org.junit.Test;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.Assert.*;

public class PhotoRatingTest {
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
