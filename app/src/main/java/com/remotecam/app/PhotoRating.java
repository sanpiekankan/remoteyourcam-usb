package com.remotecam.app;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;

final class PhotoRating {
    static final int MAX_METADATA_BYTES = 128 * 1024;
    private static final int JPEG_PROBE_BYTES = 16 * 1024;
    static final int UNKNOWN = -2;
    static final int REJECTED = -1;
    private static final String XMP_NS = "http://ns.adobe.com/xap/1.0/";
    private static final String JPEG_XMP = "http://ns.adobe.com/xap/1.0/\0";
    private static final long CANON_UUID_HIGH = 0x85c0b687820f11e0L;
    private static final long CANON_UUID_LOW = 0x8111f4ce462b6a48L;
    private static final long XMP_UUID_HIGH = 0xbe7acfcb97a942e8L;
    private static final long XMP_UUID_LOW = 0x9c71999491e3afacL;

    private int exif = UNKNOWN;
    private int xmp = UNKNOWN;
    private boolean jpegMetadataComplete;

    static int read(byte[] prefix) {
        PhotoRating result = new PhotoRating();
        ByteBuffer data = ByteBuffer.wrap(prefix);
        if (prefix.length >= 2 && u8(data, 0) == 0xff && u8(data, 1) == 0xd8) {
            result.jpeg(data);
        } else if (prefix.length >= 8 && data.getInt(4) == fourCc("ftyp")) {
            result.boxes(data, 0);
        } else {
            result.keepExif(data);
        }

        return result.xmp != UNKNOWN ? result.xmp : result.exif;
    }

    @FunctionalInterface
    interface RangeReader {
        byte[] read(long offset, int length) throws IOException, InterruptedException;
    }

    static int readRemote(long fileSize, boolean jpeg, RangeReader reader) throws IOException, InterruptedException {
        int limit = fileSize > 0 ? (int) Math.min(fileSize, MAX_METADATA_BYTES) : MAX_METADATA_BYTES;
        if (!jpeg || limit <= JPEG_PROBE_BYTES)
            return readWithEmbeddedPreview(reader.read(0, limit), fileSize, reader);
        byte[] prefix = reader.read(0, JPEG_PROBE_BYTES);
        PhotoRating result = new PhotoRating();
        ByteBuffer data = ByteBuffer.wrap(prefix);
        if (data.remaining() >= 2 && data.getShort(0) == (short) 0xffd8) {
            result.jpeg(data);
            if (result.xmp != UNKNOWN) return result.xmp;
            if (result.jpegMetadataComplete) return result.exif;
        }
        if (prefix.length < JPEG_PROBE_BYTES) return readWithEmbeddedPreview(prefix, fileSize, reader);
        byte[] suffix = reader.read(prefix.length, limit - prefix.length);
        byte[] metadata = new byte[prefix.length + suffix.length];
        System.arraycopy(prefix, 0, metadata, 0, prefix.length);
        System.arraycopy(suffix, 0, metadata, prefix.length, suffix.length);
        return readWithEmbeddedPreview(metadata, fileSize, reader);
    }

    static int readWithEmbeddedPreview(byte[] prefix, long fileSize, RangeReader reader)
            throws IOException, InterruptedException {
        int original = read(prefix);
        if (original != UNKNOWN) return original;
        EmbeddedJpeg preview = EmbeddedJpeg.find(prefix, fileSize);
        if (preview == null) return UNKNOWN;
        int length = (int) Math.min(preview.length(), MAX_METADATA_BYTES);
        if (preview.offset() + length <= prefix.length) {
            return readJpeg(slice(ByteBuffer.wrap(prefix), (int) preview.offset(), (int) preview.offset() + length));
        }
        int cachedLength = (int) Math.max(0, prefix.length - preview.offset());
        if (cachedLength > 0) {
            int cached = readJpeg(slice(ByteBuffer.wrap(prefix), (int) preview.offset(), prefix.length));
            if (cached != UNKNOWN) return cached;
        }
        if (reader == null || preview.offset() + length > 0x100000000L) return UNKNOWN;
        byte[] suffix = reader.read(preview.offset() + cachedLength, length - cachedLength);
        if (cachedLength == 0) return readJpeg(ByteBuffer.wrap(suffix));
        ByteBuffer jpeg = ByteBuffer.allocate(cachedLength + suffix.length);
        jpeg.put(prefix, (int) preview.offset(), cachedLength).put(suffix);
        jpeg.flip();
        return readJpeg(jpeg);
    }

    private static int readJpeg(ByteBuffer bytes) {
        if (bytes.remaining() < 2 || bytes.getShort(0) != (short) 0xffd8) return UNKNOWN;
        PhotoRating result = new PhotoRating();
        result.jpeg(bytes);
        return result.xmp != UNKNOWN ? result.xmp : result.exif;
    }

    private void jpeg(ByteBuffer data) {
        for (int p = 2; p < data.limit() && u8(data, p++) == 0xff; ) {
            while (p < data.limit() && u8(data, p) == 0xff) p++;
            if (p >= data.limit()) break;
            int marker = u8(data, p++);
            if (marker == 0xda || marker == 0xd9) {
                jpegMetadataComplete = true;
                break;
            }
            if (p + 2 > data.limit()) break;
            int size = data.getShort(p) & 0xffff;
            if (size < 2 || size > data.limit() - p) break;
            ByteBuffer segment = slice(data, p + 2, p + size);
            if (marker == 0xe1) {
                if (startsWith(segment, "Exif\0\0")) keepExif(slice(segment, 6, segment.limit()));
                if (startsWith(segment, JPEG_XMP)) keepXmp(slice(segment, JPEG_XMP.length(), segment.limit()));
            }
            p += size;
        }
    }

    private void boxes(ByteBuffer data, int depth) {
        if (depth > 4) return;
        for (int pos = 0; data.limit() - pos >= 8; ) {
            long size = Integer.toUnsignedLong(data.getInt(pos));
            int type = data.getInt(pos + 4);
            int header = 8;
            if (size == 1) {
                if (data.limit() - pos < 16) return;
                size = data.getLong(pos + 8);
                header = 16;
            } else if (size == 0) size = data.limit() - pos;
            if (size < header) return;
            boolean complete = size <= data.limit() - pos;
            int end = complete ? pos + (int) size : data.limit();
            int start = pos + header;
            if (type == fourCc("moov") || type == fourCc("udta")) {
                boxes(slice(data, start, end), depth + 1);
            } else if (type == fourCc("uuid") && end - start >= 16) {
                long high = data.getLong(start), low = data.getLong(start + 8);
                if (high == CANON_UUID_HIGH && low == CANON_UUID_LOW)
                    boxes(slice(data, start + 16, end), depth + 1);
                else if (complete && high == XMP_UUID_HIGH && low == XMP_UUID_LOW)
                    keepXmp(slice(data, start + 16, end));
            } else if (type == fourCc("CMT1")) {
                keepExif(slice(data, start, end));
            } else if (complete && type == fourCc("XMP_")) {
                keepXmp(slice(data, start, end));
            }
            pos = end;
        }
    }

    private void keepExif(ByteBuffer data) {
        int value = tiff(data);
        if (value != UNKNOWN) exif = value;
    }

    private int tiff(ByteBuffer data) {
        int end = data.limit();
        if (end < 8) return UNKNOWN;
        if (data.getShort(0) == (short) 0x4949) data.order(ByteOrder.LITTLE_ENDIAN);
        else if (data.getShort(0) != (short) 0x4d4d) return UNKNOWN;
        if (data.getShort(2) != 42) return UNKNOWN;
        long offset = Integer.toUnsignedLong(data.getInt(4));
        if (offset < 8 || offset > end - 2) return UNKNOWN;
        int count = data.getShort((int) offset) & 0xffff;
        int percentRating = UNKNOWN;
        int stars = UNKNOWN;
        for (int p = (int) offset + 2, i = 0; i < count && p <= end - 12; i++, p += 12) {
            int tag = data.getShort(p) & 0xffff;
            int type = data.getShort(p + 2) & 0xffff;
            long length = Integer.toUnsignedLong(data.getInt(p + 4));
            if (tag == 0x02bc && (type == 1 || type == 7) && length > 4) {
                long packet = Integer.toUnsignedLong(data.getInt(p + 8));
                if (packet <= end && length <= end - packet)
                    keepXmp(slice(data, (int) packet, (int) (packet + length)));
            }
            if (length != 1) continue;
            if ((tag == 0x4746 || tag == 0x4749) && type == 3) {
                int value = data.getShort(p + 8) & 0xffff;
                if (tag == 0x4746 && value <= 5) stars = value;
                if (tag == 0x4749) percentRating = switch (value) {
                    case 0 -> 0;
                    case 1 -> 1;
                    case 25 -> 2;
                    case 50 -> 3;
                    case 75 -> 4;
                    case 99 -> 5;
                    default -> UNKNOWN;
                };
            }
        }
        return stars != UNKNOWN ? stars : percentRating;
    }

    private void keepXmp(ByteBuffer data) {
        if (data.remaining() > MAX_METADATA_BYTES) return;
        String packet = StandardCharsets.UTF_8.decode(data).toString().trim();
        if (packet.startsWith("\ufeff")) packet = packet.substring(1);
        if (packet.contains("<!DOCTYPE")) return;
        RatingHandler handler = new RatingHandler();
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.newSAXParser().parse(new InputSource(new StringReader(packet)), handler);
            if (handler.rating != UNKNOWN) xmp = handler.rating;
        } catch (ParserConfigurationException | SAXException | IOException error) {
            // Invalid or incomplete XMP does not override a rating read from EXIF.
        }
    }

    private static final class RatingHandler extends DefaultHandler {
        private int rating = UNKNOWN;
        private StringBuilder text;

        @Override public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
            throw new SAXException("External entities are not permitted");
        }

        @Override public void startElement(String uri, String name, String qName, Attributes attrs) {
            String value = attrs.getValue(XMP_NS, "Rating");
            if (value != null) record(value);
            if (XMP_NS.equals(uri) && "Rating".equals(name)) text = new StringBuilder();
        }

        @Override public void characters(char[] chars, int start, int length) {
            if (text != null) text.append(chars, start, length);
        }

        @Override public void endElement(String uri, String name, String qName) {
            if (text != null && XMP_NS.equals(uri) && "Rating".equals(name)) {
                record(text.toString());
                text = null;
            }
        }

        private void record(String value) {
            String normalized = value.trim();
            int decimal = normalized.indexOf('.');
            if (decimal > 0 && decimal < normalized.length() - 1) {
                boolean whole = true;
                for (int i = decimal + 1; i < normalized.length(); i++) whole &= normalized.charAt(i) == '0';
                if (whole) normalized = normalized.substring(0, decimal);
            }
            if ("-1".equals(normalized)) rating = REJECTED;
            else if (normalized.length() == 1 && normalized.charAt(0) >= '0' && normalized.charAt(0) <= '5')
                rating = normalized.charAt(0) - '0';
        }
    }

    private static int u8(ByteBuffer data, int pos) { return data.get(pos) & 0xff; }

    private static ByteBuffer slice(ByteBuffer data, int from, int to) {
        ByteBuffer copy = data.duplicate();
        copy.position(from);
        copy.limit(to);
        return copy.slice();
    }

    private static boolean startsWith(ByteBuffer data, String signature) {
        if (data.limit() < signature.length()) return false;
        for (int i = 0; i < signature.length(); i++) if (u8(data, i) != signature.charAt(i)) return false;
        return true;
    }

    private static int fourCc(String name) {
        return (name.charAt(0) << 24) | (name.charAt(1) << 16) | (name.charAt(2) << 8) | name.charAt(3);
    }
}
